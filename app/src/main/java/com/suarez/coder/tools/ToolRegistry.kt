package com.suarez.coder.tools

import com.suarez.coder.ci.LogFilter
import com.suarez.coder.context.FileFilter
import com.suarez.coder.validate.CodeValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import com.suarez.coder.data.Settings
import com.suarez.coder.diff.SearchReplace
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.llm.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

/** ci_wait, sandbox seçiliyken VPS'e erişilemediğinde GitHub Actions'a düştüğünde sonuç satırına eklenen başlık. */
internal const val CI_WAIT_GH_FAILOVER_NOTE = "[GitHub Actions · VPS erişilemedi]"

private fun obj(vararg props: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
    val p = JSONObject()
    props.forEach { (k, v) -> p.put(k, v) }
    val o = JSONObject().put("type", "object").put("properties", p)
    if (required.isNotEmpty()) o.put("required", JSONArray(required))
    return o
}

private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)
private fun int(desc: String) = JSONObject().put("type", "integer").put("description", desc)
private fun bool(desc: String) = JSONObject().put("type", "boolean").put("description", desc)

class ToolRegistry(private val settings: Settings) {
    val github = GitHub { settings.githubToken }
    private val web = Web()
    private val gitignores = HashMap<String, FileFilter>()

    /** Called after any successful write so cached file contents can be dropped. */
    var onRepoChanged: () -> Unit = {}

    /** Live CI watching (the app shows a foreground notification while ci_wait runs). */
    interface CiListener {
        fun started(repo: String, label: String)
        fun finished(repo: String, success: Boolean, summary: String, apkUrl: String?)
    }

    var ciListener: CiListener? = null

    /** VPS-First: ci_wait'in VPS aşamalarını sohbet durum satırına canlı yazar ("Sıcak VPS uyandırılıyor..." vb.). */
    var onVpsPhase: ((String) -> Unit)? = null

    /** Seviye 1 Watchdog kalp atışı: uzun sağlıklı CI/VPS yoklamalarında boşta kalma sayacını sıfırlar. */
    @Volatile
    var onToolHeartbeat: (() -> Unit)? = null

    data class SubagentTask(val role: String, val goal: String, val paths: List<String> = emptyList())

    /** Paralel salt okunur alt-ajan çalıştırıcısı (`Agent` tarafından bağlanır). */
    var subagentRunner: (suspend (List<SubagentTask>) -> String)? = null

    /** Paralel yazıcı swarm çalıştırıcısı (disjoint dosya gruplarını worktree/yerel doğrulamayla tek commit yapar). */
    var swarmRunner: (suspend (repo: String, branch: String, base: String?, message: String, tasks: List<SubagentTask>) -> String)? = null

    /** Yapılandırılmış kısa durum kaydı (`update(previous_step, plan, next_step)`). */
    data class StateUpdate(
        val previousStep: String,
        val plan: String,
        val nextStep: String,
        val recordedAtMs: Long = System.currentTimeMillis(),
    )

    private val stateUpdates = java.util.Collections.synchronizedList(ArrayList<StateUpdate>())
    var onStateUpdate: ((StateUpdate) -> Unit)? = null

    fun stateUpdates(): List<StateUpdate> = synchronized(stateUpdates) { stateUpdates.toList() }
    fun lastStateUpdate(): StateUpdate? = synchronized(stateUpdates) { stateUpdates.lastOrNull() }
    fun clearStateUpdates() = synchronized(stateUpdates) { stateUpdates.clear() }

    /** Test kancası: ayarlanırsa defaultSandboxHttp() yerine bu fabrika kullanılır. */
    var sandboxHttpFactory: (() -> com.suarez.coder.execution.SandboxHttp)? = null

    /** Test kancası: ayarlanırsa GitHub Actions bekleme akışı yerine bu blok çalışır. */
    var ciWaitGithubRunner: (suspend (String, String?, Int) -> String)? = null

    /** Stops an automatic merge after Visual QA or the adversarial critic records a blocking verdict. */
    val shipGuard = com.suarez.coder.qa.ShipGuard()

    /**
     * Karşıt eleştirmen için ikinci model çağrısı (görev, diff) -> JSON yanıt. Agent bağlar; null ise
     * $0 sezgisel tarama kullanılır. Bu kanca mimar seçimini değiştirmez.
     */
    var criticJudge: (suspend (task: String, diff: String) -> String?)? = null

    /** Disk cache for fetch_live_docs. Null uses a temp directory. */
    var docsCacheDir: java.io.File? = null

    /** Edit loop for one run. Counts A-B-A oscillations; the trace copies [OscillationBreaker.escalations]. */
    val oscillation = com.suarez.coder.harness.OscillationBreaker()

    /** Deterministic anti-loop: the same tool call repeated [AntiLoopCircuitBreaker.DEFAULT_LIMIT] times stops the run. */
    val antiLoop = com.suarez.coder.harness.AntiLoopCircuitBreaker()

    /** Deterministic read-before-write gate: a file never read this run cannot be written. */
    val readGate = com.suarez.coder.agent.ReadBeforeWriteGate()

    /** L1/L2 Semantik Sanal Bellek yöneticisi (`read_memory_page` / `search_memory_pages`). */
    var memoryMmu: com.suarez.coder.wheel.NpuVirtualMemoryMmu = com.suarez.coder.wheel.NpuVirtualMemoryMmu()
    /** Açık turda `list_files` / `rg_search` görüldüğünde NPU tasarruf tahminini düşürür. */
    @Volatile var npuImpact: com.suarez.coder.wheel.NpuImpactTelemetry? = null

    /**
     * May append `.coder/NOTES.md` to a commit the caller is already making.
     * Null, or a function that returns [files] unchanged, means no extra file and no extra commit.
     */
    var attachNotes: (suspend (repo: String, branch: String?, files: List<GitHub.FileChange>) -> List<GitHub.FileChange>)? = null

    /** Auto-Ship: yeşil build'in yayınlamadığı sürüme dair uyarı (CiController bir kez Notice ekler). */
    private var shipMissing: String? = null

    fun takeShipNotice(): com.suarez.coder.llm.ChatMessage.Notice? {
        val text = shipMissing ?: return null
        shipMissing = null
        return com.suarez.coder.llm.ChatMessage.Notice(text)
    }

    /** Whether a path is part of the frozen stable context (so its copy there is now outdated). */
    var isInSnapshot: (String) -> Boolean = { false }

    private val repoDesc = "Repo, 'sahip/isim' biçiminde"

    private val webSearch = ToolSpec("web_search", "İnternette arama yapar. Başlık, URL ve özet döndürür.",
        obj("query" to str("Arama sorgusu"), required = listOf("query")))
    private val webFetch = ToolSpec("web_fetch",
        "Bir web sayfasını okunabilir metin olarak getirir. 'query' verilirse yalnızca onunla ilgili bölümler döner (önerilir). Uzun sayfada 'start' ile devam et.",
        obj("url" to str("Tam URL"), "query" to str("Aradığın konu, birkaç anahtar kelime"), "start" to int("Başlangıç karakteri"), required = listOf("url")))
    private val listRepos = ToolSpec("github_list_repos", "Kullanıcının GitHub repolarını listeler.", obj())
    private val getTree = ToolSpec("github_get_tree",
        "Repodaki dosya yollarını listeler (build, bağımlılık, binary ve .gitignore'daki dosyalar gizlenir).",
        obj("repo" to str(repoDesc), "ref" to str("Branch/tag/commit (boşsa varsayılan)"), required = listOf("repo")))
    private val readFile = ToolSpec("github_read_file",
        "Tek dosya okur. Tam okumada satır numarası yoktur; start_line/end_line verilirse o aralık satır numaralarıyla gelir. " +
            "250 satırdan uzun dosyada parametresiz okuma ilk 250 satırı döndürür; kalanı için start_line/end_line (tek seferde en fazla 300 satır) veya find_references kullan.",
        obj("repo" to str(repoDesc), "path" to str("Dosya yolu"), "ref" to str("Branch/tag/commit"),
            "start_line" to int("İlk satır"), "end_line" to int("Son satır"),
            "force" to bool("Filtrelenen (lock/binary) dosyayı yine de oku"), required = listOf("repo", "path")))
    private val readFiles = ToolSpec("github_read_files",
        "Birden fazla dosyayı TEK çağrıda okur (adım ve token tasarrufu). Gereken tüm dosyaları birlikte iste.",
        obj("repo" to str(repoDesc), "paths" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string"))
            .put("description", "Dosya yolları"), "ref" to str("Branch/tag/commit"), required = listOf("repo", "paths")))
    private val ciWait = ToolSpec("ci_wait",
        "Bir commit/branch için GitHub Actions bitene kadar bekler (en fazla timeout_minutes) ve sonucu döndürür; başarısızsa " +
            "hata satırlarını da ekler. CI'ı github_api ile tekrar tekrar sorgulamak yerine bunu bir kez çağır.",
        obj("repo" to str(repoDesc), "ref" to str("Branch adı veya commit sha (boşsa varsayılan branch)"),
            "timeout_minutes" to int("En fazla bekleme (varsayılan 15)"), required = listOf("repo")))
    private val lintSpec = ToolSpec("lint",
        "Statik denetim (lint): önce sıcak VPS'te çalıştırır, erişilemezse GitHub Actions quick iş akışına düşer. " +
            "command boşsa proje türüne göre otomatik seçilir.",
        obj("repo" to str(repoDesc), "ref" to str("Branch/tag/commit (boşsa varsayılan)"),
            "command" to str("Özel lint komutu (isteğe bağlı)"),
            "timeout_minutes" to int("GitHub Actions için en fazla bekleme (varsayılan 15)"), required = listOf("repo")))
    private val buildApkSpec = ToolSpec("build_apk",
        "Release APK derler: önce sıcak VPS (gradlew assembleRelease), erişilemezse GitHub Actions build.yml'i başlatır.",
        obj("repo" to str(repoDesc), "branch" to str("Hedef branch (boşsa varsayılan)"),
            "ref" to str("Branch/tag/commit (boşsa varsayılan)"), required = listOf("repo")))
    private val ciErrors = ToolSpec("ci_errors",
        "Bir Actions çalıştırmasının başarısız işlerinin logundan yalnızca hata satırlarını (bağlamıyla) getirir.",
        obj("repo" to str(repoDesc), "run_id" to int("Çalıştırma kimliği"), required = listOf("repo", "run_id")))
    private val applyDiff = ToolSpec("github_apply_diff",
        "Mevcut dosyalarda değişiklik yapmanın ana yolu. SEARCH/REPLACE bloklarını uygular ve hepsini TEK commit yapar. " +
            "Biçim: dosya yolu satırı, sonra '<<<<<<< SEARCH', birebir mevcut satırlar, '=======', yeni satırlar, '>>>>>>> REPLACE'. " +
            "SEARCH kısa ama benzersiz olsun; uzun bölgede ilk satırlar, yalnızca `...` olan bir satır, son satırlar yazılabilir. " +
            "Yeni dosya için SEARCH boş bırakılır. Bir blok bile uymazsa veya yerel kontrol (parantez/JSON/XML) bozulursa hiçbir şey yazılmaz.",
        obj("repo" to str(repoDesc), "branch" to str("Hedef branch (yoksa oluşturulur)"), "message" to str("Commit mesajı"),
            "diff" to str("Bir veya daha çok SEARCH/REPLACE bloğu"), "base_branch" to str("Branch yoksa kaynağı"),
            required = listOf("repo", "branch", "message", "diff")))
    private val patchFile = ToolSpec("patch_file",
        "Mevcut dosyada yalnızca değişen satırları cerrahi (Search & Replace) olarak yamalar; tüm dosyayı baştan yazmaktan 4-5x daha hızlıdır ve EOF kesilmesini önler. " +
            "Tek blok için old_block + new_block, birden çok değişiklik için patches dizisi [{old_block, new_block}] kullan. Yalnızca benzersiz eşleşen bloklarda uygulanır.",
        obj("path" to str("Dosya yolu"),
            "old_block" to str("Değiştirilecek mevcut kod bloğu (tekli yama için, birebir ve benzersiz)"),
            "new_block" to str("Yerine yazılacak yeni kod bloğu (tekli yama için)"),
            "patches" to JSONObject().put("type", "array").put("description", "Çoklu cerrahi yama blokları")
                .put("items", obj("old_block" to str("Mevcut kod bloğu"), "new_block" to str("Yeni kod bloğu"),
                    required = listOf("old_block", "new_block"))),
            "repo" to str(repoDesc), "branch" to str("Hedef branch (boşsa aktif branch)"),
            "message" to str("Commit mesajı (boşsa otomatik)"), "base_branch" to str("Branch yoksa kaynağı"),
            required = listOf("path")))
    private val replaceLines = ToolSpec("replace_lines",
        "Bir dosyanın yalnızca belirli satır aralığını değiştirir (satır numaraları 1 tabanlı, end_line dahil). " +
            "SEARCH/REPLACE bloğu yazmaktan daha ucuzdur; editörün hedefi şaşırması durumunda ilk seçenek budur. " +
            "Değişiklik uygulamadan önce yerel parantez/JSON kontrolünden geçer; hata varsa hiçbir şey yazılmaz.",
        obj("repo" to str(repoDesc), "branch" to str("Hedef branch (yoksa oluşturulur)"),
            "path" to str("Dosya yolu"), "start_line" to int("İlk satır (1 tabanlı)"), "end_line" to int("Son satır (dahil)"),
            "new_lines" to str("Yeni satırlar (çok satırlı metin; boşsa aralık silinir)"),
            "new_content" to str("new_lines takma adı (küçük modeller için)"),
            "message" to str("Commit mesajı"), "base_branch" to str("Branch yoksa kaynağı"),
            required = listOf("repo", "branch", "path", "start_line", "end_line", "message")))
    private val writeFiles = ToolSpec("github_write_files",
        "Yalnızca YENİ dosya oluşturmak, dosyayı tamamen baştan yazmak veya silmek için. Yeni dosyaları tek seferde 1 dosya olarak yaz. " +
            "Mevcut dosyada değişiklik için patch_file (cerrahi) veya github_apply_diff kullan; 300 satırdan uzun mevcut dosyayı baştan yazmak kesilme/hata riski taşır, patch_file önceliklidir.",
        obj("repo" to str(repoDesc), "branch" to str("Hedef branch"), "message" to str("Commit mesajı"),
            "files" to JSONObject().put("type", "array").put("description", "Dosyalar")
                .put("items", obj("path" to str("Yol"), "content" to str("Tam içerik"), "delete" to bool("true ise sil"), required = listOf("path"))),
            "base_branch" to str("Branch yoksa kaynağı"), required = listOf("repo", "branch", "message", "files")))
    private val createBranch = ToolSpec("github_create_branch", "Yeni branch oluşturur.",
        obj("repo" to str(repoDesc), "branch" to str("Yeni branch"), "from" to str("Kaynak branch"), required = listOf("repo", "branch")))
    private val createPr = ToolSpec("github_create_pull_request", "Pull request açar.",
        obj("repo" to str(repoDesc), "title" to str("Başlık"), "head" to str("Kaynak branch"), "base" to str("Hedef branch"),
            "body" to str("Açıklama"), required = listOf("repo", "title", "head")))
    private val searchCode = ToolSpec("github_search_code", "GitHub'da kod arar (ör. 'fonksiyonAdi repo:sahip/isim').",
        obj("query" to str("Sorgu"), required = listOf("query")))
    private val githubApi = ToolSpec("github_api",
        "GitHub REST API'ye doğrudan istek: issue'lar, Actions çalıştırmaları ve logları (GET /repos/{repo}/actions/runs, " +
            "GET /repos/{repo}/actions/jobs/{id}/logs), release'ler, yeni repo (POST /user/repos) vb.",
        obj("method" to JSONObject().put("type", "string").put("enum", JSONArray(listOf("GET", "POST", "PUT", "PATCH", "DELETE"))),
            "path" to str("API yolu"), "body" to str("JSON gövdesi (metin)"), required = listOf("method", "path")))

    private val mergePr = ToolSpec("github_merge_pull_request", "Bir pull request'i birleştirir (merge).",
        obj("repo" to str(repoDesc), "number" to int("PR numarası"),
            "method" to JSONObject().put("type", "string").put("enum", JSONArray(listOf("merge", "squash", "rebase"))).put("description", "Birleştirme yöntemi (varsayılan merge)"),
            "commit_title" to str("Birleştirme commit başlığı (isteğe bağlı)"), required = listOf("repo", "number")))
    private val releases = ToolSpec("github_releases",
        "Reponun son sürümlerini (release) ve içindeki dosyaları (APK vb. indirme bağlantılarıyla) listeler. " +
            "Kullanıcıya 'en son sürüm nerede' türü bir yanıt vermeden önce çağır; sürüm adı/bağlantısı tahmin etme.",
        obj("repo" to str(repoDesc), "limit" to int("Kaç sürüm (varsayılan 5, en çok 20)"), required = listOf("repo")))
    private val runWorkflow = ToolSpec("github_run_workflow",
        "Bir GitHub Actions workflow'unu elle başlatır (workflow_dispatch). Sonucu ci_wait ile izle.",
        obj("repo" to str(repoDesc), "workflow" to str("Workflow dosya adı (ör. android.yml) veya kimliği"),
            "ref" to str("Branch (boşsa varsayılan)"), "inputs_json" to str("Workflow girdileri, JSON nesnesi olarak (ör. {\"release_tag\":\"v1.3.0\"})"),
            required = listOf("repo", "workflow")))

