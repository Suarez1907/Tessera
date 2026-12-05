package com.suarez.coder.bots

import com.suarez.coder.github.OpenPullRequestWithChecks
import com.suarez.coder.github.PullRequestCiStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CiRadarMissionTest {

    private val repo = "Suarez1907/Tessera"

    private val failing = OpenPullRequestWithChecks(
        number = 42,
        title = "Radar",
        headBranch = "feat/radar",
        draft = false,
        htmlUrl = "https://github.com/Suarez1907/Tessera/pull/42",
        ciStatus = PullRequestCiStatus.FAILURE,
        failingChecks = listOf("build", "lint"),
        headSha = "abc123",
    )

    @Test
    fun ciFixMissionTargetsKodcuOnHeadBranchAndNeverAutoMerges() {
        val kodcu = BotProfileStore.defaultTemplates().first { it.handle == "@kodcu" }.copy(allowAutoMerge = true)
        val researcher = ResearcherBotProfile.create()
        val created = CiRadarMission.create(repo, failing, listOf(researcher, kodcu))

        assertTrue(created.dispatched)
        assertFalse(CiRadarMission.ALLOW_AUTO_MERGE)
        assertFalse(created.allowAutoMerge)
        assertEquals(CiRadarMission.KODCU_ID, created.mission!!.botId)
        assertEquals(CiRadarMission.KODCU_ID, created.bot!!.id)
        assertFalse(created.bot.readOnly)
        assertFalse(created.bot.allowAutoMerge)
        assertFalse(created.bot.toJson().getBoolean("allowAutoMerge"))
        assertEquals("feat/radar", created.mission.branchName)
        assertEquals(repo, created.mission.repo)
        assertEquals(CiRadarMission.prompt(repo, failing), created.mission.userIdea)
        assertEquals(created.mission.userIdea, CiRadarMission.prompt(repo, failing))
        assertTrue(created.mission.userIdea.contains("build"))
        assertTrue(created.mission.userIdea.contains("lint"))
        assertTrue(created.mission.userIdea.contains("allowAutoMerge=false"))
        assertTrue(created.mission.userIdea.contains("PR'ı merge etme"))
        assertTrue(created.mission.botId != ResearcherBotProfile.BOT_ID)
        assertTrue(created.mission.decisionLog.single().summary.contains("PR #42"))
    }

    @Test
    fun queuePersistsMissionAndSecondTapDoesNotDuplicate() {
        val store = BotQueueStore(File.createTempFile("ci-radar-queue", ".json"))
        val bots = BotProfileStore.defaultTemplates()
        val queued = CiRadarMission.queue(repo, failing, bots, store)

        assertTrue(queued.dispatched)
        assertFalse(queued.allowAutoMerge)
        val loaded = store.get(queued.mission!!.missionId)!!
        assertEquals(BotMissionStatus.QUEUED, loaded.status)
        assertEquals("feat/radar", loaded.branchName)
        assertEquals(CiRadarMission.KODCU_ID, loaded.botId)
        assertTrue(loaded.userIdea.contains("allowAutoMerge=false"))
        assertTrue(loaded.userIdea.contains("build"))

        val again = CiRadarMission.queue(repo, failing, bots, store)
        assertFalse(again.dispatched)
        assertFalse(again.allowAutoMerge)
        assertEquals(1, store.all().size)
        assertTrue(again.reason.contains("kuyrukta"))
    }

    @Test
    fun refusesResearcherMainAndGreenCi() {
        val researcherOnly = listOf(ResearcherBotProfile.create())
        val noBot = CiRadarMission.create(repo, failing, researcherOnly)
        assertFalse(noBot.dispatched)
        assertFalse(noBot.allowAutoMerge)
        assertNull(noBot.mission)

        val bots = BotProfileStore.defaultTemplates()
        val mainPr = failing.copy(headBranch = "main")
        val masterPr = failing.copy(headBranch = "master")
        assertFalse(CiRadarMission.create(repo, mainPr, bots).dispatched)
        assertFalse(CiRadarMission.create(repo, masterPr, bots).dispatched)
        assertFalse(CiRadarMission.create(repo, failing.copy(headBranch = "  "), bots).dispatched)

        val green = failing.copy(ciStatus = PullRequestCiStatus.SUCCESS, failingChecks = emptyList())
        assertFalse(CiRadarMission.create(repo, green, bots).dispatched)

        val cursorHead = failing.copy(headBranch = "cursor/cockpit-live-pr-ci-radar")
        val onCursor = CiRadarMission.create(repo, cursorHead, bots)
        assertTrue(onCursor.dispatched)
        assertEquals("cursor/cockpit-live-pr-ci-radar", onCursor.mission!!.branchName)
        assertFalse(onCursor.allowAutoMerge)
    }

    @Test
    fun branchWriteAllowsExactHeadAndBlocksTrunk() {
        val kodcu = BotProfileStore.defaultTemplates().first { it.id == CiRadarMission.KODCU_ID }
        assertNull(CiRadarMission.branchWriteError(kodcu, "cursor/pr-head", "cursor/pr-head"))
        assertNull(CiRadarMission.branchWriteError(kodcu, "other", "feat/local"))
        assertEquals(
            "main/master dalı hedeflenemez (blockMain=true, allowAutoMerge=false).",
            CiRadarMission.branchWriteError(kodcu, "cursor/pr-head", "main"),
        )
        assertEquals(
            "main/master dalı hedeflenemez (blockMain=true, allowAutoMerge=false).",
            CiRadarMission.branchWriteError(kodcu, "main", "main"),
        )
        assertTrue(CiRadarMission.branchWriteError(kodcu, "cursor/pr-head", "evil/other")!!.contains("feat/"))
    }
}
