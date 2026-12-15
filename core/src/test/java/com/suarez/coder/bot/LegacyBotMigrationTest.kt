package com.suarez.coder.bot

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Legacy bot migration + UnifiedBot persistence contract tests (idempotent, lossless, safe fallback). */
class LegacyBotMigrationTest {
    private fun legacy(
        id: String,
        type: String,
        model: String = "openrouter/m",
        readOnly: Boolean = false,
    ) = LegacyBotMigration.LegacyBotRecord(id = id, name = "Bot $id", type = type, modelId = model, readOnly = readOnly)

    @Test
    fun `known legacy types map to their capability`() {
        assertEquals(BotCapability.Coding, LegacyBotMigration.migrate(legacy("a", "feature-builder")).overrides.forcedCapability)
        assertEquals(BotCapability.Research, LegacyBotMigration.migrate(legacy("b", "researcher")).overrides.forcedCapability)
        assertEquals(BotCapability.Gardener, LegacyBotMigration.migrate(legacy("c", "gardener")).overrides.forcedCapability)
        assertEquals(BotCapability.Autopilot, LegacyBotMigration.migrate(legacy("d", "autopilot")).overrides.forcedCapability)
        assertEquals(BotCapability.SecurityAudit, LegacyBotMigration.migrate(legacy("e", "security-audit")).overrides.forcedCapability)
        assertEquals(BotCapability.PrMergeRelease, LegacyBotMigration.migrate(legacy("f", "release-manager")).overrides.forcedCapability)
    }

    @Test
    fun `unknown legacy type falls back to Coding plus readOnly safely`() {
        val bot = LegacyBotMigration.migrate(legacy("x", "quantum-magic-bot"))
        assertEquals(BotCapability.Coding, bot.overrides.forcedCapability)
        assertTrue("Bilinmeyen tip asla otomatik yazma yetkisi almamalı", bot.defaultReadOnly)
        assertEquals("quantum-magic-bot", bot.legacyType)
    }

    @Test
    fun `migration preserves identity and model without data loss`() {
        val bot = LegacyBotMigration.migrate(legacy("id-123", "feature-builder", model = "openrouter/kayitli-model"))
        assertEquals("id-123", bot.id)
        assertEquals("Bot id-123", bot.name)
        assertEquals("openrouter/kayitli-model", bot.primaryModel)
        assertEquals(UnifiedBot.SCHEMA_VERSION, bot.schemaVersion)
        assertEquals("feature-builder", bot.legacyType)
    }

    @Test
    fun `blank legacy model falls back to default primary model`() {
        val bot = LegacyBotMigration.migrate(legacy("y", "ci-bug-fixer", model = " "))
        assertEquals(LegacyBotMigration.DEFAULT_PRIMARY_MODEL, bot.primaryModel)
    }

    @Test
    fun `legacy researcher keeps readOnly`() {
        val bot = LegacyBotMigration.migrate(legacy("r", "researcher"))
        assertTrue(bot.defaultReadOnly)
    }

    @Test
    fun `omni legacy type migrates without forced capability`() {
        val bot = LegacyBotMigration.migrate(legacy("o", "omni-tessera"))
        assertNull(bot.overrides.forcedCapability)
        assertEquals(UnifiedBot.SCHEMA_VERSION, bot.schemaVersion)
        assertFalse(bot.defaultReadOnly)
    }

    @Test
    fun `migration is idempotent`() {
        val once = LegacyBotMigration.migrate(legacy("a", "feature-builder"))
        val twice = LegacyBotMigration.ensureMigrated(once)
        assertEquals(once, twice)
        assertSame(once, twice)
        val viaJson = LegacyBotMigration.fromJson(LegacyBotMigration.toJson(once))
        assertEquals(once, LegacyBotMigration.ensureMigrated(viaJson))
    }

    @Test
    fun `migrateAll keeps order and upgrades every record`() {
        val bots = LegacyBotMigration.migrateAll(listOf(legacy("1", "researcher"), legacy("2", "gardener"), legacy("3", "???")))
        assertEquals(listOf("1", "2", "3"), bots.map { it.id })
        assertTrue(bots.all { LegacyBotMigration.isMigrated(it) })
    }