    /** Architect phase 1 finishes by calling this. */
    val submitPlan = ToolSpec("submit_plan",
        "Kod değişikliği planını uygulayıcıya teslim eder. Sadece mantıksal değişiklikleri yaz, kod yazma.",
        obj("repo" to str(repoDesc), "branch" to str("Değişikliklerin commit edileceği branch"),
            "base_branch" to str("Branch yoksa oluşturulacağı kaynak (isteğe bağlı)"),
            "commit_message" to str("Kısa commit mesajı"),
            "files" to JSONObject().put("type", "array").put("description", "Değişecek dosyalar")
                .put("items", obj("path" to str("Dosya yolu"),
                    "action" to JSONObject().put("type", "string").put("enum", JSONArray(listOf("modify", "create", "delete"))),
                    "instructions" to str("Bu dosyada yapılacak değişiklikler, adım adım ve kısa"),
                    required = listOf("path", "action", "instructions"))),
            "notes" to str("Tüm dosyalar için ortak notlar (isteğe bağlı)"),
            required = listOf("repo", "branch", "commit_message", "files")))

    /** Full instructions of a skill from the catalog in the system prompt (progressive disclosure). */
    private val loadSkill = ToolSpec("load_skill",
        "Sistem talimatındaki SKILLS listesinden bir yeteneğin tam talimatlarını yükler. Böyle bir işe başlamadan önce çağır.",
        obj("name" to str("Yetenek adı, ör. blender-3d"),
            "file" to str("İsteğe bağlı: yeteneğin yanında gelen bir dosya (ör. references/api.md)"), required = listOf("name")))

    /** Runs a script in GitHub Actions (Blender headless or Python/FFmpeg); no local computer is involved. */
    private val runCloudTool = ToolSpec("run_cloud_tool",
        "Repodaki bir betiği GitHub Actions'ta çalıştırır: tool=blender (Blender --background --python), toolbox " +
            "(Python 3.12 + FFmpeg), manim (toolbox + Manim/LaTeX; betik manim'i kendisi çağırır), video (Remotion: " +
            "script_path giriş dosyası, ör. src/index.ts; video.mp4 + preview.png üretir) veya android (debug APK'yı emülatörde açar, " +
            "ilk ekranın ve .coder/screens.txt'deki her adb shell komutundan sonraki ekranın görüntüsünü alır, çökmede başarısız olur; 10-20 dk). Workflow yoksa kurar, bitmesini bekler. " +
            "Hata olursa traceback döner: betiği düzeltip tekrar çağır. Başarılıysa çıktılar (preview.png, .glb, .mp4) indirilir ve " +
            "sohbette gösterilir. Önce betiği commit et.",
        obj("repo" to str(repoDesc), "tool" to str("blender, toolbox, manim, video veya android"), "script_path" to str("Betiğin (video: giriş dosyasının) repo içi yolu"),
            "output_dir" to str("Çıktı klasörü (varsayılan coder-out; betik CODER_OUTPUT_DIR ortam değişkenini kullanmalı)"),
            "branch" to str("Betiğin bulunduğu dal (boş = varsayılan dal)"),
            "blender_version" to str("Blender major.minor (varsayılan 4.2)"),
            "app_dir" to str("video: package.json'ın olduğu klasör (varsayılan .)"),
            "composition" to str("video: Remotion kompozisyon kimliği (boş = ilk)"),
            "requirements" to str("toolbox/manim: pip gereksinim dosyası (isteğe bağlı)"),
            required = listOf("tool", "script_path")))

