package com.suarez.coder.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.agent.Agent
import com.suarez.coder.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Skills (repo and global), importing them from GitHub, and the cloud workflow tools. */
class SkillsController(
    private val scope: CoroutineScope,
    private val agent: () -> Agent,
) {
    // ---- Skills & cloud tools ----

    var skills by mutableStateOf<List<com.suarez.coder.skills.Skill>>(emptyList())
        private set
    var cloudInstalls by mutableStateOf<List<com.suarez.coder.cloudtools.CloudToolRunner.Install>?>(null)
        private set
    var skillsStatus by mutableStateOf<String?>(null)
        private set


    // ---- Importing skills from GitHub (starred repositories or a link) ----

    private val importer =
        com.suarez.coder.skills.SkillImporter(
            tree = { r, ref -> agent().tools.github.treeEntries(r, ref) },
            read = { r, p, ref -> agent().tools.github.readFileRaw(r, p, ref) },
        )
    var starred by mutableStateOf<List<com.suarez.coder.tools.GitHub.StarredRepo>?>(null)
        private set
    var candidates by mutableStateOf<List<com.suarez.coder.skills.SkillImporter.Candidate>?>(null)
        private set
    var importBusy by mutableStateOf<String?>(null)
        private set
    var importStatus by mutableStateOf<String?>(null)
        private set

    /** Starred repos; likely skill repositories (name, description or topics mention skills/agents) first. */
    fun loadStarred() {
        if (importBusy != null) return
        importBusy = "Yıldızlı repolar alınıyor"
        scope.launch {
            val r = runCatchingCancellable { withContext(Dispatchers.IO) { agent().tools.github.starredRepos() } }
            starred =
                r.getOrNull()?.sortedByDescending { s ->
                    val text = (s.fullName + " " + s.description + " " + s.topics.joinToString(" ")).lowercase()
                    listOf("skill", "claude", "agent", "prompt").count { text.contains(it) }
                }
            importStatus = r.exceptionOrNull()?.let { "Alınamadı: ${it.message?.take(160)}" }
            importBusy = null
        }
    }

    /** Lists the skills of a starred repo or of a pasted GitHub link (repo, folder or SKILL.md). */
    fun scanForSkills(input: String) {
        val ref =
            com.suarez.coder.skills.SkillImporter
                .parseRef(input) ?: run {
                importStatus = "Geçerli bir GitHub adresi değil."
                return
            }
        if (importBusy != null) return
        importBusy = "${ref.repo} taranıyor"
        candidates = null
        scope.launch {
            val r = runCatchingCancellable { withContext(Dispatchers.IO) { importer.scan(ref.repo, ref.ref, ref.path) } }
            candidates = r.getOrNull()
            importStatus =
                when {
                    r.isFailure -> "Taranamadı: ${r.exceptionOrNull()?.message?.take(160)}"
                    r.getOrNull().isNullOrEmpty() -> "${ref.repo} içinde SKILL.md bulunamadı."
                    else -> "${r.getOrNull()!!.size} yetenek bulundu."
                }
            importBusy = null
        }
    }

    fun clearCandidates() {
        candidates = null
        importStatus = null
    }

    fun importSkills(selected: List<com.suarez.coder.skills.SkillImporter.Candidate>) {
        if (selected.isEmpty() || importBusy != null) return
        importBusy = "İçe aktarılıyor"
        scope.launch {
            val done = ArrayList<String>()
            val failed = ArrayList<String>()
            val flagged = ArrayList<String>()
            withContext(Dispatchers.IO) {
                for (c in selected) {
                    val s = runCatching { importer.import(c) }.getOrNull()
                    if (s == null) {
                        failed += c.name
                        continue
                    }
                    agent().tools.skills?.saveGlobal(s)
                    // Suspicious content: imported but switched off until the user has looked at it.
                    if (com.suarez.coder.skills.SkillSafety
                            .scan(s)
                            .isNotEmpty()
                    ) {
                        agent().tools.skills?.setEnabled(s.name, false)
                        flagged +=
                            s.name
                    } else {
                        agent().tools.skills?.setEnabled(s.name, true)
                        done += s.name
                    }
                }
            }
            importStatus = "İçe aktarıldı: ${done.joinToString().ifBlank { "-" }}" +
                (if (flagged.isNotEmpty()) " · Uyarı nedeniyle kapalı eklendi (inceleyip açın): ${flagged.joinToString()}" else "") +
                if (failed.isNotEmpty()) " · Başarısız: ${failed.joinToString()}" else ""
            importBusy = null
            refreshSkills()
        }
    }

    /** Pulls the newest version of an imported skill from its source repository. */
    fun updateSkill(name: String) {
        val origin =
            agent().tools.skills
                ?.global(name)
                ?.origin ?: return
        scope.launch {
            skillsStatus = "$name güncelleniyor"
            val s = runCatchingCancellable { withContext(Dispatchers.IO) { importer.update(origin) } }.getOrNull()
            skillsStatus =
                if (s == null) {
                    "$name güncellenemedi (kaynak bulunamadı)."
                } else {
                    agent().tools.skills?.saveGlobal(s)
                    "$name güncellendi."
                }
            refreshSkills()
        }
    }

    fun refreshSkills(fetchRepo: Boolean = false) {
        val repo = agent().tools.activeRepo()
        scope.launch {
            val s = agent().tools.skills ?: return@launch
            if (fetchRepo) runCatchingCancellable { withContext(Dispatchers.IO) { s.refreshRepo(repo, force = true) } }
            skills = withContext(Dispatchers.IO) { s.all(repo) }
        }
    }

    fun setSkillEnabled(
        name: String,
        on: Boolean,
    ) {
        agent().tools.skills?.setEnabled(name, on)
        refreshSkills()
    }

    /** Saves a SKILL.md typed in the editor as a global skill; returns an error or null. */
    fun saveSkill(
        markdown: String,
        fallbackName: String,
    ): String? {
        val parsed =
            com.suarez.coder.skills.SkillParser
                .parse(markdown, fallbackName)
                ?: return "Geçersiz ad: küçük harf, rakam ve '-' kullanın (ör. godot-scene)."
        val old = skills.firstOrNull { it.name == parsed.name && it.source != com.suarez.coder.skills.Skill.Source.REPO }
        agent().tools.skills?.saveGlobal(parsed.copy(source = old?.source ?: com.suarez.coder.skills.Skill.Source.GLOBAL))
        refreshSkills()
        return null
    }

    fun deleteSkill(name: String) {
        agent().tools.skills?.deleteGlobal(name)
        refreshSkills()
    }

    fun refreshCloudTools() {
        val repo = agent().tools.activeRepo()
        if (repo.isBlank()) {
            cloudInstalls = emptyList()
            return
        }
        scope.launch {
            cloudInstalls = runCatchingCancellable { withContext(Dispatchers.IO) { agent().tools.cloud?.installState(repo, null) } }.getOrNull()
        }
    }

    fun installCloudTool(t: com.suarez.coder.cloudtools.CloudWorkflowTemplates.CloudTool) {
        val repo = agent().tools.activeRepo()
        scope.launch {
            skillsStatus = "${t.file} kuruluyor"
            skillsStatus =
                runCatchingCancellable { withContext(Dispatchers.IO) { agent().tools.cloud!!.install(repo, t, null, force = true) } }
                    .getOrElse { "Kurulamadı: ${it.message?.take(160)}" }
            refreshCloudTools()
        }
    }
}
