package com.suarez.coder.vps.benchmark

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BenchmarkSuiteCatalogTest {
    private val catalog = BenchmarkSuiteCatalog.loadDefault()

    @Test
    fun `loads all 36 deterministic tasks with unique ids and both repos`() {
        assertEquals("1.0", catalog.version)
        assertEquals("tessera-taktikx-v1", catalog.suiteId)
        assertEquals(36, catalog.tasks.size)
        assertEquals(
            36,
            catalog.tasks
                .map { it.id }
                .toSet()
                .size,
        )
        assertEquals(
            setOf("Suarez1907/Tessera", "Suarez1907/TaktikX"),
            catalog.tasks.map { it.repo }.toSet(),
        )
        assertEquals(20, catalog.tasks.count { it.repo == "Suarez1907/Tessera" })
        assertEquals(16, catalog.tasks.count { it.repo == "Suarez1907/TaktikX" })
        assertEquals((1..20).map { "tessera-%02d".format(it) }, catalog.tasks.take(20).map { it.id })
        assertEquals((1..16).map { "taktikx-%02d".format(it) }, catalog.tasks.drop(20).map { it.id })
        catalog.tasks.forEach { task ->
            assertTrue(task.toJson().getBoolean("evalOnly"))
            assertTrue(task.prompt.isNotBlank())
            assertTrue(task.verifyCommand.isNotBlank())
        }
    }

    @Test
    fun `filters by repo category difficulty and limit`() {
        val tessera = catalog.filter(repo = "Suarez1907/Tessera")
        assertEquals(20, tessera.size)
        assertTrue(tessera.all { it.repo == "Suarez1907/Tessera" })

        val security = catalog.filter(category = "security")
        assertTrue(security.isNotEmpty())
        assertTrue(security.all { it.category == "security" })

        val hardTaktikx = catalog.filter(repo = "Suarez1907/TaktikX", difficulty = "hard")
        assertTrue(hardTaktikx.isNotEmpty())
        assertTrue(hardTaktikx.all { it.repo == "Suarez1907/TaktikX" && it.difficulty == "hard" })

        val limited = catalog.filter(category = "bugfix", limit = 2)
        assertEquals(2, limited.size)
        assertEquals(catalog.filter(category = "bugfix").take(2), limited)
        assertTrue(catalog.filter(repo = "unknown/repo").isEmpty())
    }

    @Test
    fun `eval only payload disables merge and wip checkpoint`() {
        val task = catalog.task("tessera-01")
        val payload = catalog.evalOnlyRequestJson(task.id)
        assertTrue(payload.getBoolean("evalOnly"))
        assertFalse(payload.getBoolean("allowAutoMerge"))
        assertFalse(payload.getBoolean("pushWipCheckpoint"))
        assertEquals(task.id, payload.getString("benchmarkTaskId"))
        assertEquals(task.repo, payload.getString("repo"))
        assertEquals(task.prompt, payload.getString("prompt"))
        assertEquals(task.verifyCommand, payload.getString("verifyCommand"))
    }

    @Test
    fun `catalog json contains filtered totals and category counts`() {
        val filtered = catalog.filter(repo = "Suarez1907/TaktikX")
        val json = catalog.toJson(filtered)
        assertTrue(json.getBoolean("ok"))
        assertEquals("tessera-taktikx-v1", json.getString("suiteId"))
        assertEquals(16, json.getInt("totalTasks"))
        assertEquals(16, json.getJSONArray("tasks").length())
        assertEquals(
            filtered.groupingBy { it.category }.eachCount(),
            json.getJSONObject("categoryCounts").toMap().mapValues { (_, value) -> (value as Number).toInt() },
        )
    }

    @Test
    fun `rejects duplicate ids and missing required fields`() {
        val duplicate = catalog.tasks.last().copy(id = catalog.tasks.first().id)
        assertInvalid { BenchmarkSuiteCatalog("1.0", "duplicate-test", listOf(catalog.tasks.first(), duplicate)) }

        val source = JSONObject(catalog.toJson().toString())
        source.getJSONArray("tasks").getJSONObject(0).remove("prompt")
        assertInvalid { BenchmarkSuiteCatalog.fromJson(source) }
    }

    @Test
    fun `rejects invalid filters and nonpositive limits`() {
        assertInvalid { catalog.filter(category = "unknown") }
        assertInvalid { catalog.filter(difficulty = "impossible") }
        assertInvalid { catalog.filter(limit = 0) }
    }

    private fun assertInvalid(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected clean validation failure.
        }
    }
}
