package com.suarez.coder.vps.resume

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResumableRequestStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun request(): JSONObject =
        JSONObject()
            .put("repo", "owner/repo")
            .put("baseBranch", "main")
            .put("newBranch", "holding/wo-1")
            .put("prompt", "do the work order")
            .put("maxBudgetUsd", 0.4)
            .put("githubToken", "gh_secret_value_1")
            .put(
                "modelBindings",
                JSONArray().put(
                    JSONObject()
                        .put("role", "worker")
                        .put("model", "m")
                        .put("baseUrl", "https://x.example/v1")
                        .put("apiKey", "model_secret_value_2"),
                ),
            )

    @Test
    fun savedRequestKeepsTheJobButNoSecret() {
        val dir = tmp.newFolder("req")
        val store = ResumableRequestStore(dir)
        store.save("job-abc", request())
        val raw = dir.listFiles()!!.single().readText()
        assertFalse(raw.contains("gh_secret_value_1"))
        assertFalse(raw.contains("model_secret_value_2"))
        val stored = ResumableRequestStore(dir).get("job-abc")!!
        assertTrue(stored.secretsRemoved)
        assertEquals("do the work order", stored.request.getString("prompt"))
        assertEquals(0.4, stored.request.getDouble("maxBudgetUsd"), 0.0)
        assertEquals("m", stored.request.getJSONArray("modelBindings").getJSONObject(0).getString("model"))
        assertFalse(stored.request.getJSONArray("modelBindings").getJSONObject(0).has("apiKey"))
    }

    @Test
    fun requestWithoutSecretsIsMarkedSafeToResumeAlone() {
        val store = ResumableRequestStore(tmp.newFolder("req"))
        store.save("job-free", JSONObject().put("repo", "owner/repo").put("prompt", "p").put("apiKey", ""))
        assertFalse(store.get("job-free")!!.secretsRemoved)
    }

    @Test
    fun unsafeIdsAreIgnoredAndRemoveDeletes() {
        val store = ResumableRequestStore(tmp.newFolder("req"))
        store.save("../escape", request())
        assertNull(store.get("../escape"))
        store.save("job-x", request())
        store.remove("job-x")
        assertNull(store.get("job-x"))
    }

    @Test
    fun mergeLetsTheCallerRefillKeysAndCheckpointSetsBranchAndPrompt() {
        val (stored, _) = ResumableRequestStore.stripSecrets(request().put("allowAutoMerge", true))
        val checkpoint =
            JobResumeService.ResumeRequest(
                resumedFromJobId = "job-old",
                repo = "owner/repo",
                baseBranch = "main",
                newBranch = "holding/wo-1",
                headSha = "abc1234",
                prompt = "[AUTO_WIP_RESUME]... do the work order",
            )
        val body =
            JSONObject().put(
                "modelBindings",
                JSONArray().put(JSONObject().put("role", "worker").put("model", "m").put("apiKey", "fresh_key")),
            )
        val merged = ResumableRequestStore.mergeForResume(stored, checkpoint, body, "job-old")
        assertEquals("fresh_key", merged.getJSONArray("modelBindings").getJSONObject(0).getString("apiKey"))
        assertEquals("abc1234", merged.getString("resumeHeadSha"))
        assertTrue(merged.getString("prompt").startsWith("[AUTO_WIP_RESUME]"))
        assertEquals("job-old", merged.getString("resumedFromJobId"))
        assertFalse(merged.getBoolean("allowAutoMerge"))
        assertEquals(0.4, merged.getDouble("maxBudgetUsd"), 0.0)
    }
}
