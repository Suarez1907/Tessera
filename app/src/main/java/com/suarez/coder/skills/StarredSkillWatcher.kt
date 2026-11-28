package com.suarez.coder.skills

import com.suarez.coder.data.Settings
import com.suarez.coder.llm.Http
import com.suarez.coder.tools.GitHub
import okhttp3.Request
import org.json.JSONArray

/**
 * Watches the user's GitHub starred repositories (`GET /user/starred?sort=created&direction=desc`)
 * with ETag (`If-None-Match`) support so unchanged polls return 304 without spending API quota.
 * Newly starred repos are scanned via [SkillImporter]; only skills passing [SkillSafety] are added
 * to [SkillRepository] (existing skills are never duplicated, unsafe ones are skipped and recorded).
 */
class StarredSkillWatcher(
    private val fetchStarred: suspend (etag: String?) -> StarredPage,
    private val importer: SkillImporter,
    private val repository: SkillRepository,
    private val getEtag: () -> String,
    private val setEtag: (String) -> Unit,
    private val setLastSyncAt: (Long) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class StarredPage(
        val notModified: Boolean,
        val etag: String? = null,
        val repos: List<String> = emptyList(),
    )

    data class SyncResult(
        val notModified: Boolean = false,
        val scannedRepos: Int = 0,
        val added: List<String> = emptyList(),
        val skippedExisting: List<String> = emptyList(),
        val skippedUnsafe: List<String> = emptyList(),
        val failed: List<String> = emptyList(),
    )

    suspend fun sync(force: Boolean = false): SyncResult {
        val etag = if (force) null else getEtag().ifBlank { null }
        val page = fetchStarred(etag)
        if (page.notModified) {
            setLastSyncAt(now())
            return SyncResult(notModified = true)
        }
        val existingGlobals = repository.globals()
        val existingNames = existingGlobals.map { it.name }.toMutableSet()
        val existingOrigins = existingGlobals.mapNotNull { it.origin }.toMutableSet()
        val added = ArrayList<String>()
        val skippedExisting = ArrayList<String>()
        val skippedUnsafe = ArrayList<String>()
        val failed = ArrayList<String>()
        var scannedRepos = 0

        for (repo in page.repos) {
            scannedRepos++
            val candidates = runCatching { importer.scan(repo) }.getOrDefault(emptyList())
            for (c in candidates) {
                if (c.name in existingNames || c.origin in existingOrigins) {
                    skippedExisting += c.name
                    continue
                }
                val skill = runCatching { importer.import(c) }.getOrNull()
                if (skill == null) {
                    failed += c.name
                    continue
                }
                if (SkillSafety.scan(skill).isNotEmpty()) {
                    skippedUnsafe += skill.name
                    continue
                }
                repository.saveGlobal(skill)
                repository.setEnabled(skill.name, true)
                existingNames += skill.name
                skill.origin?.let { existingOrigins += it }
                added += skill.name
            }
        }

        page.etag?.takeIf { it.isNotBlank() }?.let(setEtag)
        setLastSyncAt(now())
        return SyncResult(
            notModified = false,
            scannedRepos = scannedRepos,
            added = added,
            skippedExisting = skippedExisting,
            skippedUnsafe = skippedUnsafe,
            failed = failed,
        )
    }

    companion object {
        private const val STARRED_URL = "https://api.github.com/user/starred?sort=created&direction=desc&per_page=30"

        fun create(settings: Settings, github: GitHub, repository: SkillRepository): StarredSkillWatcher {
            val importer = SkillImporter(
                tree = { repo, ref -> github.treeEntries(repo, ref) },
                read = { repo, path, ref -> github.readFileRaw(repo, path, ref) },
            )
            return StarredSkillWatcher(
                fetchStarred = { etag -> fetchStarredPage(settings.githubToken, etag) },
                importer = importer,
                repository = repository,
                getEtag = { settings.starredSkillsEtag },
                setEtag = { settings.starredSkillsEtag = it },
                setLastSyncAt = { settings.starredSkillsLastSyncAt = it },
            )
        }

        internal suspend fun fetchStarredPage(token: String, etag: String?): StarredPage {
            if (token.isBlank()) return StarredPage(notModified = true, etag = etag)
            val req = Request.Builder()
                .url(STARRED_URL)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "Coder-Android")
                .apply { if (!etag.isNullOrBlank()) header("If-None-Match", etag) }
                .get()
                .build()
            val res = Http.execute(req)
            if (res.code == 304) return StarredPage(notModified = true, etag = res.etag ?: etag)
            if (res.code !in 200..299) error("GitHub starred HTTP ${res.code}")
            val arr = JSONArray(res.body)
            val repos = (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("full_name")?.takeIf { it.isNotBlank() }
            }
            return StarredPage(notModified = false, etag = res.etag, repos = repos)
        }
    }
}