    private val fetchLiveDocs = ToolSpec("fetch_live_docs",
        "İstenen kütüphane konusunun kompakt güncel API özetini getirir (en fazla 6000 karakter). Önce 7 günlük disk önbelleği, " +
            "sonra Context7 veya tanımlı llms.txt. Sürümü version olarak ver. Sonuç araç bağlamında kalır.",
        obj("library" to str("Kütüphane adı"), "topic" to str("Konu"), "version" to str("Sürüm (isteğe bağlı)"),
            required = listOf("library", "topic")))
    private val listSymbols = ToolSpec("github_list_symbols",
        "Bir dosyanın üst düzey sembollerini (class, interface, object, fun, def, func) satır ve zorunlu parametre sayısıyla listeler. " +
            "İmza değişikliğinden önce çağır. Yerel SHA indeksinden okur; model çağrısı yapmaz.",
        obj("repo" to str(repoDesc), "path" to str("Dosya yolu"), "ref" to str("Branch (boşsa varsayılan)"), required = listOf("path")))
    private val findImpact = ToolSpec("github_find_impact",
        "Bir dosyanın (ve isteğe bağlı bir sembolün) doğrudan çağıranlarını ve import edenlerini dosya:satır olarak listeler. " +
            "İmza değiştirmeden önce çağır. Yerel grafikten okur; model çağrısı yapmaz.",
        obj("repo" to str(repoDesc), "path" to str("Değişecek dosya"), "symbolName" to str("Sembol adı (boşsa dosyanın tüm üst düzey sembolleri)"),
            "ref" to str("Branch (boşsa varsayılan)"), required = listOf("path")))
    private val findReferences = ToolSpec("find_references",
        "Bir sembolün (fonksiyon, sınıf, alan) TANIMINI ve onu KULLANAN tüm satırları dosya:satır olarak bulur. Bir imzayı, adı veya " +
            "davranışı değiştirmeden ÖNCE çağır ve etkilenen her çağıranı da güncelle.",
        obj("repo" to str(repoDesc), "symbol" to str("Tam ad, ör. saveScore veya ScoreRepository"), "ref" to str("Branch (boşsa varsayılan)"),
            required = listOf("symbol")))
    private val readSymbol = ToolSpec("read_symbol",
        "Bir fonksiyonu/sınıfı/metodu tüm dosya yerine yalnızca kendi kodu (belge yorumu dahil, satır numaralı) olarak okur. Dosyanın " +
            "tamamı gerekmiyorsa github_read_file yerine bunu kullan: çok daha az token. path verilmezse kod dizininden bulunur.",
        obj("repo" to str(repoDesc), "symbol" to str("Ad, ör. saveScore"), "path" to str("Dosya (biliniyorsa)"), "ref" to str("Branch (boşsa varsayılan)"),
            required = listOf("symbol")))
    private val codeModRename = ToolSpec("code_mod_rename_symbol",
        "Bir sembolü, string ve yorumlara dokunmadan, tam kelime sınırında yeniden adlandırır. Etkilenen .kt .java .py .gd dosyaları " +
            "tek commit olur. Model çağrısı yapmaz. includeStrings true ise string literalleri de değişir.",
        obj("oldName" to str("Eski sembol adı"), "newName" to str("Yeni sembol adı"),
            "scopePaths" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Yalnızca bu yollar (boş = tüm indeks)"),
            "includeStrings" to bool("String literallerini de değiştir (varsayılan false)"),
            "repo" to str(repoDesc), "branch" to str("Hedef branch"), "base_branch" to str("Branch yoksa kaynağı"),
            "message" to str("Commit mesajı"),
            required = listOf("oldName", "newName", "branch")))
    private val codeModImports = ToolSpec("code_mod_update_imports",
        "Paket veya modül taşındıktan sonra import, from-import ve preload(\"res://...\") yollarını tek committe günceller. Model çağrısı yapmaz.",
        obj("oldPrefix" to str("Eski paket veya yol ön eki"), "newPrefix" to str("Yeni ön ek"),
            "scopePaths" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Yalnızca bu yollar"),
            "repo" to str(repoDesc), "branch" to str("Hedef branch"), "base_branch" to str("Branch yoksa kaynağı"),
            "message" to str("Commit mesajı"),
            required = listOf("oldPrefix", "newPrefix", "branch")))
    private val codeModMove = ToolSpec("code_mod_move_file",
        "Dosyayı yeni yola taşır, Kotlin/Java package bildirimini günceller ve istenirse import ile referansları aynı committe düzeltir. Model çağrısı yapmaz.",
        obj("fromPath" to str("Eski dosya yolu"), "toPath" to str("Yeni dosya yolu"),
            "updateReferences" to bool("Import ve yol referanslarını güncelle (varsayılan true)"),
            "repo" to str(repoDesc), "branch" to str("Hedef branch"), "base_branch" to str("Branch yoksa kaynağı"),
            "message" to str("Commit mesajı"),
            required = listOf("fromPath", "toPath", "branch")))
    private val codemod = ToolSpec("codemod",
        "Çok dosyalı MEKANİK değişiklikleri (yeniden adlandırma, API göçü, kalıp değişimi) tek yapısal kuralla yapar: ast-grep GitHub Actions'ta " +
            "tüm repoya uygulanır, değişen dosyalar commit denetimlerinden geçip tek commit olur. Her dosyaya ayrı diff yazmaktan çok daha ucuz " +
            "ve hatasız. Kalıpta \$A gibi meta değişkenler kullanılır, ör. pattern 'oldName(\$A)', rewrite 'newName(\$A)'.",
        obj("repo" to str(repoDesc), "branch" to str("Hedef branch"), "base_branch" to str("Branch yoksa kaynağı"),
            "lang" to str("kotlin, java, typescript, tsx, javascript, python, ..."), "pattern" to str("Aranan kod kalıbı"),
            "rewrite" to str("Yerine yazılacak kalıp"), "rule" to str("pattern yerine ast-grep YAML kuralı (isteğe bağlı)"),
            "paths" to str("Yalnızca bu klasör (isteğe bağlı)"), "message" to str("Commit mesajı"), required = listOf("branch")))
    private val mutationTest = ToolSpec("mutation_test",
        "Testlerin gerçekten koruduğunu ölçer: değişen koda bilerek küçük hatalar (mutant) sokar, ilgili testleri her birine karşı çalıştırır " +
            "(GitHub Actions). Yakalanmayan mutantlar testlerdeki boşluklardır. Test yazdıktan sonra çağır; düşük skorda eksik testleri ekle.",
        obj("repo" to str(repoDesc), "branch" to str("Kodun olduğu branch"), "path" to str("Mutasyona uğrayacak kaynak dosya"),
            "start_line" to int("Aralık başı (isteğe bağlı)"), "end_line" to int("Aralık sonu"),
            "tests" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Test dosyaları (boşsa otomatik seçilir)"),
            required = listOf("branch", "path")))
    private val updateTodos = ToolSpec("update_todos",
        "Kullanıcının gördüğü görev listesini yazar/günceller. 3+ adımlı işlerde ilk iş olarak listeyi çıkar; her adımda tam listeyi " +
            "tekrar gönder, aynı anda yalnızca bir madde in_progress olsun, biten maddeyi hemen done yap.",
        obj("items" to JSONObject().put("type", "array").put("description", "Tüm maddeler, sırayla")
            .put("items", obj("text" to str("Kısa madde"),
                "status" to JSONObject().put("type", "string").put("enum", JSONArray(listOf("pending", "in_progress", "done"))),
                required = listOf("text", "status"))), required = listOf("items")))
    private val semanticSearch = ToolSpec("semantic_search",
        "Kodu ANLAMINA göre arar (ör. 'ödeme akışı nerede', 'skor nasıl kaydediliyor'). Dosya adını bilmediğinde github_search_code " +
            "yerine kullan. İlk çağrıda repo dizinlenir (sonra yalnızca değişen dosyalar). En ilgili kod parçalarını satır aralığıyla döndürür.",
        obj("repo" to str(repoDesc), "query" to str("Ne aradığın, doğal dilde"), "ref" to str("Branch (boşsa varsayılan)"),
            required = listOf("query")))
    private val discoverTools = ToolSpec("discover_tools",
        "Şu anda gizli tutulan ikincil araç gruplarının (ops, refactor, intel, docs, cloud, browser, mcp, all) tam JSON şemalarını bir sonraki tur için yükler.",
        obj("query" to str("Grup adı veya anahtar kelime: ops, refactor, intel, docs, cloud, browser, mcp veya all"), required = listOf("query")))
    private val stateUpdateSpec = ToolSpec(
        "update",
        "Yapılandırılmış kısa durum kaydı: tamamlanan adımı, güncel planı ve sıradaki adımı hafifçe kaydeder (dosya/repo değiştirmez).",
        obj(
            "previous_step" to str("Az önce tamamlanan adım (kısa)"),
            "plan" to str("Güncel plan özeti (kısa)"),
            "next_step" to str("Sıradaki somut adım (kısa)"),
            required = listOf("previous_step", "plan", "next_step"),
        ),
    )
    private val readMemoryPageSpec = ToolSpec(
        "read_memory_page",
        "L2 NPU sanal bellek sayfa havuzundaki bir araç çıktısını (SAYFA #N) kayıpsız tam metin geri getirir.",
        obj(
            "page_id" to int("Geri getirilecek L2 sayfa numarası (SAYFA #N)"),
            "start_line" to int("İlk satır (isteğe bağlı, 1 tabanlı)"),
            "end_line" to int("Son satır (isteğe bağlı, dahil)"),
            required = listOf("page_id"),
        ),
    )
    private val searchMemoryPagesSpec = ToolSpec(
        "search_memory_pages",
        "L2 NPU sanal bellek sayfalarında (768-dim vektör + BM25) anlamsal arama yapar ve ilgili SAYFA #N işaretçilerini döndürür.",
        obj(
            "query" to str("Aranacak konu veya sembol"),
            "top_k" to int("En fazla sayfa sayısı (varsayılan 3)"),
            required = listOf("query"),
        ),
    )
    private val browserActionSpec = ToolSpec("browser_action",
        "VPS üzerindeki canlı Chromium tarayıcısını kontrol eder (sayfa açma, DOM öğelerini okuma, tıklama, form doldurma, JS eval ve ekran görüntüsü).",
        obj("action" to JSONObject().put("type", "string").put("enum", JSONArray(listOf("open", "click", "type", "eval", "screenshot", "close"))).put("description", "Tarayıcı eylemi"),
            "session_id" to str("Oturum kimliği (varsayılan default)"),
            "url" to str("open için tam http/https adresi"),
            "selector" to str("click/type için CSS seçici"),
            "text" to str("click için görünür metin veya type için yazılacak değer"),
            "script" to str("eval için çalıştırılacak JS ifadesi"),
            "submit" to bool("type sonrası Enter'a bas"),
            "full_page" to bool("screenshot için tam sayfa"),
            required = listOf("action")))
    private val lspQuerySpec = ToolSpec("lsp_query",
        "VPS arka plan LSP daemonunda <100ms kesin tip/tanım/tanılama sorgular (pyright, kotlin-ls, typescript-ls).",
        obj("repo" to str(repoDesc), "path" to str("Dosya yolu"),
            "line" to int("0-tabanlı satır"), "character" to int("0-tabanlı sütun"),
            "action" to JSONObject().put("type", "string").put("enum", JSONArray(listOf("definition", "hover", "diagnostics"))).put("description", "Sorgu türü"),
            "branch" to str("Branch"), required = listOf("path", "line")))
    private val runBatchScriptSpec = ToolSpec("run_batch_script",
        "Çoklu dosyada mekanik dönüşümleri TEK turda Python betiğiyle VPS worktree'sinde uygular (list_files/read_file/write_file hazır gelir), doğrulayıp tek commit yapar.",
        obj("repo" to str(repoDesc), "branch" to str("Hedef branch"), "base_branch" to str("Kaynak branch"),
            "message" to str("Commit mesajı"), "script" to str("Çalıştırılacak Python kodu (list_files, read_file, write_file yardımcılarını kullan)"),
            required = listOf("branch", "script")))
    private val vpsVisualQaSpec = ToolSpec("vps_visual_qa",
        "VPS sıcak Gradle üzerinde Compose/Roborazzi ekran testlerini (<20 sn) koşturur ve görsel kalite denetimi (VisualQaGate) döndürür.",
        obj("repo" to str(repoDesc), "branch" to str("Branch"), "test_filter" to str("Örn. *ScreenshotTest*"),
            required = emptyList()))
    private val vpsRunShellSpec = ToolSpec("vps_run_shell",
        "Komutu yalnızca yapılandırılmış HYBRID VPS sandbox'ında çalıştırır; telefon/yerel shell fallback'i yoktur.",
        obj("repo" to str(repoDesc), "branch" to str("Sandbox worktree branch'i"),
            "command" to str("VPS sandbox worktree'sinde çalıştırılacak komut"),
            "timeoutSec" to int("1..600 saniye arası shell zaman aşımı"),
            required = listOf("repo", "branch", "command", "timeoutSec")))
    private val vpsVerifyWebUiSpec = ToolSpec("vps_verify_web_ui",
        "Web UI doğrulamasını yalnızca HYBRID VPS sandbox'ında çalıştırır; sandbox erişilemezse yerel tarayıcıya düşmez.",
        obj("repo" to str(repoDesc), "branch" to str("Sandbox worktree branch'i"),
            "target" to str("Doğrulanacak localhost UI URL'si veya worktree içindeki HTML dosyası"),
            "captureOcr" to bool("Ekran görüntüsünde OCR metni yakala"),
            required = listOf("repo", "branch", "target", "captureOcr")))
    private val vpsSecurityGateSpec = ToolSpec("vps_security_gate",
        "Güvenlik kapısını yalnızca HYBRID VPS sandbox'ında çalıştırır; sandbox erişilemezse yerel komut çalıştırılmaz.",
        obj("repo" to str(repoDesc), "branch" to str("Sandbox worktree branch'i"),
            "baseBranch" to str("Güvenlik karşılaştırmasının hedef taban dalı; varsayılan main"),
            required = listOf("repo", "branch")))
    private val fetchMdSpec = ToolSpec("fetch_md",
        "Verilen URL'yi önce Sıcak VPS (/v1/fetch_md) üzerinden SSRF korumalı temiz Markdown'a çevirir, VPS kapalıysa yerel HTTP fallback kullanır.",
        obj("url" to str("Tam http(s) URL"), required = listOf("url")))
    private val researchLoadSkillSpec = ToolSpec("research_load_skill",
        "İzole araştırma beceri indeksinden konuya en alakalı 1-3 SKILL.md dosyasını tembel olarak yükler (sıfır token şişmesi).",
        obj("topic" to str("Araştırma konusu veya beceri anahtar kelimesi"), "max_skills" to int("En fazla beceri (1-3)"), required = listOf("topic")))
    private val researchSaveReportSpec = ToolSpec("research_save_report",
        "Doğrulanmış Araştırma Raporunu kaynak URL'leri, tarih ve güven derecesiyle kaydeder (kod yazan botlar salt-okunur bağlam olarak okur).",
        obj(
            "title" to str("Rapor başlığı"),
            "query" to str("Araştırma sorusu"),
            "summary" to str("Kısa özet"),
            "findings_markdown" to str("Detaylı bulgular (Markdown)"),
            "source_urls" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Kaynak URL listesi"),
            "confidence" to str("YÜKSEK | ORTA | DÜŞÜK"),
            required = listOf("title", "summary"),
        ))
    private val storeComplianceAuditSpec = ToolSpec("store_compliance_audit",
        "Repodaki AndroidManifest, Gradle, ağ güvenliği ve iOS Info.plist dosyalarını Play Store / App Store ret kurallarına göre BLOCKER/WARN/PASS olarak denetler.",
        obj("repo" to str(repoDesc), "ref" to str("Branch"), required = emptyList()))
    private val parallelSubagentsSpec = ToolSpec("parallel_subagents",
        "En fazla 3 bağımsız araştırma/analiz alt görevini salt okunur paralel alt-ajanlarla eşzamanlı koşturur.",
        obj("tasks" to JSONObject().put("type", "array").put("description", "Her biri {role, goal, paths} içeren görev listesi")
            .put("items", obj("role" to str("Alt-ajan rolü"), "goal" to str("Araştırma görevi"),
                "paths" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))),
            required = listOf("tasks")))
    private val parallelSwarmSpec = ToolSpec("parallel_swarm",
        "En fazla 3 ayrık dosya grubunu paralel alt-ajan editörleriyle eşzamanlı düzenler, VPS/yerel kapılardan geçirip tek commit yapar.",
        obj("repo" to str(repoDesc), "branch" to str("Hedef branch"), "base_branch" to str("Kaynak branch"),
            "message" to str("Commit mesajı"),
            "tasks" to JSONObject().put("type", "array").put("description", "Her biri çakışmasız {role, goal, paths} içeren alt görevler")
                .put("items", obj("role" to str("İşçi rolü"), "goal" to str("Değişiklik talimatı"),
                    "paths" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))),
            required = listOf("branch", "tasks")))

    /** Oturum boyunca talep üzerine açılan ikincil araç grupları (lazy tool schema loading). */
    val unlockedToolGroups = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    fun resetDiscoveredGroups() {
        unlockedToolGroups.clear()
    }

    /** İstek metnindeki niyet ipuçlarına göre ilgili ikincil grupları sıfır maliyetle ön-açar. */
    fun unlockToolGroupsForText(text: String) {
        val q = text.lowercase()
        if (Regex("\\b(pr|pull request|merge|branch|release|sürüm|workflow|apk|lint|derle|ci)\\b").containsMatchIn(q)) unlockedToolGroups += "ops"
        if (Regex("\\b(rename|taşı|move|refactor|codemod|mutasyon|mutation|import)\\b").containsMatchIn(q)) unlockedToolGroups += "refactor"
        if (Regex("\\b(sembol|symbol|referans|reference|impact|etki|semantic|nerede)\\b").containsMatchIn(q)) unlockedToolGroups += "intel"
        if (Regex("\\b(docs|doküman|kütüphane|api|sdk|markdown|fetch_md|pdf)\\b").containsMatchIn(q)) unlockedToolGroups += "docs"
        if (Regex("\\b(store|play store|app store|compliance|mağaza|denetle|yayın)\\b").containsMatchIn(q)) unlockedToolGroups += "ops"
        if (Regex("\\b(blender|manim|remotion|video|emülatör|emulator|screenshot|cloud)\\b").containsMatchIn(q)) unlockedToolGroups += "cloud"
        if (Regex("\\b(browser|tarayıcı|playwright|tıkla|sayfa|form|login|dom)\\b").containsMatchIn(q)) unlockedToolGroups += "browser"
        if (Regex("\\b(batch|toplu|tüm dosyalar|migration|betik|script)\\b").containsMatchIn(q)) unlockedToolGroups += "refactor"
        if (Regex("\\b(swarm|paralel yaz|modül|dağıt)\\b").containsMatchIn(q)) unlockedToolGroups += "refactor"
        if (Regex("\\b(lsp|definition|hover|tip)\\b").containsMatchIn(q)) unlockedToolGroups += "intel"
        if (Regex("\\b(paralel|subagent|ajan|incele)\\b").containsMatchIn(q)) unlockedToolGroups += "intel"
        if (q.contains("mcp")) unlockedToolGroups += "mcp"
    }

    fun activeSpecs(writer: Boolean): List<ToolSpec> {
        val full = if (writer) specs else readOnlySpecs
        if (!settings.lazyToolSchemas) return full
        val groups = unlockedToolGroups.toSet()
        if ("all" in groups) return full
        return full.filter { spec ->
            val group = groupOfTool(spec.name)
            group == "core" || group in groups
        }
    }

    fun compactDeferredCatalog(writer: Boolean): String {
        if (!settings.lazyToolSchemas) return ""
        val full = if (writer) specs else readOnlySpecs
        val groups = unlockedToolGroups.toSet()
        if ("all" in groups) return ""
        val hidden = full.map { it.name to groupOfTool(it.name) }.filter { it.second != "core" && it.second !in groups }
        if (hidden.isEmpty()) return ""
        val byGroup = hidden.groupBy({ it.second }, { it.first })
            .entries.joinToString("; ") { (g, names) -> "$g(${names.take(5).joinToString(",")}${if (names.size > 5) ",..." else ""})" }
        return "TALEPTE AÇILACAK ARAÇLAR (discover_tools ile yükle): $byGroup"
    }

    private fun groupOfTool(name: String): String = when {
        name.startsWith("mcp_") -> "mcp"
        name in setOf("github_create_branch", "github_create_pull_request", "github_merge_pull_request",
            "github_releases", "github_run_workflow", "github_api", "lint", "build_apk", "store_compliance_audit") -> "ops"
        name in setOf("code_mod_rename_symbol", "code_mod_update_imports", "code_mod_move_file",
            "codemod", "mutation_test", "run_batch_script", "parallel_swarm") -> "refactor"
        name in setOf("github_list_symbols", "github_find_impact", "find_references",
            "read_symbol", "semantic_search", "lsp_query", "parallel_subagents") -> "intel"
        name in setOf("fetch_live_docs", "lookup_docs", "fetch_md", "research_load_skill", "research_save_report") -> "docs"
        name in setOf("run_cloud_tool", "vps_visual_qa", "vps_run_shell", "vps_verify_web_ui", "vps_security_gate") -> "cloud"
        name == "browser_action" -> "browser"
        else -> "core"
    }

    private fun hybridVpsBridgeEnabled(): Boolean =
        settings.executionMode == com.suarez.coder.execution.ExecutionMode.HYBRID_PHONE_VPS &&
            settings.sandboxUrl.isNotBlank() && activeBotProfile?.sanitized()?.readOnly != true

    private fun hybridVpsBridgeSpecs(): List<ToolSpec> = if (hybridVpsBridgeEnabled()) {
        listOf(vpsRunShellSpec, vpsVerifyWebUiSpec, vpsSecurityGateSpec)
    } else emptyList()

    val specs: List<ToolSpec> get() = listOf(webSearch, webFetch, listRepos, getTree, readFile, readFiles, patchFile, applyDiff, replaceLines, writeFiles,
        createBranch, createPr, mergePr, releases, runWorkflow, searchCode, ciWait, ciErrors, githubApi, loadSkill, runCloudTool,
        lintSpec, buildApkSpec, discoverTools, stateUpdateSpec, readMemoryPageSpec, searchMemoryPagesSpec, browserActionSpec, runBatchScriptSpec, vpsVisualQaSpec) + extraSpecs(true) + hybridVpsBridgeSpecs()

    /** Tools the architect may use while planning (github_api is restricted to GET at run time). */
    val readOnlySpecs: List<ToolSpec> get() = listOf(webSearch, webFetch, listRepos, getTree, readFile, readFiles, searchCode, ciErrors,
        githubApi, submitPlan, loadSkill, discoverTools, stateUpdateSpec, readMemoryPageSpec, searchMemoryPagesSpec) + extraSpecs(false)

    /** Optional tools, in a fixed order so the tool list (part of the cached prefix) only changes with the settings. */
    private fun extraSpecs(writer: Boolean): List<ToolSpec> = buildList {
        add(fetchMdSpec)
        add(researchLoadSkillSpec)
        add(researchSaveReportSpec)
        add(storeComplianceAuditSpec)
        if (settings.docsLookup) add(fetchLiveDocs)
        add(listSymbols)
        add(findImpact)
        add(findReferences)
        add(readSymbol)
        add(lspQuerySpec)
        add(parallelSubagentsSpec)
        if (writer) {
            add(codeModRename)
            add(codeModImports)
            add(codeModMove)
            add(parallelSwarmSpec)
        }
        if (writer && cloudOps != null) { add(codemod); add(mutationTest) }
        if (settings.semanticSearch && semantic != null && settings.geminiKey.isNotBlank()) add(semanticSearch)
        if (writer && settings.todoList) add(updateTodos)
        mcpRegistry().bound().filter { writer || !it.write }.forEach { b ->
            add(ToolSpec(b.qualifiedName, "MCP ${b.server.name} / ${b.tool}. ${b.description.take(140)}",
                obj("arguments_json" to str("JSON nesnesi"))))
        }
    }

    /** Set by the Agent when it has app storage. */
    var semantic: com.suarez.coder.context.SemanticIndex? = null

    /** Local import/call graph. Signature checks read it; they do not call a model. */
    val dependencyGraph = com.suarez.coder.context.RepoDependencyGraph()
    val symbolIndex = com.suarez.coder.context.SymbolIndexer(dependencyGraph)
    val symbolContractGuard by lazy { com.suarez.coder.mesh.SymbolContractGuard(dependencyGraph, symbolIndex) }

    /** Runs before a commit with (path, before, after); throws ToolException to block it (self-review). */
    var preCommit: (suspend (repo: String, branch: String, changes: List<Triple<String, String?, String?>>) -> Unit)? = null
    /** Called after every commit with (repo, commit result text, changed paths, new files): the risk model's data. */
    var afterCommit: ((repo: String, result: String, paths: List<String>, newFiles: Int) -> Unit)? = null
    /** Called after every committed edit with the exact (path, before, after) triples (for Merkle-AST learning). */
    var onCommittedDiffs: ((repo: String, branch: String, staged: List<Triple<String, String?, String?>>) -> Unit)? = null

    /** Warnings from the commit checks, appended to the commit result so the model sees them. */
    val commitNotes = ArrayList<String>()

    private fun notes(): String = if (commitNotes.isEmpty()) "" else "\n" + commitNotes.joinToString("\n").also { commitNotes.clear() }

    /** Runs before the first write to a branch (checkpoint). */
    var beforeWrite: (suspend (repo: String, branch: String) -> Unit)? = null

    /** Set by the Agent when it has app storage (not for evolution agents). */
    var skills: com.suarez.coder.skills.SkillRepository? = null
    var cloud: com.suarez.coder.cloudtools.CloudToolRunner? = null

    /** The repository skills belong to: the pinned context repo, else the default repo. */
    fun activeRepo(): String = normalizeRepo(repoOverride ?: settings.contextRepo.ifBlank { settings.defaultRepo })

    /** Exam runs: the repo to use when a tool call names none. */
    var repoOverride: String? = null
    /** Chat/run-scoped base branch used when a write tool omits an explicit branch. */
    var branchOverride: String? = null
    /** Active bot profile when invoked from BotRunnerPool / AgentBotWorker (enforces ResearcherBot read-only hard policy). */
    var activeBotProfile: com.suarez.coder.bots.BotProfile? = null
    var researchSkillLoader: com.suarez.coder.bots.ResearchSkillLoader? = null
    var researchReportStore: com.suarez.coder.bots.ResearchReportStore? = null
    var researchEvolutionBridge: com.suarez.coder.evolution.ResearchToEvolutionBridge? = null

    private val needMoreInfo = ToolSpec("need_more_info",
        "Plan için harita ve bağlam yetmiyorsa çağır: istediğin dosyalar (en fazla 3) verilir ve okuma/GitHub araçların açılır.",
        obj("reason" to str("Neden daha fazla bilgi gerekiyor (kısa)"),
            "paths" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Okunacak dosya yolları (en fazla 3)"),
            required = listOf("reason")))

    /** The architect hands small changes and repository operations (PRs, merges, workflows) to the executor. */
    val delegateToExecutor = ToolSpec("delegate_to_executor",
        "İşi planlamadan doğrudan Uygulayıcı'ya verir: tek dosyalık düzeltmeler, küçük değişiklikler ve GitHub işlemleri " +
            "(branch, PR, merge, workflow) için. Uygulayıcı tüm araçlara sahiptir.",
        obj("instructions" to str("Uygulayıcı'ya kısa ve net talimat: ne yapılacak, hangi dosya/PR"), required = listOf("instructions")))

    /**
     * Everything the architect ever sees, in one fixed list (same tools on every call keep the prompt prefix cacheable):
     * plan, ask for up to 3 files, or delegate. No read loop, no write, no repository operation.
     */
    val singleShotSpecs: List<ToolSpec> = listOf(submitPlan, needMoreInfo, delegateToExecutor)

    companion object {
        const val MAX_VISUAL_PROBES = 4
        /** Planning roles: read-only, whatever a caller passes (enforced in [execute], not only in the prompt). */
        val ARCHITECT_ROLES = setOf("architect", "planner")
        const val REF_SCAN_FILES = 150

        /** Bu eşikten uzun MEVCUT dosyada github_write_files hatası patch_file'a yönlendirilir (VPS paritesi). */
        const val LARGE_FILE_PATCH_LINES = 300

        /**
         * Büyük mevcut dosyayı baştan yazma denemesi kesik/hata verdiğinde modele açık cerrahi yol gösterir:
         * 300+ satırlık mevcut dosyada `patch_file`, yeni dosyalarda tek seferde 1 dosya.
         */
        internal fun writeFilesRecoveryHint(files: List<GitHub.FileChange>, befores: Map<String, String?>): String {
            val bigExisting = files.filter { f ->
                !f.delete && f.content != null &&
                    (befores[f.path]?.replace("\r\n", "\n")?.split("\n")?.size ?: 0) > LARGE_FILE_PATCH_LINES
            }
            val newFiles = files.filter { !it.delete && it.content != null && befores[it.path] == null }
            if (bigExisting.isEmpty() && newFiles.size <= 1) return ""
            val sb = StringBuilder()
            if (bigExisting.isNotEmpty()) {
                sb.append("\nYönlendirme: ").append(bigExisting.joinToString(", ") { it.path })
                    .append(" mevcut ve $LARGE_FILE_PATCH_LINES satırdan uzun; tüm içeriği github_write_files ile baştan yazma. ")
                    .append("patch_file kullan: yalnızca değişen blokları old_block/new_block ile cerrahi yamala (EOF kesilmesini ve bu hatayı önler).")
            }
            if (newFiles.size > 1) {
                sb.append("\nYeni dosyaları tek seferde 1 dosya olarak yaz: her github_write_files çağrısında yalnızca tek yeni dosya gönder.")
            }
            return sb.toString()
        }
        /** CI polling interval; tests shorten it. */
        @Volatile var CI_POLL_MS = 15_000L

        /** Tools that change files, run things or change the repository. */
        val WRITE_TOOLS = setOf("github_write_files", "patch_file", "github_apply_diff", "replace_lines", "github_create_branch", "github_create_pull_request",
            "github_merge_pull_request", "github_run_workflow", "ci_wait", "run_cloud_tool", "codemod", "mutation_test", "build_apk",
            "code_mod_rename_symbol", "code_mod_update_imports", "code_mod_move_file", "run_batch_script", "vps_visual_qa", "parallel_swarm",
            "vps_run_shell", "vps_verify_web_ui", "vps_security_gate")

        /** Hard guard for planning roles: only read tools, and github_api only with GET. */
        fun architectDenied(name: String, method: String?): String? {
            if (name in WRITE_TOOLS || name !in READ_TOOLS) return "Mimar salt okunurdur: '$name' kullanılamaz. Kod ve GitHub işlemleri Uygulayıcı'nındır."
            if (name == "github_api" && (method ?: "GET").uppercase() != "GET") return "Mimar salt okunurdur: yalnızca GET istekleri."
            return null
        }

        val OPS_TOOLS = setOf("github_create_branch", "github_create_pull_request", "github_merge_pull_request", "github_run_workflow", "ci_wait", "github_api")
        private val READ_TOOLS = setOf("web_search", "web_fetch", "github_list_repos", "github_get_tree", "github_read_file",
            "github_read_files", "github_search_code", "ci_errors", "github_releases", "github_api", "submit_plan", "load_skill",
            "lookup_docs", "fetch_live_docs", "fetch_md", "research_load_skill", "research_save_report",
            "store_compliance_audit", "semantic_search", "update_todos", "update", "read_memory_page", "search_memory_pages",
            "find_references", "read_symbol", "github_find_impact", "github_list_symbols", "discover_tools", "lsp_query", "parallel_subagents")

        /**
         * Access rule. Full access: everything. readOnly: read tools and GET requests only. readOnly + allowOps (architect):
         * read tools plus repository operations, but never direct code edits (those go through the plan and the editor).
         * Returns an error message, or null when allowed.
         */
        fun accessError(name: String, method: String?, readOnly: Boolean, allowOps: Boolean): String? {
            if (!readOnly) return null
            if (allowOps && name in OPS_TOOLS) return null
            if (name !in READ_TOOLS) return if (allowOps) "Mimar kodu doğrudan değiştiremez: kod değişikliklerini submit_plan ile Uygulayıcı'ya ver ($name)."
                else "Bu modda bu araç kullanılamaz: $name"
            if (name == "github_api" && (method ?: "GET").uppercase() != "GET") return "Bu modda yalnızca GET istekleri yapılabilir."
            return null
        }
    }

    fun needsApproval(call: ToolCall): Boolean = when {
        call.name.startsWith("mcp_") -> mcpRegistry().needsApproval(call.name)
        call.name == "browser_action" -> call.args.optString("action", "open").lowercase() in setOf("click", "type", "eval")
        call.name == "github_write_files" || call.name == "patch_file" || call.name == "github_apply_diff" || call.name == "replace_lines" ||
            call.name == "github_create_branch" ||
            call.name == "github_create_pull_request" || call.name == "github_merge_pull_request" ||
            call.name == "github_run_workflow" || call.name == "run_cloud_tool" || call.name == "codemod" ||
            call.name == "mutation_test" || call.name == "code_mod_rename_symbol" ||
            call.name == "code_mod_update_imports" || call.name == "code_mod_move_file" ||
            call.name == "run_batch_script" || call.name == "parallel_swarm" || call.name == "vps_run_shell" ||
            call.name == "vps_verify_web_ui" || call.name == "vps_security_gate" -> true
        call.name == "github_api" -> call.args.optString("method", "GET").uppercase() != "GET"
        else -> false
    }

    private suspend fun filterFor(repo: String, ref: String?): FileFilter {
        val key = "$repo@${ref ?: ""}"
        gitignores[key]?.let { return it }
        val gi = runCatching {
            val vpsFiles = if (vpsSelected()) hotBackend().readRepoFiles(repo, ref ?: "", listOf(".gitignore")) else null
            if (vpsFiles != null) vpsFiles[".gitignore"] else github.readFileRaw(repo, ".gitignore", ref)
        }.getOrNull()
        return FileFilter(gi).also { gitignores[key] = it }
    }

    suspend fun filteredTree(repo: String, ref: String?): List<GitHub.TreeEntry> {
        val entries = if (vpsSelected()) {
            runCatching { hotBackend().readRepoTree(repo, ref ?: "") }.getOrNull()
                ?.map { (p, sz) -> GitHub.TreeEntry(p, sz) }
                ?: github.treeEntries(repo, ref)?.second
        } else {
            github.treeEntries(repo, ref)?.second
        } ?: return emptyList()
        val f = filterFor(repo, ref)
        return entries.filter { !f.isExcluded(it.path, it.size) }
    }

    fun normalizeRepo(r: String) = r.trim().removePrefix("https://github.com/").trim('/').removeSuffix(".git")

    suspend fun execute(call: ToolCall, readOnly: Boolean = false, allowOps: Boolean = false, role: String? = null): String {
        // Küçük modellerin bozuk argümanları 0-token ile onarılır (takma ad, çit, tırnaklı int).
        val a = ToolCallAutoHealer.heal(call.name, call.args)
        fun s(k: String) = a.optString(k).takeIf { a.has(k) && !a.isNull(k) && it.isNotBlank() }
        fun req(k: String) = s(k) ?: throw ToolException("'$k' parametresi gerekli")
        fun i(k: String) = if (a.has(k) && !a.isNull(k)) a.optInt(k) else null
        fun repo(): String {
            val r = s("repo") ?: repoOverride ?: settings.defaultRepo.takeIf { it.isNotBlank() } ?: throw ToolException("'repo' parametresi gerekli")
            return normalizeRepo(r)
        }
        activeBotProfile?.let { profile ->
            com.suarez.coder.bots.BotPolicyGateway.enforceToolAllowedOrThrow(profile, call.name, s("method"))
        }
        if (call.name.startsWith("mcp_")) {
            if (mcpRegistry().needsApproval(call.name) && (readOnly || role in ARCHITECT_ROLES)) {
                throw ToolException("Mimar veya salt okunur mod yazma etkili MCP aracını çalıştıramaz: ${call.name}")
            }
        } else {
            if (role in ARCHITECT_ROLES) architectDenied(call.name, s("method"))?.let { throw ToolException(it) }
            accessError(call.name, s("method"), readOnly, allowOps)?.let { throw ToolException(it) }
        }

        antiLoop.observe(call.name, a.toString()).let { d ->
            if (d.blocked) throw ToolException(antiLoop.blockMessage(call.name, d.repeats))
        }
        npuImpact?.noteToolCall(call.name)
        if (call.name == "github_read_file") readGate.markRead(s("path") ?: "")
        if (call.name == "github_read_files") Args.stringList(a, "paths")?.forEach { readGate.markRead(it) }

        val result = when (call.name) {
            "web_search" -> com.suarez.coder.security.UntrustedDataBoundary.wrap("web_search", web.search(req("query")))
            "web_fetch" -> com.suarez.coder.security.UntrustedDataBoundary.wrap("web_fetch", web.fetch(req("url"), i("start") ?: 0, query = s("query")))
            "github_list_repos" -> github.listRepos()
            "github_get_tree" -> {
                val repo = repo(); val ref = s("ref")
                val vpsEntries = if (vpsSelected()) runCatching { hotBackend().readRepoTree(repo, ref ?: "") }.getOrNull() else null
                if (vpsEntries != null) {
                    val f = filterFor(repo, ref)
                    val shown = vpsEntries.filter { !f.isExcluded(it.first, it.second) }
                    "[VPS SSD · ${shown.size} dosya]\n" + shown.joinToString("\n") { it.first }
                } else {
                    val f = filterFor(repo, ref)
                    github.tree(repo, ref) { !f.isExcluded(it.path, it.size) }
                }
            }
            "github_read_file" -> {
                val path = req("path")
                if (FileFilter.isBinaryOrLock(path) && !a.optBoolean("force")) {
                    throw ToolException("$path binary/lock dosyası olduğu için filtrelendi (token israfı). Gerçekten gerekiyorsa force=true ile oku.")
                }
                val repo = repo(); val ref = s("ref"); val start = i("start_line"); val end = i("end_line")
                val vpsText = vpsReadSingle(repo, path, ref)
                if (vpsText != null) formatFileRead(path, vpsText, start, end)
                else github.readFile(repo, path, ref, start, end)
            }
            "github_read_files" -> readMany(repo(), Args.stringList(a, "paths")?.takeIf { it.isNotEmpty() }
                ?: throw ToolException("'paths' dosya yolu dizisi olmalı, ör. {\"paths\": [\"app/src/A.kt\", \"build.gradle.kts\"]}"), s("ref"))
            "ci_wait" -> ciWait(repo(), s("ref"), (i("timeout_minutes") ?: 15).coerceIn(1, 30))
            "ci_errors" -> ciErrors(repo(), a.optLong("run_id").takeIf { it > 0 } ?: throw ToolException("'run_id' gerekli"))
            "patch_file" -> {
                val repoName = repo()
                val path = req("path")
                val targetBranch = s("branch")
                    ?: branchOverride?.takeIf { it.isNotBlank() }
                    ?: settings.contextRef.ifBlank { settings.defaultBranch }.ifBlank { null }
                    ?: github.defaultBranch(repoName)
                val commitMsg = s("message") ?: "patch: ${path.substringAfterLast('/')}"
                patchFile(repoName, targetBranch, path, a, commitMsg, s("base_branch"))
            }
            "github_apply_diff" -> applyDiff(repo(), req("branch"), req("message"), req("diff"), s("base_branch"))
            "replace_lines" -> replaceLines(repo(), req("branch"), req("path"), i("start_line") ?: throw ToolException("'start_line' gerekli"),
                i("end_line") ?: throw ToolException("'end_line' gerekli"), a.optString("new_lines"), req("message"), s("base_branch"))
            "github_write_files" -> {
                val arr = a.optJSONArray("files") ?: throw ToolException("'files' dizisi gerekli")
                val files = (0 until arr.length()).map {
                    val f = arr.getJSONObject(it)
                    GitHub.FileChange(f.getString("path"), if (f.isNull("content")) null else f.optString("content"), f.optBoolean("delete"))
                }
                val repo = repo(); val branch = req("branch"); val base = s("base_branch")
                val befores = files.associate { f -> f.path to runCatching { readForEdit(repo, branch, base, f.path) }.getOrNull() }
                try {
                files.forEach { f ->
                    if (!f.delete) {
                        readGate.block(f.path, exists = befores[f.path] != null)?.let { throw ToolException(it) }
                    }
                }
                val problems = files.filter { !it.delete && it.content != null }.mapNotNull { f ->
                    CodeValidator.validate(f.path, befores[f.path], f.content!!)?.let { "${f.path}: $it" }
                }
                if (problems.isNotEmpty()) throw ToolException("Yerel kontrol başarısız, hiçbir şey yazılmadı:\n" + problems.joinToString("\n"))
                commitNotes.clear()
                files.forEach { f ->
                    if (!f.delete && f.content != null) {
                        val d = oscillation.observe(f.path, f.content)
                        if (d.escalate) throw ToolException("Salınım eşiği aşıldı (${f.path}: aynı bölge A-B-A). Bu yazma uygulanmadı; farklı bir yama kullan.")
                    }
                }
                val staged = files.map { Triple(it.path, befores[it.path], if (it.delete) null else it.content) }
                assertSignatures(staged)
                assertSecurity(staged)
                assertVpsDiagnostics(repo, branch, staged)
                preCommit?.invoke(repo, branch, staged)
                beforeWrite?.invoke(repo, branch)
                val withNotes = attachNotes?.invoke(repo, branch, files) ?: files
                github.commitFiles(repo, branch, req("message"), withNotes, base).also { r ->
                    files.forEach { f -> if (!f.delete) readGate.markRead(f.path) }
                    afterCommit?.invoke(repo, r, files.map { it.path }, files.count { !it.delete && befores[it.path] == null })
                    onCommittedDiffs?.invoke(repo, branch, staged)
                } + staleNote(files.map { it.path }) + notes()
                } catch (e: ToolException) {
                    val hint = writeFilesRecoveryHint(files, befores)
                    if (hint.isEmpty()) throw e
                    throw ToolException((e.message ?: "Yazma başarısız.") + hint)
                }
            }
            "github_create_branch" -> github.createBranch(repo(), req("branch"), s("from"))
            "github_create_pull_request" -> {
                val rName = repo()
                val prTitle = req("title")
                val prHead = req("head")
                val prBody = s("body")
                github.createPullRequest(rName, prTitle, prHead, s("base"), prBody).also { out ->
                    runCatching {
                        com.suarez.coder.memory.MemoryRuntime.semanticMemoryHub().archivePrSummary(
                            repoKey = rName,
                            title = prTitle,
                            branch = prHead,
                            summary = (prBody ?: out).take(800),
                            relatedFiles = emptyList(),
                        )
                    }
                }
            }
            "github_merge_pull_request" -> {
                val mergeNumber = i("number") ?: throw ToolException("'number' gerekli")
                if (settings.adversarialCritic) runAdversarialCritic(repo(), mergeNumber)
                shipGuard.hold(settings.autoShip, settings.visualQa, settings.adversarialCritic)?.let { throw ToolException(it) }
                if (settings.storeComplianceGate) {
                    val report = auditStoreCompliance(repo(), s("ref"))
                    if (report.blocksPublish) {
                        throw ToolException("Mağaza Uyumluluk Kapısı merge işlemini durdurdu:\n${report.summary()}")
                    }
                }
                github.mergePullRequest(repo(), mergeNumber,
                    (s("method") ?: "merge").lowercase(), s("commit_title"))
            }
            "github_run_workflow" -> github.dispatchWorkflow(repo(), req("workflow"), s("ref"),
                s("inputs_json")?.let { runCatching { JSONObject(it) }.getOrElse { throw ToolException("inputs_json geçerli bir JSON nesnesi değil") } })
            "github_releases" -> github.releases(repo(), i("limit") ?: 5)
            "github_search_code" -> vpsFirstSearchCode(repo(), req("query")) ?: github.searchCode(req("query"))
            "lint" -> lint(repo(), s("ref"), s("command"), (i("timeout_minutes") ?: 15).coerceIn(1, 30))
            "build_apk" -> buildApk(repo(), s("ref"), s("branch"))
            "github_api" -> {
                val apiPath = req("path")
                val rawOut = github.raw(s("method") ?: "GET", apiPath, s("body"))
                if (apiPath.contains("/issues") || apiPath.contains("/pulls") || apiPath.contains("/comments")) {
                    com.suarez.coder.security.UntrustedDataBoundary.wrap("github_api:$apiPath", rawOut)
                } else rawOut
            }
            "load_skill" -> skills?.load(req("name"), activeRepo(), s("file")) ?: "Yetenek sistemi bu oturumda kullanılamıyor."
            "lookup_docs", "fetch_live_docs" -> com.suarez.coder.security.UntrustedDataBoundary.wrap(
                "docs:${req("library")}",
                liveDocs().fetch(req("library"), req("topic"), s("version"), settings.context7Key, settings.docsLlmsUrl.ifBlank { null }),
            )
            "fetch_md" -> runFetchMd(req("url"))
            "research_load_skill" -> {
                val topic = req("topic")
                val maxSkills = (i("max_skills") ?: 3).coerceIn(1, 3)
                val loader = researchSkillLoader ?: return@execute "Araştırma beceri yükleyicisi bağlı değil."
                loader.loadSkillsOnDemand(topic, maxSkills) { relPath ->
                    if (vpsSelected()) hotBackend().readResearchSkill(relPath) else null
                }
            }
            "research_save_report" -> {
                val title = req("title")
                val summary = req("summary")
                val query = s("query") ?: title
                val findings = s("findings_markdown") ?: summary
                val urls = Args.stringList(a, "source_urls").orEmpty()
                val conf = (s("confidence") ?: "ORTA").uppercase()
                val report = com.suarez.coder.bots.ResearchReport(
                    title = title,
                    query = query,
                    summary = summary,
                    findingsMarkdown = findings,
                    sourceUrls = urls,
                    confidence = conf,
                )
                researchReportStore?.save(report)
                val proposal = runCatching { researchEvolutionBridge?.enqueueFromReport(report) }.getOrNull()
                val propNote = if (proposal != null) " · Evrim önerisi kuyruğa alındı (${proposal.id})" else ""
                "Araştırma Raporu kaydedildi (${report.id}): ${report.title} · ${urls.size} kaynak · Güven: $conf$propNote"
            }
            "store_compliance_audit" -> auditStoreCompliance(repo(), s("ref")).summary()
            "github_list_symbols" -> listSymbols(repo(), s("ref"), req("path"))
            "github_find_impact" -> findImpact(repo(), s("ref"), req("path"), s("symbolName") ?: s("symbol"))
            "find_references" -> findReferences(repo(), s("ref"), req("symbol").trim())
            "read_symbol" -> {
                s("path")?.let { readGate.markRead(it) }
                vpsFirstSymbols(repo(), req("symbol").trim(), s("path")) ?: readSymbol(repo(), s("ref"), req("symbol").trim(), s("path"))
            }
            "code_mod_rename_symbol" -> codeMod(repo(), req("branch"), s("base_branch"), s("message") ?: "code-mod rename") { engine ->
                engine.rename(req("oldName"), req("newName"), Args.stringList(a, "scopePaths"), a.optBoolean("includeStrings", false))
            }
            "code_mod_update_imports" -> codeMod(repo(), req("branch"), s("base_branch"), s("message") ?: "code-mod imports") { engine ->
                engine.updateImports(req("oldPrefix"), req("newPrefix"), Args.stringList(a, "scopePaths"))
            }
            "code_mod_move_file" -> codeMod(repo(), req("branch"), s("base_branch"), s("message") ?: "code-mod move") { engine ->
                engine.move(req("fromPath"), req("toPath"), if (a.has("updateReferences")) a.optBoolean("updateReferences") else true)
            }
            "codemod" -> vpsFirstJob("codemod", a.toString())
                ?: (cloudOps ?: throw ToolException("Codemod bu oturumda kullanılamıyor.")).codemod(repo(), req("branch"), s("base_branch"), a)
            "mutation_test" -> vpsFirstJob("mutation_test", a.toString())
                ?: (cloudOps ?: throw ToolException("Mutasyon testi bu oturumda kullanılamıyor.")).mutation(repo(), req("branch"), req("path"),
                    i("start_line"), i("end_line"), Args.stringList(a, "tests"))
            "update_todos" -> com.suarez.coder.agent.Todos.ack(com.suarez.coder.agent.Todos.parse(a))
            "update" -> recordStateUpdate(
                previousStep = req("previous_step"),
                plan = req("plan"),
                nextStep = req("next_step"),
            )
            "read_memory_page" -> {
                val pageId = i("page_id") ?: throw ToolException("'page_id' parametresi gerekli")
                memoryMmu.readMemoryPage(pageId, i("start_line"), i("end_line"))
            }
            "search_memory_pages" -> memoryMmu.searchMemoryPagesFormatted(req("query"), (i("top_k") ?: 3).coerceIn(1, 10))
            "semantic_search" -> vpsFirstSearchCode(repo(), req("query"))
                ?: (semantic ?: throw ToolException("Anlamsal arama bu oturumda kullanılamıyor.")).search(repo(), s("ref"), req("query"))
            "run_cloud_tool" -> runCloud(repo(), req("tool"), req("script_path"), s("output_dir"), s("branch"), s("blender_version"),
                listOf("app_dir", "composition", "requirements").mapNotNull { k -> s(k)?.let { k to it } }.toMap())
            "vps_run_shell" -> runHybridVpsTool("run_shell", a)
            "vps_verify_web_ui" -> runHybridVpsTool("verify_web_ui", a)
            "vps_security_gate" -> runHybridVpsTool("security_gate", a)
            "browser_action" -> runBrowserAction(
                sessionId = s("session_id") ?: "default",
                action = req("action"),
                url = s("url"),
                selector = s("selector"),
                text = a.optString("text").takeIf { a.has("text") && !a.isNull("text") },
                script = s("script"),
                submit = a.optBoolean("submit", false),
                fullPage = a.optBoolean("full_page", false),
            )
            "discover_tools" -> discoverToolsGroup(req("query"), !readOnly)
            "lsp_query" -> runLspQuery(repo(), s("branch") ?: s("ref") ?: "", req("path"), i("line") ?: 0, i("character") ?: 0, s("action") ?: "definition")
            "run_batch_script" -> runBatchScript(repo(), req("branch"), s("base_branch"), s("message") ?: "batch script transform", req("script"))
            "vps_visual_qa" -> runVpsVisualQa(repo(), s("branch") ?: s("ref") ?: "", s("test_filter") ?: "*ScreenshotTest*")
            "parallel_subagents" -> runParallelSubagents(a)
            "parallel_swarm" -> runParallelSwarm(repo(), req("branch"), s("base_branch"), s("message") ?: "swarm parallel update", a)
            else -> if (call.name.startsWith("mcp_")) mcpCall(call.name, s("arguments_json")) else throw ToolException("Bilinmeyen araç: ${call.name}")
        }
        if (call.name in setOf("patch_file", "github_apply_diff", "replace_lines", "github_write_files", "github_merge_pull_request",
                "code_mod_rename_symbol", "code_mod_update_imports", "code_mod_move_file", "run_batch_script", "parallel_swarm") ||
            (call.name == "github_api" && (s("method") ?: "GET").uppercase() != "GET")
        ) onRepoChanged()
        val finalResult = if (call.name in setOf("github_read_file", "github_read_files", "github_search_code")) {
            val focus = listOfNotNull(s("query"), s("path"), s("symbol"))
            com.suarez.coder.mesh.SmartToolOutputCompressor.compressIfLarge(call.name, result, focus)
        } else result
        return finalResult
    }

    /** Cerrahi Search & Replace yaması (`patch_file`): tüm kapılardan (`ProofCarryingPatchGate` dahil) geçer. */
    private suspend fun patchFile(
        repo: String,
        branch: String,
        path: String,
        args: JSONObject,
        message: String,
        base: String?,
    ): String {
        val (blocks, parseErr) = PatchFileTool.parseBlocks(args)
        if (parseErr != null) throw ToolException(parseErr)
        val original = readForEdit(repo, branch, base, path)
            ?: throw ToolException("Dosya mevcut değil: $path (yeni dosya için github_write_files kullan).")
        readGate.block(path, exists = true)?.let { throw ToolException(it) }
        val patched = PatchFileTool.applyBlocks(original, blocks)
        if (!patched.ok) {
            throw ToolException(patched.error ?: "Cerrahi yama uygulanamadı.")
        }
        val content = patched.content
        CodeValidator.validate(path, original, content)?.let { throw ToolException("Yerel kontrol başarısız, hiçbir şey yazılmadı:\n$it") }
        val osc = oscillation.observe(path, content)
        if (osc.escalate) {
            throw ToolException("Salınım eşiği aşıldı ($path: aynı bölge A-B-A). Bu yama uygulanmadı; kök nedeni çöz.")
        }
        val staged = listOf(Triple(path, original, content))
        assertSignatures(staged)
        assertSecurity(staged)
        assertVpsDiagnostics(repo, branch, staged)
        readGate.markRead(path)
        commitNotes.clear()
        preCommit?.invoke(repo, branch, staged)
        beforeWrite?.invoke(repo, branch)
        val changes = listOf(GitHub.FileChange(path, content, false))
        val withNotes = attachNotes?.invoke(repo, branch, changes) ?: changes
        return github.commitFiles(repo, branch, message, withNotes, base).also { r ->
            afterCommit?.invoke(repo, r, listOf(path), 0)
            onCommittedDiffs?.invoke(repo, branch, staged)
        } + "\n$path (${patched.appliedCount} yama) +${patched.linesAdded} −${patched.linesRemoved}" + staleNote(listOf(path)) + notes()
    }

    /** Satır aralığı değişimi: okunmamış dosyada engellenir, yerel kontrol bozulursa hiç yazılmaz. */
    private suspend fun replaceLines(
        repo: String,
        branch: String,
        path: String,
        start: Int,
        end: Int,
        newLines: String,
        message: String,
        base: String?,
    ): String {
        val original = readForEdit(repo, branch, base, path)
            ?: throw ToolException("Dosya mevcut değil: $path (yeni dosya için github_write_files kullan).")
        readGate.block(path, exists = true)?.let { throw ToolException(it) }
        val lines = original.replace("\r\n", "\n").split("\n")
        // Aralık kapısı: start>=1, end>=start, end<=satır sayısı. İhlalde CommitGuards kaydı bırakılır ve yazma reddedilir.
        if (start < 1 || end < start || end > lines.size) {
            val reason = "Geçersiz satır aralığı $start-$end (dosya ${lines.size} satır; start>=1, start<=end<=${lines.size} olmalı)."
            commitNotes += "CommitGuards: replace_lines aralık reddi — $reason"
            throw ToolException(reason + " Dosyayı github_read_file ile okuyup doğru aralığı ver; yeni dosya için github_write_files kullan.")
        }
        val replacement = if (newLines.isEmpty()) emptyList() else newLines.replace("\r\n", "\n").split("\n")
        val content = (lines.subList(0, start - 1) + replacement + lines.subList(end, lines.size)).joinToString("\n")
        CodeValidator.validate(path, original, content)?.let { throw ToolException("Yerel kontrol başarısız, hiçbir şey yazılmadı:\n$it") }
        val staged = listOf(Triple(path, original, content))
        assertSignatures(staged)
        assertSecurity(staged)
        assertVpsDiagnostics(repo, branch, staged)
        readGate.markRead(path)
        commitNotes.clear()
        preCommit?.invoke(repo, branch, staged)
        beforeWrite?.invoke(repo, branch)
        val changes = listOf(GitHub.FileChange(path, content, false))
        val withNotes = attachNotes?.invoke(repo, branch, changes) ?: changes
        val (add, rem) = SearchReplace.lineDelta(original, content)
        return github.commitFiles(repo, branch, message, withNotes, base).also { r ->
            afterCommit?.invoke(repo, r, listOf(path), 0)
            onCommittedDiffs?.invoke(repo, branch, staged)
        } + "\n$path +$add −$rem" + staleNote(listOf(path)) + notes()
    }

    private suspend fun codeMod(
        repo: String,
        branch: String,
        base: String?,
        message: String,
        op: (com.suarez.coder.harness.StructuralRefactorEngine) -> com.suarez.coder.harness.StructuralRefactorEngine.Outcome,
    ): String {
        refreshGraph(repo, branch, limit = Int.MAX_VALUE, retain = false)
        val engine = com.suarez.coder.harness.StructuralRefactorEngine(dependencyGraph)
        val outcome = op(engine)
        if (!outcome.ok) return outcome.summary
        val files = outcome.edits.map { e ->
            GitHub.FileChange(e.path, e.after, delete = e.after == null)
        }
        val staged = outcome.edits.map { Triple(it.path, it.before, it.after) }
        commitNotes.clear()
        assertSecurity(staged)
        assertVpsDiagnostics(repo, branch, staged)
        preCommit?.invoke(repo, branch, staged)
        beforeWrite?.invoke(repo, branch)
        val pushed = engine.commit(outcome) {
            // The commit itself is the single git push below. This callback only marks that the gates passed.
        }
        if (!pushed.ok) return pushed.summary
        return github.commitFiles(repo, branch, message, files, base).also { r ->
            afterCommit?.invoke(repo, r, files.map { it.path }, files.count { it.content != null && dependencyGraph.source(it.path) == null })
            onCommittedDiffs?.invoke(repo, branch, staged)
            outcome.edits.forEach { e ->
                val after = e.after
                if (after == null) dependencyGraph.remove(e.path)
                else dependencyGraph.update(e.path, after.hashCode().toString(), after)
            }
        } + "\n" + outcome.summary
    }

    private suspend fun listSymbols(repo: String, ref: String?, path: String): String {
        refreshGraph(repo, ref)
        return symbolIndex.format(path)
    }

    private suspend fun findImpact(repo: String, ref: String?, path: String, symbol: String?): String {
        refreshGraph(repo, ref)
        return dependencyGraph.formatImpact(path, symbol)
    }

    private suspend fun refreshGraph(repo: String, ref: String?, limit: Int = 100, retain: Boolean = true) {
        val tree = runCatching { github.treeEntries(repo, ref) }.getOrNull() ?: return
        val wanted = tree.second.filter { e ->
            val ext = e.path.substringAfterLast('.', "").lowercase()
            ext in setOf("kt", "java", "py", "gd") && e.size in 1..200_000
        }.take(limit)
        for (e in wanted) {
            if (!dependencyGraph.needs(e.path, e.sha)) continue
            val text = runCatching { github.readFileRaw(repo, e.path, ref) }.getOrNull() ?: continue
            dependencyGraph.update(e.path, e.sha.ifBlank { text.hashCode().toString() }, text)
        }
        if (retain) dependencyGraph.retain(wanted.map { it.path }.toSet())
    }

    /** Blocks the commit when a signature change leaves a caller stale. Cost is zero. */
    private fun assertSignatures(changes: List<Triple<String, String?, String?>>) {
        if (!dependencyGraph.hasIndex()) return
        val tx = com.suarez.coder.harness.StagedTransaction()
        changes.forEach { (path, before, after) -> tx.stage(path, before, after) }
        val gate = com.suarez.coder.harness.PreFlightValidator.signatureGate(dependencyGraph, tx)
        if (gate.blocked) throw ToolException(gate.repairPrompt())
    }

    /** $0 secret and manifest scan. A hit blocks the push before GitHub sees it. */
    private fun assertSecurity(changes: List<Triple<String, String?, String?>>) {
        val tx = com.suarez.coder.harness.StagedTransaction()
        changes.forEach { (path, before, after) -> tx.stage(path, before, after) }
        val gate = com.suarez.coder.harness.PreFlightValidator.securityGate(tx)
        if (gate.blocked) throw ToolException(gate.repairPrompt())
    }

    /**
     * Edit-anında canlı VPS derleyici/LSP doğrulaması (commit'ten ÖNCE çalışır).
     * VPS kapalıysa veya `/v1/lsp/check` desteklemiyorsa sessizce atlanır; hata döndürürse push'u engeller.
     */
    internal suspend fun checkDiagnosticsOnVps(
        repo: String,
        branch: String,
        changes: List<Triple<String, String?, String?>>,
        worktreeId: String? = null,
    ): com.suarez.coder.execution.HotSandboxBackend.DiagnosticsResult? {
        if (!vpsSelected()) return null
        val files = LinkedHashMap<String, String>()
        changes.forEach { (path, _, after) ->
            if (after != null && Regex("\\.(kt|kts|java|py|ts|tsx|js|jsx)$", RegexOption.IGNORE_CASE).containsMatchIn(path)) {
                files[path] = after
            }
        }
        if (files.isEmpty()) return null
        return runCatching { hotBackend().checkDiagnostics(repo, branch, files, worktreeId) }.getOrNull()
    }

    private suspend fun assertVpsDiagnostics(repo: String, branch: String, changes: List<Triple<String, String?, String?>>) {
        val diag = checkDiagnosticsOnVps(repo, branch, changes) ?: return
        if (!diag.ok && (diag.diagnostics.any { it.severity == "error" } || diag.summary.isNotBlank())) {
            throw ToolException(
                "Edit-anında VPS doğrulaması (${diag.tool}, ${diag.elapsedMs}ms) hata buldu, commit YAPILMADI:\n" +
                    diag.summary.take(2_500) +
                    "\nHataları düzeltip yamayı tekrar gönder.",
            )
        }
        if (diag.ok && diag.tool != "none") {
            commitNotes += "[VPS LSP · ${diag.tool} · ${diag.elapsedMs}ms] temiz"
        }
    }

    fun mcpRegistry(): com.suarez.coder.mcp.McpRegistry = com.suarez.coder.mcp.McpRegistry(
        com.suarez.coder.mcp.McpRegistry.serversFromJson(settings.mcpServers),
        com.suarez.coder.mcp.McpRegistry.toolsFromJson(settings.mcpTools),
    )

    /** Alphabetical compact summary for the task, not the stable system prefix. */
    fun mcpTaskContext(): String = mcpRegistry().compactSummary().let { if (it.isBlank()) "" else "MCP\n$it" }

    private fun liveDocs() = com.suarez.coder.docs.LiveDocsProvider(
        docsCacheDir ?: java.io.File(System.getProperty("java.io.tmpdir"), "coder-live-docs"),
        com.suarez.coder.docs.LiveDocsProvider.httpFetcher(),
    )

    private fun discoverToolsGroup(rawQuery: String, writer: Boolean): String {
        val q = rawQuery.trim().lowercase()
        val matched = LinkedHashSet<String>()
        if (q == "all" || q.contains("hepsi") || q.contains("tüm")) matched += "all"
        listOf("ops", "refactor", "intel", "docs", "cloud", "browser", "mcp").forEach { g ->
            if (q.contains(g)) matched += g
        }
        unlockToolGroupsForText(q)
        val full = if (writer) specs else readOnlySpecs
        full.filter { it.name.contains(q, ignoreCase = true) || it.description.contains(q, ignoreCase = true) }
            .forEach { spec ->
                val g = groupOfTool(spec.name)
                if (g != "core") matched += g
            }
        if (matched.isEmpty()) matched += listOf("ops", "intel", "docs")
        unlockedToolGroups.addAll(matched)
        val loaded = activeSpecs(writer).map { it.name }.joinToString(", ")
        return "Araç grupları yüklendi (${matched.joinToString()}). Bir sonraki adımda kullanılabilir araçlar: $loaded"
    }

    fun mcpClient(): com.suarez.coder.mcp.McpClient = com.suarez.coder.mcp.McpClient(
        transport = com.suarez.coder.mcp.defaultMcpTransport(),
        stdioBridge = { server, rpcBody ->
            if (!vpsSelected()) {
                throw ToolException("stdio MCP sunucusu (${server.name}) için Sıcak VPS Sandbox etkin olmalıdır.")
            }
            val cmd = server.stdioCommand.ifBlank { server.endpointUrl.removePrefix("stdio://").trim() }
            val res = hotBackend().proxyMcpStdio(server.name, cmd, server.stdioArgs, rpcBody)
                ?: throw ToolException("VPS stdio MCP köprüsüne ulaşılamadı (${server.name}).")
            if (!res.ok) throw ToolException("stdio MCP hatası (${server.name}): ${res.output}")
            res.output
        },
    )

    private suspend fun mcpCall(qualified: String, argumentsJson: String?): String {
        val bound = mcpRegistry().find(qualified) ?: throw ToolException("MCP aracı yok: $qualified")
        val args = runCatching { org.json.JSONObject(argumentsJson ?: "{}") }.getOrElse { throw ToolException("arguments_json geçerli bir JSON nesnesi değil") }
        val rawMcp = mcpClient().callTool(bound.server, bound.tool, args)
        return com.suarez.coder.security.UntrustedDataBoundary.wrap("mcp:${bound.qualifiedName}", rawMcp)
    }

    private suspend fun runBrowserAction(
        sessionId: String,
        action: String,
        url: String?,
        selector: String?,
        text: String?,
        script: String?,
        submit: Boolean,
        fullPage: Boolean,
    ): String {
        if (!vpsSelected()) {
            throw ToolException("Canlı etkileşimli tarayıcı (browser_action) için Sıcak VPS Sandbox etkin olmalıdır; salt okunur web için web_fetch kullanın.")
        }
        val res = hotBackend().browserAction(sessionId, action, url, selector, text, script, submit, fullPage)
            ?: throw ToolException("VPS tarayıcı servisine (/v1/browser) ulaşılamadı.")
        if (!res.ok) throw ToolException("Tarayıcı hatası: ${res.output}")
        return "[VPS Tarayıcı · ${res.elapsedMs ?: 0}ms]\n" + res.output
    }

    private suspend fun runLspQuery(repo: String, branch: String, path: String, line: Int, character: Int, action: String): String {
        if (!vpsSelected()) return "LSP daemon sorgusu yalnızca Sıcak VPS Sandbox etkinse kullanılabilir."
        val res = hotBackend().queryLsp(repo, branch, path, line, character, action)
            ?: return "LSP daemon yanıt veremedi; read_symbol veya find_references kullan."
        return "[VPS LSP · ${res.elapsedMs ?: 0}ms]\n" + res.output
    }

    private suspend fun runBatchScript(repo: String, branch: String, base: String?, message: String, script: String): String {
        if (!vpsSelected()) throw ToolException("Programatik toplu betik (run_batch_script) için Sıcak VPS Sandbox etkin olmalıdır.")
        val wf = hotBackend().runWorkflowScript(repo, base ?: branch, script)
            ?: throw ToolException("VPS workflow motoruna (/v1/workflow) ulaşılamadı.")
        if (!wf.ok) throw ToolException("Toplu betik başarısız (${wf.elapsedMs}ms):\n${wf.stdout.take(2_500)}")
        if (wf.modifiedFiles.isEmpty()) return "[VPS Workflow · ${wf.elapsedMs}ms] Dosya değişikliği yok.\n${wf.stdout}"

        val befores = wf.modifiedFiles.keys.associateWith { p -> runCatching { readForEdit(repo, branch, base, p) }.getOrNull() }
        val staged = wf.modifiedFiles.entries.map { (p, after) -> Triple(p, befores[p], after) }
        val commitRes = verifyAndCommitBatch(repo, branch, base, message, staged, befores)
        return "[VPS Workflow · ${wf.elapsedMs}ms · ${staged.size} dosya]\n$commitRes\n${wf.stdout.take(1_000)}" + notes()
    }

    /** Toplu yama listesini tüm yerel/VPS/güvenlik kapılarından geçirip tek atomik GitHub commit'i olarak yazar. */
    internal suspend fun verifyAndCommitBatch(
        repo: String,
        branch: String,
        base: String?,
        message: String,
        staged: List<Triple<String, String?, String?>>,
        befores: Map<String, String?>,
    ): String {
        val problems = staged.mapNotNull { (p, before, after) ->
            after?.let { CodeValidator.validate(p, before, it)?.let { err -> "$p: $err" } }
        }
        if (problems.isNotEmpty()) {
            throw ToolException("Toplu işlem yerel kontrolden geçemedi, hiçbir şey commit edilmedi:\n" + problems.joinToString("\n"))
        }
        commitNotes.clear()
        assertSignatures(staged)
        assertSecurity(staged)
        assertVpsDiagnostics(repo, branch, staged)
        preCommit?.invoke(repo, branch, staged)
        beforeWrite?.invoke(repo, branch)
        val changes = staged.map { (p, _, after) -> GitHub.FileChange(p, after, after == null) }
        val withNotes = attachNotes?.invoke(repo, branch, changes) ?: changes
        return github.commitFiles(repo, branch, message, withNotes, base).also { r ->
            changes.forEach { readGate.markRead(it.path) }
            afterCommit?.invoke(repo, r, changes.map { it.path }, changes.count { befores[it.path] == null })
            onCommittedDiffs?.invoke(repo, branch, staged)
        }
    }

    /**
     * Merge öncesi karşıt eleştirmen. Önce $0 gizli anahtar taraması, sonra (bağlıysa) farklı model
     * ailesinden ikinci görüş. Kritik bulgu merge'i durdurur; otomatik gönderim kapalı olsa da geçerlidir.
     */
    private suspend fun runAdversarialCritic(repo: String, number: Int) {
        val diff = runCatching { github.pullRequestPatch(repo, number) }.getOrDefault("")
        if (diff.isBlank()) return
        var verdict = com.suarez.coder.qa.AdversarialCritic.heuristic(diff)
        if (verdict.status == com.suarez.coder.qa.AdversarialCritic.APPROVE) {
            val judge = criticJudge
            if (judge != null) {
                val raw = runCatching { judge("PR #$number ($repo)", diff) }.getOrNull()
                if (!raw.isNullOrBlank()) verdict = com.suarez.coder.qa.AdversarialCritic.parse(raw)
            }
        }
        shipGuard.critic = verdict
        if (com.suarez.coder.qa.AdversarialCritic.blocksMerge(verdict) && !shipGuard.userApproved) {
            shipGuard.criticRounds += 1
            val sites = verdict.findings.joinToString("\n") { "- ${it.site} ${it.category}: ${it.detail}" }
            throw ToolException(
                "Karşıt eleştirmen merge'i durdurdu (BLOCK_CRITICAL). Bulguları düzelt ve tekrar dene; " +
                    "ya da Ayarlar'dan Karşıt eleştirmeni kapat.\n$sites",
            )
        }
    }

    private suspend fun runVpsVisualQa(repo: String, branch: String, testFilter: String): String {
        if (!vpsSelected()) throw ToolException("VPS görsel QA için Sıcak VPS Sandbox etkin olmalıdır.")
        val qa = hotBackend().runVisualQa(repo, branch, testFilter)
            ?: throw ToolException("VPS görsel QA servisine (/v1/qa/visual) ulaşılamadı.")
        val header = "[VPS Visual QA · ${qa.elapsedMs}ms · ${qa.screenshots.size} görüntü]"
        val multimodal = com.suarez.coder.memory.MemoryRuntime.multimodal()
        val regressionMemory = com.suarez.coder.memory.MemoryRuntime.visualRegressionMemory()
        // Gerçek PNG baytları indirilir. Eskiden artefakt YOLUNUN metni karşılaştırılıyordu; bu
        // her zaman "geçti" sonucunu veriyordu. Bayt alınamazsa regresyon kapısı doğrulanmadı sayılır.
        val probes = qa.screenshots.take(MAX_VISUAL_PROBES).mapNotNull { shot ->
            hotBackend().fetchArtifactBytes(shot.artifact)?.let { com.suarez.coder.qa.VisualQaGate.Probe(shot.name, it) }
        }
        val gateOutcomes = probes.mapNotNull { probe ->
            runCatching {
                com.suarez.coder.qa.VisualQaGate.evaluateWithRegressionMemory(
                    regressionMemory = regressionMemory,
                    repoKey = repo,
                    probe = probe,
                )
            }.getOrNull()
        }
        val verified = probes.isNotEmpty() && gateOutcomes.size == probes.size
        val gateFailed = gateOutcomes.any { !it.result.passed }
        val qaResult = if (qa.ok && !gateFailed) {
            com.suarez.coder.qa.VisualQaGate.Result(com.suarez.coder.qa.VisualQaGate.PASS, emptyList())
        } else {
            val gateIssues = gateOutcomes.flatMap { it.result.issues }
            com.suarez.coder.qa.VisualQaGate.Result(
                com.suarez.coder.qa.VisualQaGate.VISUAL_DEFECT,
                (gateIssues + listOfNotNull(qa.log.lineSequence().firstOrNull { it.isNotBlank() }?.take(180))).distinct()
                    .ifEmpty { listOf("VPS görsel QA başarısız") },
            )
        }
        if (verified || !qa.ok) {
            shipGuard.visual = qaResult
            if (!qaResult.passed) shipGuard.visualRounds += 1
        }
        if (probes.isNotEmpty()) {
            runCatching {
                com.suarez.coder.qa.VisualQaGate.recordVisualMemory(
                    memory = multimodal,
                    repoKey = repo,
                    probes = probes,
                    result = qaResult,
                    regressionMemory = regressionMemory,
                )
            }
        }
        if (!qa.ok) {
            throw ToolException("$header testler başarısız:\n${qa.log.take(2_500)}")
        }
        val list = qa.screenshots.joinToString("\n") { "- ${it.name} (${it.bytes} B): ${it.artifact}" }
        val note = when {
            qa.screenshots.isEmpty() -> "Görsel regresyon: ekran görüntüsü üretilmedi, karşılaştırma yapılmadı."
            gateFailed -> "Görsel regresyon: SAPMA bulundu, kontrol et:\n" + qaResult.issues.joinToString("\n") { "- $it" }
            !verified -> "Görsel regresyon: DOĞRULANMADI (artefakt baytları indirilemedi)."
            else -> "Görsel regresyon: ${probes.size} görüntü önceki kabul edilmiş sürümle karşılaştırıldı, sorun yok."
        }
        return "$header\n$list\n$note"
    }

    private fun parseSubagentTasks(args: JSONObject): List<SubagentTask> {
        val arr = args.optJSONArray("tasks") ?: throw ToolException("Eksik parametre: tasks")
        val parsed = (0 until arr.length()).mapNotNull { idx ->
            val o = arr.optJSONObject(idx) ?: return@mapNotNull null
            val goal = o.optString("goal").trim()
            if (goal.isBlank()) return@mapNotNull null
            val role = o.optString("role", "Araştırmacı-${idx + 1}").trim()
            val pathsArr = o.optJSONArray("paths")
            val paths = if (pathsArr != null) (0 until pathsArr.length()).mapNotNull { pathsArr.optString(it).takeIf { p -> p.isNotBlank() } } else emptyList()
            SubagentTask(role, goal, paths)
        }
        if (parsed.isEmpty()) throw ToolException("En az 1 geçerli alt-ajan görevi belirtilmeli.")
        return parsed
    }

    private suspend fun runFetchMd(url: String): String {
        val vpsMd = if (vpsSelected()) runCatching { hotBackend().fetchMarkdown(url) }.getOrNull() else null
        val content = if (vpsMd != null && vpsMd.ok) {
            "[VPS fetch_md · ${vpsMd.elapsedMs ?: 0}ms]\n${vpsMd.output}"
        } else {
            "[Yerel fallback] " + web.fetch(url, start = 0)
        }
        return com.suarez.coder.security.UntrustedDataBoundary.wrap("fetch_md:$url", content)
    }

    internal suspend fun auditStoreCompliance(repo: String, ref: String?): com.suarez.coder.qa.StoreComplianceAuditor.AuditReport {
        val tree = runCatching { filteredTree(repo, ref).map { it.path } }.getOrDefault(emptyList())
        val targets = tree.filter { p ->
            p.endsWith("AndroidManifest.xml", true) ||
                p.endsWith("build.gradle.kts", true) ||
                p.endsWith("build.gradle", true) ||
                p.endsWith("network_security_config.xml", true) ||
                p.endsWith("Info.plist", true) ||
                p.contains("/ui/", true)
        }.take(16)
        val loaded = LinkedHashMap<String, String>()
        if (vpsSelected() && targets.isNotEmpty()) {
            runCatching { hotBackend().readRepoFiles(repo, ref ?: "", targets) }.getOrNull()?.let { loaded.putAll(it) }
        }
        for (p in targets) {
            if (!loaded.containsKey(p)) {
                runCatching { github.readFileRaw(repo, p, ref) }.getOrNull()?.let { loaded[p] = it }
            }
        }
        return com.suarez.coder.qa.StoreComplianceAuditor.audit(loaded)
    }

    private suspend fun runParallelSubagents(args: JSONObject): String {
        val runner = subagentRunner ?: throw ToolException("Paralel alt-ajan çalıştırıcısı bu oturumda etkin değil.")
        return runner(parseSubagentTasks(args))
    }

    private suspend fun runParallelSwarm(repo: String, branch: String, base: String?, message: String, args: JSONObject): String {
        val runner = swarmRunner ?: throw ToolException("Paralel yazıcı swarm bu oturumda etkin değil.")
        return runner(repo, branch, base, message, parseSubagentTasks(args)) + notes()
    }

    private suspend fun runCloud(repo: String, tool: String, script: String, outputDir: String?, branch: String?, blender: String?, extra: Map<String, String>): String {
        val sandboxNote = sandboxPrefix(tool, script, outputDir ?: "coder-out")
        if (sandboxNote != null && !sandboxNote.startsWith(com.suarez.coder.execution.HotSandboxBackend.FAILOVER)) return sandboxNote
        val runner = cloud ?: throw ToolException((sandboxNote?.let { it + "\n" } ?: "") + "Bulut araçları bu oturumda kullanılamıyor.")
        ciListener?.started(repo, "Bulut aracı: $tool")
        var ok = false
        try {
            val t0 = System.currentTimeMillis()
            val ghOut = runner.run(repo, tool, script, outputDir, branch, blender, extra)
            return ((sandboxNote?.let { it + "\n" } ?: "") + ghElapsed(System.currentTimeMillis() - t0) + "\n" + ghOut).also { ok = !it.contains("BAŞARISIZ") }
        } finally {
            ciListener?.finished(repo, ok, if (ok) "Bulut aracı bitti" else "Bulut aracı başarısız", null)
        }
    }

    /** Null when the sandbox is not selected. A failover line is prefixed onto the GitHub Actions run. */
    private suspend fun sandboxPrefix(tool: String, script: String, outputDir: String): String? {
        if (settings.executionBackend != "sandbox" || settings.sandboxUrl.isBlank()) return null
        val hot = com.suarez.coder.execution.HotSandboxBackend(
            settings.sandboxUrl, settings.sandboxToken,
            sandboxHttpFactory?.invoke() ?: com.suarez.coder.execution.defaultSandboxHttp(),
            com.suarez.coder.execution.GitHubActionsBackend(),
            wakeUrl = settings.sandboxWakeUrl,
            onUrlUpdated = { settings.sandboxUrl = it },
        )
        onVpsPhase?.invoke("Sıcak VPS üzerinde çalıştırılıyor...")
        ciListener?.started(tool, "VPS · $tool")
        val t0 = System.currentTimeMillis()
        var ok = false
        try {
            val res = hot.runCloudTool(tool, script, outputDir)
            ok = res.backendId == "sandbox" && res.notice == null
            return if (ok) "[VPS · " + String.format(java.util.Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0) + "s]\n" + res.output else res.notice
        } finally {
            ciListener?.finished(tool, ok, if (ok) "VPS aracı bitti" else "VPS aracı başarısız", null)
        }
    }

    /** "[GH · 3m 18s]" / "[GH · 12.4s]" biçiminde kaynak+süre etiketi. */
    private fun ghElapsed(ms: Long): String {
        val s = ms / 1000.0
        return if (s >= 60) "[GH · ${(s / 60).toInt()}m ${(s % 60).toInt()}s]"
        else "[GH · " + String.format(java.util.Locale.US, "%.1f", s) + "s]"
    }

    /** Reads a file from the branch, falling back to the base branch and the default branch. */
    suspend fun readForEdit(repo: String, branch: String, base: String?, path: String): String? =
        vpsReadSingle(repo, path, branch)
            ?: github.readFileRaw(repo, path, branch)
            ?: base?.let { github.readFileRaw(repo, path, it) }
            ?: github.readFileRaw(repo, path, null)

    private suspend fun vpsReadSingle(repo: String, path: String, ref: String?): String? {
        if (!vpsSelected()) return null
        val clean = path.trimStart('/')
        return runCatching { hotBackend().readRepoFiles(repo, ref ?: "", listOf(clean))?.get(clean) }.getOrNull()
    }

    private fun formatFileRead(path: String, text: String, start: Int?, end: Int?): String {
        val normalized = text.replace("\r\n", "\n")
        val lines = normalized.split("\n")
        if (start == null && end == null) {
            // Pencereli okuma (VPS paritesi): uzun dosyada ilk 250 satır + net devam alt bilgisi.
            if (lines.size > GitHub.READ_DEFAULT_WINDOW_LINES) {
                return "### $path (${lines.size} satır · VPS SSD)\n" +
                    lines.take(GitHub.READ_DEFAULT_WINDOW_LINES).joinToString("\n") +
                    "\n" + GitHub.readWindowFooter(lines.size)
            }
            return "### $path (${lines.size} satır · VPS SSD)\n$normalized"
        }
        val from = (start ?: 1).coerceIn(1, lines.size.coerceAtLeast(1))
        val requestedTo = (end ?: lines.size).coerceIn(from, lines.size.coerceAtLeast(1))
        val to = minOf(requestedTo, from + GitHub.READ_MAX_WINDOW_LINES - 1)
        val slice = (from..to).joinToString("\n") { n -> "$n: ${lines[n - 1]}" }
        val footer = if (to < requestedTo) "\n" + GitHub.readWindowFooter(lines.size) else ""
        return "### $path:$from-$to (${lines.size} satır · VPS SSD)\n$slice$footer"
    }

    private fun readGateDiffEnabled(): Boolean {
        if (settings.freeOnlyMode) return true
        val model = (if (settings.architectMode) settings.editorModel else settings.modelFor(settings.provider)).lowercase()
        return model.contains(":free") || model.contains("flash-lite") || model.contains("mini") || model.contains("nano") || model.contains("haiku")
    }

    private suspend fun applyDiff(repo: String, branch: String, message: String, diff: String, base: String?): String {
        val parsed = SearchReplace.parse(diff)
        if (parsed.blocks.isEmpty()) {
            throw ToolException("Diff içinde geçerli SEARCH/REPLACE bloğu yok. " + parsed.errors.joinToString(" "))
        }
        val changes = ArrayList<GitHub.FileChange>()
        val originals = HashMap<String, String?>()
        val failures = ArrayList<SearchReplace.Failure>()
        val summary = StringBuilder()
        for ((path, blocks) in parsed.blocks.groupBy { it.path }) {
            val original = readForEdit(repo, branch, base, path)
            readGate.block(path, exists = original != null, enabled = readGateDiffEnabled())?.let { throw ToolException(it) }
            originals[path] = original
            var res = SearchReplace.applyToFile(original, blocks)
            if (res.failures.size == 1 && original != null) {
                // Kademe 4: deterministik fuzzy onarım; yalnızca tek blok başarısızsa anlamlı. It works on the text
                // WITH the other blocks already applied (it used to start from the original and silently drop them
                // while reporting them as applied).
                val bad = res.failures.first().block
                val partial = res.content
                val fixed = com.suarez.coder.diff.FuzzyPatchRepairEngine.repairAndApply(partial, bad.search, bad.replace)
                if (fixed is SearchReplace.Match.Ok) {
                    res = res.copy(content = fixed.text, failures = res.failures.drop(1))
                    summary.append("$path fuzzy onarım uygulandı (kademe 4)\n")
                }
            }
            failures += res.failures
            if (res.failures.isEmpty()) {
                changes += GitHub.FileChange(path, res.content, false)
                val (add, rem) = SearchReplace.lineDelta(original, res.content)
                summary.append("$path +$add −$rem\n")
            }
        }
        if (failures.isNotEmpty() || parsed.errors.isNotEmpty()) {
            throw ToolException(
                "Diff uygulanmadı, hiçbir dosya değiştirilmedi.\n" +
                    (if (parsed.errors.isNotEmpty()) "Biçim hataları: " + parsed.errors.joinToString(" ") + "\n" else "") +
                    SearchReplace.describeFailures(failures) +
                    "\nDosyayı yeniden okuyup yalnızca hatalı blokları düzeltilmiş olarak tekrar gönder."
            )
        }
        val problems = changes.mapNotNull { c -> CodeValidator.validate(c.path, originals[c.path], c.content ?: return@mapNotNull null)?.let { "${c.path}: $it" } }
        if (problems.isNotEmpty()) {
            throw ToolException("Diff uygulandı ama yerel kontrol başarısız, hiçbir şey yazılmadı:\n" + problems.joinToString("\n") +
                "\nDüzeltilmiş blokları tekrar gönder.")
        }
        changes.forEach { c ->
            if (!c.delete && c.content != null) {
                val d = oscillation.observe(c.path, c.content)
                if (d.escalate) throw ToolException("Salınım eşiği aşıldı (${c.path}: aynı bölge A-B-A). Diff uygulanmadı; farklı bir yama kullan.")
            }
        }
        commitNotes.clear()
        val staged = changes.map { Triple(it.path, originals[it.path], it.content) }
        assertSignatures(staged)
        assertSecurity(staged)
        assertVpsDiagnostics(repo, branch, staged)
        preCommit?.invoke(repo, branch, staged)
        beforeWrite?.invoke(repo, branch)
        val withNotes = attachNotes?.invoke(repo, branch, changes) ?: changes
        return github.commitFiles(repo, branch, message, withNotes, base).also { r ->
            changes.forEach { readGate.markRead(it.path) }
            afterCommit?.invoke(repo, r, changes.map { it.path }, changes.count { originals[it.path] == null })
            onCommittedDiffs?.invoke(repo, branch, staged)
        } + "\n" + summary + staleNote(changes.map { it.path }) + notes()
    }

    private fun staleNote(paths: List<String>): String {
        val stale = paths.filter { isInSnapshot(it) }
        return if (stale.isEmpty()) "" else "\nNot: proje bağlamındaki ${stale.joinToString()} kopyası artık eski; güncel hali bu değişiklikle oluştu."
    }

    suspend fun readFilesText(repo: String, paths: List<String>, ref: String?): String = readMany(repo, paths, ref)

    suspend fun fetchUrl(url: String): String = web.fetch(url, 0, 12_000)

    /** Set by the Agent: cloud-backed code tools (index, codemod, mutation). */
    var cloudOps: CloudOps? = null

    /** Files to look in for [name] from the code index, plus files changed since it was built; null without an index. */
    private suspend fun indexCandidates(repo: String, ref: String?, name: String): List<String>? {
        val idx = runCatching { cloudOps?.codeIndex(repo, false) }.getOrNull() ?: return null
        val changed = if (idx.sha.isBlank()) emptyList() else runCatching {
            github.changedSince(repo, idx.sha, ref ?: github.defaultBranch(repo))
        }.getOrDefault(emptyList())
        return (idx.filesFor(name) + changed).toList()
    }

    /** One symbol's code: from the index's definition (or [path]), cut with brace/indent matching. */
    private suspend fun readSymbol(repo: String, ref: String?, symbol: String, path: String?): String {
        val name = symbol.substringAfterLast('.')
        val idx = runCatching { cloudOps?.codeIndex(repo, false) }.getOrNull()
        val defs = idx?.defs?.get(name).orEmpty().filter { path == null || it.path == path.trimStart('/') }
        val cands: List<Pair<String, Int?>> = when {
            defs.isNotEmpty() -> defs.map { it.path to it.line }
            path != null -> listOf(path.trimStart('/') to null)
            else -> (indexCandidates(repo, ref, name) ?: filteredTree(repo, ref).map { it.path }.filter { com.suarez.coder.context.SemanticIndex.indexable(GitHub.TreeEntry(it, 1)) }.take(REF_SCAN_FILES))
                .map { it to null }
        }
        runCatching { github.readFilesBatch(repo, ref, cands.map { it.first }.distinct().take(GitHub.GRAPHQL_BATCH)) }
        val out = StringBuilder()
        var found = 0
        for ((p, hint) in cands.distinctBy { it.first }) {
            val text = github.readFileRaw(repo, p, ref) ?: continue
            val r = com.suarez.coder.agent.SymbolExtractor.find(text, name, hint) ?: continue
            val lines = text.lines()
            out.append("### $p:${r.start}-${r.end} (dosya ${lines.size} satır)\n")
            for (n in r.start..r.end) out.append(n).append(": ").append(lines[n - 1]).append('\n')
            out.append('\n')
            if (++found >= 3) break
        }
        return if (found == 0) "'$name' tanımı bulunamadı" + (if (idx == null) " (kod dizini henüz yok)" else "") + "; github_read_file ile dosyayı oku." else out.toString()
    }

    /** Definition and uses of a symbol: VPS local SSD ripgrep when selected, else code index / GitHub code search / bounded scan. */
    private suspend fun findReferences(repo: String, ref: String?, symbol: String): String {
        if (!Regex("[\\w$.]{2,80}").matches(symbol)) throw ToolException("Geçersiz sembol: $symbol")
        if (vpsSelected()) {
            val fast = runCatching { hotBackend().findRefsFast(repo, ref ?: "", symbol) }.getOrNull()
            if (fast != null && fast.ok) {
                val out = fast.output.ifBlank { "'$symbol' bulunamadı (VPS SSD)." }
                return "[VPS SSD · ${fast.elapsedMs ?: 0}ms]\n$out"
            }
        }
        if (!Regex("[\\w$.]{2,80}").matches(symbol)) throw ToolException("Geçersiz sembol: $symbol")
        val code = Regex("\\.(kt|kts|java|py|js|jsx|ts|tsx|mjs|go|rs|swift|dart|gd|cs|c|cc|cpp|h|hpp|rb|php|lua|vue|svelte|xml)$", RegexOption.IGNORE_CASE)
        val tree = filteredTree(repo, ref).filter { code.containsMatchIn(it.path) && it.size < 200_000 }
        val name = symbol.substringAfterLast('.')
        var source = "kod araması"
        val fromIndex = indexCandidates(repo, ref, name)?.filter { p -> tree.any { it.path == p } }
        var paths: List<String> = if (fromIndex != null) { source = "kod dizini"; fromIndex } else runCatching {
            val body = github.raw("GET", "/search/code?q=${java.net.URLEncoder.encode("$name repo:$repo", "UTF-8")}&per_page=30", null)
            if (!body.startsWith("HTTP 200")) emptyList() else {
                val items = JSONObject(body.substringAfter('\n')).optJSONArray("items") ?: JSONArray()
                (0 until items.length()).map { items.getJSONObject(it).optString("path") }
            }
        }.getOrDefault(emptyList()).filter { p -> tree.any { it.path == p } }
        if (fromIndex == null && (paths.isEmpty() || ref != null)) {
            // The search index only covers the default branch: scan the tree (bounded).
            source = "dal taraması"
            paths = tree.sortedBy { it.size }.take(REF_SCAN_FILES).map { it.path }
        }
        val defs = ArrayList<String>(); val uses = ArrayList<String>()
        runCatching { github.readFilesBatch(repo, ref, paths.take(GitHub.GRAPHQL_BATCH * 3)) }
        for (p in paths) {
            val text = github.readFileRaw(repo, p, ref) ?: continue
            for ((n, line) in com.suarez.coder.agent.References.lines(text, name)) {
                val row = "$p:$n  $line"
                if (com.suarez.coder.agent.References.isDefinition(line, name)) defs += row else uses += row
            }
            if (defs.size + uses.size > 120) break
        }
        if (defs.isEmpty() && uses.isEmpty()) return "'$name' bulunamadı ($source, ${paths.size} dosya)."
        val files = (defs + uses).map { it.substringBefore(':') }.distinct().size
        return "'$name': ${defs.size} tanım, ${uses.size} kullanım, $files dosya ($source)\n" +
            (if (defs.isNotEmpty()) "TANIM:\n" + defs.joinToString("\n") + "\n" else "") +
            (if (uses.isNotEmpty()) "KULLANIM:\n" + uses.take(100).joinToString("\n") else "") +
            (if (paths.size >= REF_SCAN_FILES && source == "dal taraması") "\n(İlk $REF_SCAN_FILES dosya tarandı.)" else "")
    }

    private suspend fun readMany(repo: String, paths: List<String>, ref: String?): String {
        val allowed = paths.filter { !FileFilter.isBinaryOrLock(it) }
        val vpsMap = if (vpsSelected() && allowed.isNotEmpty()) {
            runCatching { hotBackend().readRepoFiles(repo, ref ?: "", allowed.map { it.trimStart('/') }) }.getOrNull().orEmpty()
        } else emptyMap()
        val remaining = allowed.filter { it.trimStart('/') !in vpsMap }
        if (remaining.isNotEmpty()) runCatching { github.readFilesBatch(repo, ref, remaining) }
        val sb = StringBuilder()
        val limit = 120_000
        for (p in paths) {
            if (FileFilter.isBinaryOrLock(p)) { sb.append("### $p\n(binary/lock dosyası, atlandı)\n\n"); continue }
            val text = vpsMap[p.trimStart('/')] ?: github.readFileRaw(repo, p, ref)
            if (text == null) { sb.append("### $p\n(bulunamadı)\n\n"); continue }
            if (sb.length + text.length > limit) { sb.append("### $p\n(toplam sınır aşıldı; ayrıca oku)\n\n"); continue }
            sb.append("### $p (${text.count { it == '\n' } + 1} satır)\n").append(text).append("\n\n")
        }
        return sb.toString()
    }

    internal suspend fun ciErrors(repo: String, runId: Long): String {
        val failed = github.jobs(repo, runId).filter { it.conclusion != null && it.conclusion != "success" && it.conclusion != "skipped" }
        if (failed.isEmpty()) return "Bu çalıştırmada başarısız iş yok."
        val sb = StringBuilder()
        for (j in failed) {
            val log = try { LogFilter.extract(github.jobLog(repo, j.id)) } catch (e: Exception) { "(log alınamadı: ${e.message})" }
            sb.append("## ${j.name} (${j.conclusion})\n").append(log).append("\n\n")
        }
        return sb.toString()
    }

    /** Waits inside the app (no model steps) until every workflow run for the commit has finished. */
    /** Set by the Agent: tests that flipped before (per repo). */
    var flaky: com.suarez.coder.ci.Flaky.Store? = null

    /** Tek yürütme dikişi (VPS-First → GitHub Actions): tüm çalıştırma yolları buradan geçer. */
    fun executionSeam(
        ghHandler: (suspend (operation: String, req: com.suarez.coder.execution.WorkspaceExecutionSeam.ExecRequest) -> com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult)? = null,
    ): com.suarez.coder.execution.WorkspaceExecutionSeam {
        val vpsEnabled = com.suarez.coder.execution.VpsFirstExecutionSeam.shouldUseVps(settings.executionBackend, settings.sandboxUrl)
        val hot = com.suarez.coder.execution.VpsHotExecutor { op, req ->
            when (op) {
                "runBuildAndTest" -> {
                    val out = vpsFirstCiWaitOrUnreachable(req.repo, req.branch.ifBlank { null })
                    if (out == null) com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(false, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS, "vps unreachable")
                    else com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(true, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS, out)
                }
                "runQuickCheck" -> {
                    val res = hotBackend().runJob("lint", req.command.ifBlank { "{}" })
                    if (res == null) com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(false, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS, "vps unreachable")
                    else com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(true, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS, "[VPS Sandbox · ${(res.elapsedMs ?: 0)}ms]\n${res.output}")
                }
                "searchCode" -> {
                    val q = req.command.removePrefix("search:")
                    val out = vpsFirstSearchCode(req.repo, q)
                    if (out == null) com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(false, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS, "vps unreachable")
                    else com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(true, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS, out)
                }
                "querySymbols" -> {
                    val sym = req.command.removePrefix("symbols:")
                    val out = vpsFirstSymbols(req.repo, sym)
                    if (out == null) com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(false, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS, "vps unreachable")
                    else com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(true, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS, out)
                }
                "buildApk" -> {
                    val out = vpsFirstApk(req.repo, req.branch)
                    if (out == null) com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(false, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS, "vps unreachable")
                    else com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(true, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS, out)
                }
                else -> com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(false, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS, "unsupported op: $op")
            }
        }
        val ghSeam = com.suarez.coder.execution.GitHubActionsSeam(
            ghHandler ?: { op, req ->
                when (op) {
                    "searchCode" -> com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(
                        true,
                        com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_GITHUB,
                        github.searchCode(req.command.removePrefix("search:")),
                    )
                    else -> com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(
                        false,
                        com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_GITHUB,
                        "no default handler for $op",
                    )
                }
            },
        )
        return com.suarez.coder.execution.VpsFirstExecutionSeam(vpsEnabled, hot, ghSeam)
    }

    /** VPS-First yönlendirme: WorkspaceExecutionSeam üzerinden önce sıcak VPS denenir; erişilemezse GitHub Actions'a düşülür. */
    internal suspend fun ciWait(repo: String, ref: String?, timeoutMinutes: Int): String {
        val gh: suspend (String, String?, Int) -> String =
            ciWaitGithubRunner ?: { r, f, m -> ciWaitGitHub(r, f, m) }
        val seam = executionSeam { op, req ->
            if (op != "runBuildAndTest") {
                com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(false, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_GITHUB, "")
            } else {
                val t0 = System.currentTimeMillis()
                val out = gh(req.repo, req.branch.ifBlank { null }, timeoutMinutes)
                com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(
                    true,
                    com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_GITHUB,
                    (if (vpsSelected()) CI_WAIT_GH_FAILOVER_NOTE + " · " else "") + ghElapsed(System.currentTimeMillis() - t0) + "\n" + out,
                )
            }
        }
        val res = seam.runBuildAndTest(com.suarez.coder.execution.WorkspaceExecutionSeam.ExecRequest(repo = repo, branch = ref ?: ""))
        if (res.backend == com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_VPS && res.report.startsWith("VPS_FAIL::")) {
            throw ToolException(res.report.removePrefix("VPS_FAIL::"))
        }
        return res.report
    }

    private suspend fun vpsFirstCiWaitOrUnreachable(repo: String, ref: String?): String? =
        try {
            vpsFirstCiWait(repo, ref)
        } catch (e: ToolException) {
            "VPS_FAIL::" + (e.message ?: "VPS derlemesi başarısız")
        }

    /**
     * ci_wait'in VPS ayağı: sıcak VPS'te `./gradlew testDebugUnitTest --daemon` çalıştırır.
     * Sağlıklıysa sonucu "[VPS Sandbox · Xs]" başlığıyla döndürür; derleme/test hatasında [ToolException] fırlatır
     * ki model hatayı görüp hızla düzeltsin. VPS uyandırılamazsa/erişilemezse null döner (GitHub Actions fallback).
     */
    internal suspend fun vpsFirstCiWait(repo: String, ref: String?): String? {
        val baseHttp = sandboxHttpFactory?.invoke() ?: com.suarez.coder.execution.defaultSandboxHttp()
        val phaseHttp = com.suarez.coder.execution.SandboxHttp { m, u, t, b, tm ->
            onToolHeartbeat?.invoke()
            if (u.contains("/v1/jobs")) onVpsPhase?.invoke("Sıcak VPS üzerinde derleniyor...")
            baseHttp.request(m, u, t, b, tm)
        }
        onVpsPhase?.invoke("Sıcak VPS uyandırılıyor...")
        ciListener?.started(repo, "VPS · ${ref ?: "varsayılan dal"}")
        var ok = false
        var failingOver = false
        try {
            val hot = com.suarez.coder.execution.HotSandboxBackend(
                settings.sandboxUrl, settings.sandboxToken, phaseHttp,
                com.suarez.coder.execution.GitHubActionsBackend(),
                wakeUrl = settings.sandboxWakeUrl,
                onUrlUpdated = { settings.sandboxUrl = it },
            )
            val t0 = System.currentTimeMillis()
            val treePaths = runCatching { filteredTree(repo, ref).map { it.path } }.getOrDefault(emptyList())
            val command = detectProjectVerifyCommand(treePaths, dependencyGraph.sources().keys)
            val res = hot.runBuildAndTest(repo, ref ?: "", command)
            if (res.backendId != "sandbox" || res.notice != null ||
                res.output.contains("\"status\":\"queued\"") || res.output.contains("\"status\":\"running\"")
            ) {
                failingOver = true
                return null // FAILOVER: GitHub Actions'a düş
            }
            val header = "[VPS Sandbox · " + String.format(java.util.Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0) + "s]"
            val errorMarkers = listOf("e: file:", "error:", "FAILURE:", "BUILD FAILED", "Unresolved reference", "Compilation error")
            ok = res.ok && !errorMarkers.any { res.output.contains(it) }
            return if (ok) header + "\n" + res.output
            else throw ToolException(header + "\n" + res.output + "\nVPS'te derleme/test başarısız; hatayı düzeltip tekrar dene.")
        } finally {
            ciListener?.finished(repo, ok, if (ok) "VPS derlemesi geçti" else "VPS derlemesi başarısız", null)
            if (failingOver) onVpsPhase?.invoke("GitHub Actions derlemesi bekleniyor")
        }
    }

    /** Depo dosya ağacına göre uygun doğrulama/test komutunu deterministik seçer. */
    internal fun detectProjectVerifyCommand(treePaths: List<String>, cachedPaths: Collection<String> = emptyList()): String {
        val all = (treePaths + cachedPaths).map { it.lowercase() }
        return when {
            all.any { it.endsWith("gradlew") || it.endsWith("build.gradle.kts") || it.endsWith("build.gradle") } ->
                "./gradlew testDebugUnitTest --daemon"
            all.any { it.endsWith("pyproject.toml") || it.endsWith("pytest.ini") || it.endsWith("requirements.txt") || it.endsWith(".py") } ->
                "pytest -q || python3 -m unittest"
            all.any { it.endsWith("package.json") } ->
                "npm test --silent"
            all.any { it.endsWith("cargo.toml") } ->
                "cargo test --quiet"
            all.any { it.endsWith("project.godot") } ->
                "godot --headless --quit"
            else -> "./gradlew testDebugUnitTest --daemon"
        }
    }

    /** VPS seçili mi ve adresi dolu mu? */
    internal fun vpsSelected(): Boolean =
        settings.executionMode != com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS &&
            settings.executionBackend == "sandbox" &&
            settings.sandboxUrl.isNotBlank()

    private suspend fun runHybridVpsTool(endpoint: String, payload: JSONObject): String {
        if (!hybridVpsBridgeEnabled()) {
            throw ToolException("VPS bridge araçları yalnızca yapılandırılmış HYBRID_PHONE_VPS oturumunda kullanılabilir.")
        }
        return try {
            val result = com.suarez.coder.execution.PersistentVpsRunnerClient(
                settings.sandboxUrl,
                settings.sandboxToken,
            ).callTool(endpoint, payload)
            val body = result.body
            val json = runCatching { JSONObject(body) }.getOrNull()
            if (endpoint == "security_gate" && json?.has("findings") == true) return body.take(8_000)
            if (json != null && json.has("ok") && !json.optBoolean("ok", true)) {
                val error = listOf("error", "message", "output", "report", "feedback", "checklist")
                    .firstNotNullOfOrNull { key -> json.optString(key).takeIf { it.isNotBlank() } }
                    ?: body
                "VPS tool $endpoint failed: ${error.take(700)}"
            } else {
                listOf("output", "result", "message", "summary", "report", "feedback", "checklist")
                    .firstNotNullOfOrNull { key -> json?.optString(key)?.takeIf { it.isNotBlank() } }
                    ?: body.takeIf { it.isNotBlank() }
                    ?: "VPS tool $endpoint completed without output."
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            "VPS tool $endpoint unavailable (${e.message.orEmpty().take(220)}); no local shell or fallback was attempted."
        }
    }

    /** Yeni HotSandboxBackend; testlerde sandboxHttpFactory kullanılır. */
    internal fun hotBackend(): com.suarez.coder.execution.HotSandboxBackend =
        com.suarez.coder.execution.HotSandboxBackend(
            settings.sandboxUrl, settings.sandboxToken,
            sandboxHttpFactory?.invoke() ?: com.suarez.coder.execution.defaultSandboxHttp(),
            com.suarez.coder.execution.GitHubActionsBackend(),
            wakeUrl = settings.sandboxWakeUrl,
            onUrlUpdated = { settings.sandboxUrl = it },
            onProgress = { line -> onVpsPhase?.invoke(line) },
        )

    /** Kısa VPS araması; VPS yoksa/erişilemezse null (GitHub fallback). */
    internal suspend fun vpsFirstSearchCode(repo: String, query: String): String? {
        if (!vpsSelected()) return null
        val res = runCatching { hotBackend().searchCode(repo, query) }.getOrNull() ?: return null
        return "[VPS Sandbox · " + (res.elapsedMs ?: 0) + "ms]\n" + res.output
    }

    /** Kısa VPS sembol sorgusu; erişilemezse null. */
    internal suspend fun vpsFirstSymbols(repo: String, symbol: String, path: String? = null): String? {
        if (!vpsSelected()) return null
        val res = runCatching { hotBackend().querySymbols(repo, symbol, path) }.getOrNull() ?: return null
        return "[VPS Sandbox · " + (res.elapsedMs ?: 0) + "ms]\n" + res.output
    }

    /** Uzun VPS işi (lint/codemod/mutation); erişilemezse null. */
    internal suspend fun vpsFirstJob(kind: String, args: String): String? {
        if (!vpsSelected()) return null
        val res = runCatching { hotBackend().runJob(kind, args) }.getOrNull() ?: return null
        return "[VPS Sandbox · " + (res.elapsedMs ?: 0) + "ms]\n" + res.output
    }

    /** Release APK derlemesi; erişilemezse null. */
    internal suspend fun vpsFirstApk(repo: String, branch: String): String? {
        if (!vpsSelected()) return null
        val res = runCatching { hotBackend().buildApk(repo, branch) }.getOrNull() ?: return null
        return "[VPS Sandbox · " + (res.elapsedMs ?: 0) + "ms]\n" + res.output
    }

    /** VPS öncelikli statik denetim; WorkspaceExecutionSeam üzerinden VPS → GitHub Actions'a düşer. */
    internal suspend fun lint(repo: String, ref: String?, command: String?, timeoutMinutes: Int): String {
        val args = JSONObject().put("command", command ?: "").put("repo", repo).put("ref", ref ?: "").toString()
        var dispatchError: Throwable? = null
        val seam = executionSeam { _, req ->
            val dispatched = runCatching { github.dispatchWorkflow(req.repo, "coder-quick.yml", req.branch.ifBlank { null }, null) }
                .getOrElse { e -> dispatchError = e; return@executionSeam com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(false, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_GITHUB, "") }
            com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(
                true,
                com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_GITHUB,
                "[GitHub Actions · VPS erişilemedi]\n" + dispatched + "\n" + ciWaitGitHub(req.repo, req.branch.ifBlank { null }, timeoutMinutes),
            )
        }
        val res = seam.runQuickCheck(com.suarez.coder.execution.WorkspaceExecutionSeam.ExecRequest(repo = repo, branch = ref ?: "", command = args))
        if (!res.ok) {
            throw ToolException("VPS erişilemedi ve GitHub Actions lint iş akışı başlatılamadı: ${dispatchError?.message ?: res.report}")
        }
        return res.report
    }

    /** Release APK: WorkspaceExecutionSeam üzerinden önce sıcak VPS, yoksa GitHub Actions build.yml. */
    internal suspend fun buildApk(repo: String, ref: String?, branch: String?): String {
        val b = branch ?: ref ?: github.defaultBranch(repo)
        var dispatchError: Throwable? = null
        val seam = executionSeam { _, req ->
            val dispatched = runCatching { github.dispatchWorkflow(req.repo, "build.yml", req.branch, null) }
                .getOrElse { e -> dispatchError = e; return@executionSeam com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(false, com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_GITHUB, "") }
            com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult(
                true,
                com.suarez.coder.execution.WorkspaceExecutionSeam.BACKEND_GITHUB,
                "[GitHub Actions · VPS erişilemedi]\n" + dispatched,
            )
        }
        val res = seam.buildApk(repo, b)
        if (!res.ok) {
            throw ToolException("VPS erişilemedi ve GitHub Actions derlemesi başlatılamadı: ${dispatchError?.message ?: res.report}")
        }
        return res.report
    }

    private suspend fun ciWaitGitHub(repo: String, ref: String?, timeoutMinutes: Int): String {
        val isSha = ref != null && Regex("^[0-9a-f]{40}$").matches(ref)
        val sha = if (isSha) ref!! else github.headSha(repo, ref)
        val branch = if (isSha) null else ref
        val listener = ciListener
        listener?.started(repo, "commit ${sha.take(7)}")
        var success = false
        var summary = ""
        var apk: String? = null
        try {
            val deadline = System.currentTimeMillis() + timeoutMinutes * 60_000L
            var runs: List<GitHub.Run> = emptyList()
            var waitedForStart = 0
            var announced = ""
            while (System.currentTimeMillis() < deadline) {
                onToolHeartbeat?.invoke()
                runs = github.runsForSha(repo, sha)
                val names = runs.joinToString(", ") { it.name }
                if (names.isNotBlank() && names != announced) { announced = names; listener?.started(repo, names) }
                if (runs.isEmpty()) {
                    if (++waitedForStart > 8) {
                        summary = "Commit ${sha.take(7)} için başlayan bir workflow yok (2 dk beklendi)."
                        return summary
                    }
                } else if (runs.all { it.status == "completed" }) break
                delay(CI_POLL_MS)
            }
            if (runs.isEmpty() || runs.any { it.status != "completed" }) {
                summary = "Zaman aşımı ($timeoutMinutes dk): " + runs.joinToString { "${it.name}: ${it.status}" }
                return "$summary. Daha sonra tekrar ci_wait çağır."
            }
            var failed = runs.filter { it.conclusion != "success" && it.conclusion != "skipped" && it.conclusion != "cancelled" }
            var rerunNote = ""
            // A failure that looks transient (network, runner) or comes only from tests known to flip: re-run once, no model call.
            if (failed.isNotEmpty() && settings.flakyRetry) {
                val logs = failed.associate { it.id to runCatching { ciErrors(repo, it.id) }.getOrDefault("") }
                val known = flaky?.known(repo).orEmpty()
                val retry = failed.filter { r -> logs[r.id].orEmpty().let { com.suarez.coder.ci.Flaky.isTransient(it) || com.suarez.coder.ci.Flaky.onlyKnownFlaky(it, known) } }
                if (retry.isNotEmpty() && retry.all { runCatching { github.rerunFailedJobs(repo, it.id) }.getOrDefault(false) }) {
                    listener?.started(repo, "geçici hata: yeniden çalıştırılıyor")
                    delay(CI_POLL_MS)
                    while (System.currentTimeMillis() < deadline) {
                        runs = github.runsForSha(repo, sha)
                        if (runs.all { it.status == "completed" }) break
                        delay(CI_POLL_MS)
                    }
                    val again = runs.filter { it.conclusion != "success" && it.conclusion != "skipped" && it.conclusion != "cancelled" }
                    val flipped = retry.filter { r -> again.none { it.id == r.id } }
                    flipped.forEach { r -> flaky?.record(repo, com.suarez.coder.ci.Flaky.failedTests(logs[r.id].orEmpty())) }
                    rerunNote = if (flipped.isNotEmpty()) "Not: ilk çalıştırma geçici bir hatayla düştü, yeniden çalıştırılınca geçti (kod hatası değil).\n"
                        else "Not: geçici görünen hata nedeniyle bir kez yeniden çalıştırıldı, yine başarısız (gerçek hata olabilir).\n"
                    failed = again
                }
            }
            val sb = StringBuilder("Commit ${sha.take(7)}:\n").append(rerunNote)
            runs.forEach { sb.append("- ${it.name}: ${it.conclusion} (${it.url})\n") }
            // Only cancelled runs (superseded by a newer commit) prove nothing.
            success = failed.isEmpty() && runs.any { it.conclusion != "cancelled" }
            if (failed.isEmpty() && !success) {
                summary = "Tüm çalıştırmalar iptal edildi (yeni bir commit tarafından geçilmiş olabilir)."
                sb.append("\n").append(summary).append(" Son commit için tekrar ci_wait çağır.\n")
                return sb.toString()
            }
            if (success) {
                val ship = runCatching { github.shipFor(repo, sha, branch) }.getOrNull()
                apk = ship?.apkUrl ?: runCatching { github.artifactLink(repo, runs.map { it.id }) }.getOrNull()
                apk?.let { sb.append("\nAPK: ").append(it).append('\n') }
                shipMissing = com.suarez.coder.ci.AutoShip.warning(ship, repo, branch ?: sha, runs.lastOrNull()?.url)
                summary = runs.joinToString { "${it.name}: ${it.conclusion}" }
            } else {
                failed.forEach { r ->
                    val errors = ciErrors(repo, r.id)
                    if (summary.isBlank()) summary = "${r.name}: " + (errors.lines().firstOrNull { l -> l.isNotBlank() && !l.startsWith("##") && !l.startsWith("…") } ?: "başarısız")
                    sb.append("\nHatalar (${r.name}, run_id ${r.id}):\n").append(errors)
                }
            }
            return sb.toString()
        } finally {
            listener?.finished(repo, success, summary.ifBlank { "CI izleme durdu" }, apk)
        }
    }

    private fun recordStateUpdate(previousStep: String, plan: String, nextStep: String): String {
        val entry = StateUpdate(
            previousStep = previousStep.trim().take(300),
            plan = plan.trim().take(600),
            nextStep = nextStep.trim().take(300),
        )
        synchronized(stateUpdates) {
            if (stateUpdates.size >= 50) stateUpdates.removeAt(0)
            stateUpdates += entry
        }
        onStateUpdate?.invoke(entry)
        return "Durum kaydedildi.\nÖnceki adım: ${entry.previousStep}\nPlan: ${entry.plan}\nSıradaki adım: ${entry.nextStep}"
    }
}
