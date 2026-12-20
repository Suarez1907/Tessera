package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class VpsOutputHygieneTest {
    @Test
    fun eventsAndPersistedTerminalPayloadAreRedactedRecursively() {
        val dir = Files.createTempDirectory("job-hygiene").toFile()
        try {
            val store = VpsJobStore(dir)
            val registry = VpsJobRegistry(store = store, serverSecrets = listOf("server-sensitive-value"))
            val spec = VpsJobSpec(
                repo = "owner/repo", baseBranch = "main", newBranch = "fix/test", prompt = "model-sensitive-value",
                apiKey = "model-sensitive-value",
            )
            val job = registry.create(spec, "job-test")
            val message = "Bearer" + " short server-sensitive-value model-sensitive-value /home/private/work/file.kt"
            job.emit("progress", JSONObject().put("message", message))
            spec.wipeSecrets()
            val terminalMessage = "Bearer" + " short server-sensitive-value /home/private/work/file.kt"
            registry.finish(job, "error", JSONObject().put("message", terminalMessage)
                .put("nested", JSONArray().put(JSONObject().put("apiKey", "arbitrary-value").put("detail", terminalMessage))))

            val event = JSONObject(job.events.last().data)
            val all = event.toString() + job.terminalPayload.toString() +
                registry.snapshot(10).toString() + dir.walkTopDown().filter { it.isFile }.joinToString { it.readText() }
            listOf("short", "server-sensitive-value", "model-sensitive-value", "/home/private", "arbitrary-value")
                .forEach { assertFalse(it, all.contains(it)) }
            assertEquals("error", event.getString("type"))
            assertTrue(event.getBoolean("terminal"))
            assertTrue(event.getString("message").contains("[path]"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun eventBufferIsBoundedAndRetainsTerminalEvent() {
        val job = VpsJobRegistry.Job(
            "job-test",
            VpsJobSpec(repo = "owner/repo", baseBranch = "main", newBranch = "fix/test", prompt = "test"),
        )
        repeat(VpsJobRegistry.MAX_IN_MEMORY_EVENTS + 10) {
            job.emit("progress", JSONObject().put("message", "step $it"))
        }
        job.emit("done", JSONObject().put("type", "wrong"), isTerminal = true)
        assertEquals(VpsJobRegistry.MAX_IN_MEMORY_EVENTS, job.events.size)
        assertTrue(job.events.last().terminal)
        assertEquals("done", JSONObject(job.events.last().data).getString("type"))
        assertTrue(job.events.first().id > 1)
    }
}
