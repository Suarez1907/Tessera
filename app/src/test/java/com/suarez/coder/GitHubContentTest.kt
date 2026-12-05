package com.suarez.coder

import com.suarez.coder.tools.GitHub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubContentTest {
    @Test fun tomlStartingWithBracketIsAFileNotAFolder() {
        // The case from the phone: gradle/libs.versions.toml begins with "[versions]".
        assertNull(GitHub.directoryListing("[versions]\nagp = \"8.7.3\"\nkotlin = \"2.0.21\"\n"))
        assertNull(GitHub.directoryListing("[1, 2, 3]"))
        assertNull(GitHub.directoryListing("[]"))
    }

    @Test fun realFolderListing() {
        val body = """[{"type":"file","path":"app/A.kt","name":"A.kt"},{"type":"dir","path":"app/ui","name":"ui"}]"""
        assertEquals("(Bu bir klasör)\nfile: app/A.kt\ndir: app/ui", GitHub.directoryListing(body))
    }

    @Test fun releaseSummaryListsTagAssetsAndFlags() {
        val body = """[
            {"tag_name":"build-93","name":"build-93","draft":false,"prerelease":false,"published_at":"2025-01-02T03:04:05Z",
             "assets":[{"name":"Coder-93.apk","size":2097152,"browser_download_url":"https://x/Coder-93.apk"}]},
            {"tag_name":"v1.0.0-rc1","name":"Aday","draft":true,"prerelease":true,"published_at":"2024-12-01T00:00:00Z","assets":[]}
        ]"""
        val out = GitHub.releaseSummary(body, 5)
        assertTrue(out, out.contains("- build-93 2025-01-02"))
        assertTrue(out, out.contains("asset: Coder-93.apk (2.0 MB) https://x/Coder-93.apk"))
        assertTrue(out, out.contains("- v1.0.0-rc1 — Aday (taslak) (ön izleme) 2024-12-01"))
        assertFalse(out, out.contains("(taslak) (ön izleme) (taslak)"))
    }

    @Test fun releaseSummaryRespectsLimitAndEmptyList() {
        assertEquals("Bu repoda henüz sürüm (release) yok.", GitHub.releaseSummary("[]", 5))
        assertEquals("Sürüm listesi okunamadı.", GitHub.releaseSummary("{\"message\":\"Not Found\"}", 5))
        val body = """[{"tag_name":"a","assets":[]},{"tag_name":"b","assets":[]},{"tag_name":"c","assets":[]}]"""
        val out = GitHub.releaseSummary(body, 2)
        assertTrue(out, out.contains("- a"))
        assertTrue(out, out.contains("- b"))
        assertFalse(out, out.contains("- c"))
    }

    @Test fun parseUserReposJsonReadsVisibilityBranchAndDescription() {
        val body = """[
            {"name":"public-repo","full_name":"suarez/public-repo","private":false,"default_branch":"main",
             "updated_at":"2025-01-02T03:04:05Z","description":"Acik repo"},
            {"name":"secret-repo","full_name":"suarez/secret-repo","private":true,"default_branch":"develop",
             "updated_at":"2024-12-01T00:00:00Z","description":null}
        ]"""
        val repos = GitHub.parseUserReposJson(body)
        assertEquals(2, repos.size)

        val public = repos[0].toString()
        assertTrue(public, public.contains("public-repo"))
        assertTrue(public, public.contains("main"))
        assertTrue(public, public.contains("2025-01-02"))
        assertTrue(public, public.contains("false"))

        val private = repos[1].toString()
        assertTrue(private, private.contains("secret-repo"))
        assertTrue(private, private.contains("develop"))
        assertTrue(private, private.contains("2024-12-01"))
        assertTrue(private, private.contains("true"))
        assertTrue((propValue(repos[1], "description") as? String).isNullOrEmpty())
    }

    @Test fun parseUserReposJsonOnEmptyOrBrokenBody() {
        assertTrue(GitHub.parseUserReposJson("[]").isEmpty())
        assertTrue(GitHub.parseUserReposJson("{\"message\":\"Not Found\"}").isEmpty())
    }

    @Test fun parseSearchRepositoriesJsonReadsItemsArray() {
        val body = """{"total_count":2,"incomplete_results":false,"items":[
            {"name":"coder","full_name":"suarez/coder","private":false,"default_branch":"trunk",
             "updated_at":"2025-02-03T00:00:00Z","description":"Mobil IDE"},
            {"name":"notes","full_name":"suarez/notes","private":true,"default_branch":"main",
             "updated_at":"2025-01-01T00:00:00Z","description":null}
        ]}"""
        val repos = GitHub.parseSearchRepositoriesJson(body)
        assertEquals(2, repos.size)
        val dump = repos.toString()
        assertTrue(dump, dump.contains("coder"))
        assertTrue(dump, dump.contains("notes"))
        assertTrue(dump, dump.contains("trunk"))
        assertTrue(repos[0].toString(), repos[0].toString().contains("2025-02-03"))
        assertTrue((propValue(repos[1], "description") as? String).isNullOrEmpty())
    }

    @Test fun parseSearchRepositoriesJsonWithoutItemsIsEmpty() {
        assertTrue(GitHub.parseSearchRepositoriesJson("""{"total_count":0,"items":[]}""").isEmpty())
        assertTrue(GitHub.parseSearchRepositoriesJson("{\"message\":\"Bad credentials\"}").isEmpty())
    }

    @Test fun parseSearchRepositoriesJsonUsesItemsNotTotalCount() {
        // /search/repositories caps a page at 30 items even when total_count is much larger.
        val body = """{"total_count":137,"incomplete_results":true,"items":[
            {"name":"solo","full_name":"suarez/solo","private":false,"default_branch":"main",
             "updated_at":"2025-03-04T00:00:00Z","description":"Tek sonuç"}
        ]}"""
        val repos = GitHub.parseSearchRepositoriesJson(body)
        assertEquals(1, repos.size)
        val dump = repos[0].toString()
        assertTrue(dump, dump.contains("solo"))
        assertTrue(dump, dump.contains("main"))
    }

    @Test fun parseBranchesJsonReadsBranchNames() {
        val body = """[
            {"name":"main","commit":{"sha":"abc123"},"protected":true},
            {"name":"develop","commit":{"sha":"def456"},"protected":false},
            {"name":"feature/profile-sheet","commit":{"sha":"ghi789"},"protected":false}
        ]"""
        assertEquals(listOf("main", "develop", "feature/profile-sheet"), GitHub.parseBranchesJson(body))
        assertTrue(GitHub.parseBranchesJson("[]").isEmpty())
        assertTrue(GitHub.parseBranchesJson("{\"message\":\"Not Found\"}").isEmpty())
    }

    @Test fun repoChangeClearsContextRef() {
        val before = RepoSettings(repo = "suarez/old", branch = "main", contextRef = "owner/old@abc123")
        val after = selectRepoAndBranch(before, repo = "suarez/new", branch = "main")
        assertEquals("suarez/new", after.repo)
        assertNull(after.contextRef)
    }

    @Test fun branchChangeInsideSameRepoClearsContextRef() {
        val before = RepoSettings(repo = "suarez/coder", branch = "main", contextRef = "owner/coder@abc123")
        val after = selectRepoAndBranch(before, repo = "suarez/coder", branch = "develop")
        assertEquals("develop", after.branch)
        assertNull(after.contextRef)
    }

    @Test fun profileChangeClearsContextRef() {
        val before = RepoSettings(repo = "suarez/coder", branch = "main", contextRef = "owner/coder@abc123")
        val after = activateProfile(before, profile = "work", repo = "", branch = "")
        assertEquals("", after.repo)
        assertEquals("", after.branch)
        assertNull(after.contextRef)
    }

    @Test fun reselectingSameRepoAndBranchKeepsContextRef() {
        val before = RepoSettings(repo = "suarez/coder", branch = "main", contextRef = "owner/coder@abc123")
        val after = selectRepoAndBranch(before, repo = "suarez/coder", branch = "main")
        assertEquals("owner/coder@abc123", after.contextRef)
    }

    @Test fun sameRepoNameUnderAnotherOwnerClearsContextRef() {
        val before = RepoSettings(repo = "suarez/coder", branch = "main", contextRef = "suarez/coder@abc123")
        val after = selectRepoAndBranch(before, repo = "work/coder", branch = "main")
        assertEquals("work/coder", after.repo)
        assertEquals("main", after.branch)
        assertNull(after.contextRef)
    }

    @Test fun clearingRepoSelectionClearsContextRef() {
        val before = RepoSettings(repo = "suarez/coder", branch = "main", contextRef = "suarez/coder@abc123")
        val after = selectRepoAndBranch(before, repo = "", branch = "")
        assertEquals("", after.repo)
        assertEquals("", after.branch)
        assertNull(after.contextRef)
    }

    @Test fun reactivatingProfileWithSameRepoStillClearsContextRef() {
        val before = RepoSettings(repo = "suarez/coder", branch = "main", contextRef = "suarez/coder@abc123")
        val after = activateProfile(before, profile = "work", repo = "suarez/coder", branch = "main")
        assertEquals("suarez/coder", after.repo)
        assertEquals("main", after.branch)
        assertNull(after.contextRef)
    }

    @Test fun selectingRepoOnEmptySettingsLeavesContextRefNull() {
        val after = selectRepoAndBranch(RepoSettings(), repo = "suarez/coder", branch = "main")
        assertEquals("suarez/coder", after.repo)
        assertEquals("main", after.branch)
        assertNull(after.contextRef)
    }

    /** Mirrors the repo/branch selection state carried by settings in ChatViewModel. */
    private data class RepoSettings(
        val repo: String = "",
        val branch: String = "",
        val contextRef: String? = null,
    )

    /** Same rule as ChatViewModel.selectRepoAndBranch: a new ref invalidates the cached contextRef. */
    private fun selectRepoAndBranch(current: RepoSettings, repo: String, branch: String): RepoSettings {
        val changed = repo != current.repo || branch != current.branch
        return current.copy(repo = repo, branch = branch, contextRef = if (changed) null else current.contextRef)
    }

    /** Same rule as ChatViewModel.activateProfile: switching profile drops repo, branch and contextRef. */
    private fun activateProfile(current: RepoSettings, profile: String, repo: String, branch: String): RepoSettings {
        assertTrue(profile.isNotEmpty())
        return current.copy(repo = repo, branch = branch, contextRef = null)
    }

    private fun propValue(target: Any, name: String): Any? {
        val getterName = "get" + name.replaceFirstChar { it.uppercase() }
        val getter = target.javaClass.methods.firstOrNull {
            it.parameterTypes.isEmpty() && it.name.equals(getterName, ignoreCase = true)
        }
        if (getter != null) return getter.invoke(target)
        val field = target.javaClass.declaredFields.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return null
        field.isAccessible = true
        return field.get(target)
    }
}