    @Test
    fun `upgradeJson bumps v1 records and preserves unknown fields`() {
        val v1 =
            JSONObject()
                .put("id", "bot-9")
                .put("name", "Eski Bot")
                .put("primaryModel", "openrouter/eski")
                .put("schemaVersion", UnifiedBot.SCHEMA_VERSION_V1)
                .put("type", "researcher")
                .put("customField", "korunmali")
        val v2 = LegacyBotMigration.upgradeJson(v1)
        assertEquals(UnifiedBot.SCHEMA_VERSION, v2.getInt("schemaVersion"))
        assertEquals("korunmali", v2.getString("customField"))
        assertEquals("researcher", v2.getString("legacyType"))
        assertEquals(BotCapability.Research.name, v2.getJSONObject("overrides").getString("forcedCapability"))
        // v1 kaydı yerinde değiştirilmez.
        assertEquals(UnifiedBot.SCHEMA_VERSION_V1, v1.getInt("schemaVersion"))
    }

    @Test
    fun `upgradeJson is a no-op for v2 records`() {
        val v2 = LegacyBotMigration.toJson(UnifiedBot.create(primaryModel = "openrouter/m"))
        val again = LegacyBotMigration.upgradeJson(v2)
        assertEquals(v2.toString(), again.toString())
    }

    @Test
    fun `upgradeJson forces unknown types to safe readOnly coding`() {
        val v1 =
            JSONObject()
                .put("id", "bot-u")
                .put("primaryModel", "openrouter/m")
                .put("type", "space-cowboy")
        val v2 = LegacyBotMigration.upgradeJson(v1)
        assertEquals(BotCapability.Coding.name, v2.getJSONObject("overrides").getString("forcedCapability"))
        assertTrue(v2.getBoolean("defaultReadOnly"))
    }

    @Test
    fun `json roundtrip preserves all fields`() {
        val bot =
            UnifiedBot(
                id = "u-1",
                name = "Birleşik",
                primaryModel = "openrouter/ana",
                overrides =
                    RoutingOverrides(
                        forcedCapability = BotCapability.Gardener,
                        forcedGear = 4,
                        allowSubModels = true,
                        criticAlways = true,
                    ),
                legacyType = "gardener",
                defaultReadOnly = true,
            )
        assertEquals(bot, LegacyBotMigration.fromJson(LegacyBotMigration.toJson(bot)))
    }

    @Test
    fun `decodeAll tolerates corrupt persistence`() {
        assertTrue(LegacyBotMigration.decodeAll("not json").isEmpty())
        val encoded = LegacyBotMigration.encodeAll(listOf(UnifiedBot.create(primaryModel = "openrouter/m")))
        assertEquals(1, LegacyBotMigration.decodeAll(encoded).size)
    }

    @Test
    fun `legacy adapter routes through unified core`() =
        runBlocking {
            val adapter = LegacyBotAdapter(legacy("kb", "feature-builder"))
            assertEquals(BotCapability.Coding, adapter.unified.overrides.forcedCapability)
            // Legacy zorlaması araştırma niyetini ezer (geri uyumlu davranış korunur).
            val forced = adapter.route("dokümantasyon araştır")
            assertEquals(BotCapability.Coding, forced.capability)
            assertEquals(RoutingSource.USER_OVERRIDE, forced.source)
            // Serbest yönlendirme modunda ise niyet kazanır.
            val free = IntentRouter().route("dokümantasyon araştır ve özetle", adapter.withAutoRouting())
            assertEquals(BotCapability.Research, free.capability)
            assertTrue(free.readOnly)
            assertFalse(free.allowAutoMerge)
        }

    @Test
    fun `unified bot factory requires only the primary model`() {
        val bot = UnifiedBot.create(primaryModel = "openrouter/secilen")
        assertEquals(UnifiedBot.UNIFIED_BOT_ID, bot.id)
        assertEquals(UnifiedBot.UNIFIED_BOT_NAME, bot.name)
        assertEquals(UnifiedBot.SCHEMA_VERSION, bot.schemaVersion)
        assertEquals(RoutingOverrides(), bot.overrides)
        assertNull(bot.legacyType)
        assertNotNull(bot.id)
    }
}
