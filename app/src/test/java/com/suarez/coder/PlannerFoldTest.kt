package com.suarez.coder

import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.PlanJson
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** submit_task_plan: dosyasiz test/CI/PR adimlari onceki goreve katlanir. */
class PlannerFoldTest {

    private fun planJson(tasks: String) = JSONObject(
        """{"repo":"o/r","branch":"feat/x","commit_message":"m","tasks":$tasks}""",
    )

    @Test
    fun emptyFilesCiPrStepFoldsIntoPreviousTask() {
        val (plan, err) = PlanJson.parse(
            planJson(
                """[
                {"id":"t1","title":"Kod","files":[{"path":"app/src/main/java/A.kt","action":"modify","instructions":"x"}],"acceptance_criteria":["derlenir"]},
                {"id":"t2","title":"CI ve PR","description":"testleri gecir","files":[],"acceptance_criteria":["CI yesil","PR acik"]}
                ]""",
            ),
            "o/r", OrchestratorMode.FULL_MULTI_AGENT, "istek",
        )
        assertNull(err)
        assertNotNull(plan)
        assertEquals(1, plan!!.tasks.size)
        val t = plan.tasks[0]
        assertTrue(t.requiresCi)
        assertTrue(t.acceptance.contains("CI yesil"))
        assertTrue(t.acceptance.contains("PR acik"))
        assertTrue(t.acceptance.contains("derlenir"))
    }

    @Test
    fun dependenciesOnFoldedTaskAreRemapped() {
        val (plan, err) = PlanJson.parse(
            planJson(
                """[
                {"id":"t1","title":"Kod","files":[{"path":"a/A.kt","action":"modify","instructions":"x"}]},
                {"id":"t2","title":"Test dogrulama","files":[]},
                {"id":"t3","title":"Inceleme","files":[{"path":"a/B.kt","action":"modify","instructions":"y"}],"depends_on":["t2"]}
                ]""",
            ),
            "o/r", OrchestratorMode.FULL_MULTI_AGENT, "istek",
        )
        assertNull(err)
        assertEquals(2, plan!!.tasks.size)
        assertEquals(listOf("t1"), plan.tasks.first { it.id == "t3" }.dependsOn)
    }

    @Test
    fun loneEmptyFilesTaskStillRejected() {
        val (plan, err) = PlanJson.parse(
            planJson("""[{"id":"t1","title":"CI","files":[]}]"""),
            "o/r", OrchestratorMode.FULL_MULTI_AGENT, "istek",
        )
        assertNull(plan)
        assertNotNull(err)
    }
}
