package com.suarez.coder.edge

import com.suarez.coder.edge.guards.OnDeviceDuplicateJobDetector
import com.suarez.coder.edge.guards.OnDeviceSecretMasker
import com.suarez.coder.edge.guards.PastRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDeviceGuardsCoordinatorTest {

    // Fake token assembled at runtime so no literal secret sits in the source (same convention as the masker test).
    private fun ghp() = "gh" + "p_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8"

    private val history = listOf(PastRequest(title = "Fix the login crash in LoginViewModel", ref = "PR #281"))

    @Test
    fun `maskOutbound masks a token and reports the count`() {
        val coordinator = OnDeviceGuardsCoordinator()

        val result = checkNotNull(coordinator.maskOutbound("use ${ghp()} for the call"))

        assertFalse(result.maskedText.contains(ghp()))
        assertTrue(result.maskedText.contains(OnDeviceSecretMasker.REDACTED))
        assertEquals(1, result.redactedCount)
    }

    @Test
    fun `maskOutbound returns null when the secret mask is off`() {
        val coordinator = OnDeviceGuardsCoordinator(flags = OnDeviceGuardFlags(secretMask = false))

        assertNull(coordinator.maskOutbound("use ${ghp()} for the call"))
    }

    @Test
    fun `maskOutbound returns null for empty text`() {
        assertNull(OnDeviceGuardsCoordinator().maskOutbound(""))
    }

    @Test
    fun `maskOutbound returns null instead of throwing when the masker fails`() {
        val coordinator = OnDeviceGuardsCoordinator(maskSecrets = { error("masker broke") })

        assertNull(coordinator.maskOutbound("plain text"))
    }

    @Test
    fun `duplicateWarning flags a near-identical past request`() {
        val coordinator = OnDeviceGuardsCoordinator()

        val warning = checkNotNull(coordinator.duplicateWarning("fix the login crash in LoginViewModel", history))

        assertEquals("PR #281", warning.matchedRef)
        assertTrue(warning.similarity >= OnDeviceDuplicateJobDetector.DEFAULT_THRESHOLD)
    }

    @Test
    fun `duplicateWarning stays silent for unrelated work`() {
        val coordinator = OnDeviceGuardsCoordinator()

        assertNull(coordinator.duplicateWarning("Refactor the VPS retry queue", history))
    }

    @Test
    fun `duplicateWarning returns null when the duplicate check is off`() {
        val coordinator = OnDeviceGuardsCoordinator(flags = OnDeviceGuardFlags(duplicateWarning = false))

        assertNull(coordinator.duplicateWarning("fix the login crash in LoginViewModel", history))
    }

    @Test
    fun `duplicateWarning returns null for blank request or empty history`() {
        val coordinator = OnDeviceGuardsCoordinator()

        assertNull(coordinator.duplicateWarning("  ", history))
        assertNull(coordinator.duplicateWarning("fix the login crash", emptyList()))
    }

    @Test
    fun `duplicateWarning returns null instead of throwing when the check fails`() {
        val coordinator = OnDeviceGuardsCoordinator(findDuplicate = { _, _ -> error("detector broke") })

        assertNull(coordinator.duplicateWarning("fix the login crash in LoginViewModel", history))
    }

    @Test
    fun `digest summarizes the modified file count from a live event stream`() {
        val coordinator = OnDeviceGuardsCoordinator()

        val digest = checkNotNull(coordinator.digest("Applied patch\n3 files changed"))

        assertEquals(3, digest.modifiedFiles)
        assertTrue(digest.lines().first().contains("3 dosya değiştirildi"))
    }

    @Test
    fun `digest returns null when the summary is off or the input is blank`() {
        assertNull(OnDeviceGuardsCoordinator(flags = OnDeviceGuardFlags(jobDigest = false)).digest("3 files changed"))
        assertNull(OnDeviceGuardsCoordinator().digest("   "))
    }

    @Test
    fun `digest returns null instead of throwing when the summarizer fails`() {
        val coordinator = OnDeviceGuardsCoordinator(digestEvents = { error("summarizer broke") })

        assertNull(coordinator.digest("3 files changed"))
    }

    @Test
    fun `classifyIntent routes a small fix to CODE_SMALL`() {
        val hint = checkNotNull(OnDeviceGuardsCoordinator().classifyIntent("fix the typo in the error message, small change"))

        assertEquals(Route.CODE_SMALL, hint.route)
    }

    @Test
    fun `classifyIntent routes an ops request to VPS_OPS`() {
        val hint = checkNotNull(OnDeviceGuardsCoordinator().classifyIntent("deploy this to the vps and restart nginx with systemctl"))

        assertEquals(Route.VPS_OPS, hint.route)
    }

    @Test
    fun `classifyIntent returns the ids of matching lessons`() {
        val rag = OnDeviceLessonRag()
        rag.index(listOf(LessonEntry(id = "lesson-typo", text = "fix the typo in the error message")))
        val coordinator = OnDeviceGuardsCoordinator(lessonRag = rag)

        val hint = checkNotNull(coordinator.classifyIntent("fix the typo"))

        assertTrue(hint.lessonIds.contains("lesson-typo"))
    }

    @Test
    fun `classifyIntent keeps the route when the lesson lookup throws`() {
        var calls = 0
        // The first embed call (during indexing) succeeds. Every later call, including the retrieval query, throws.
        val rag =
            OnDeviceLessonRag(
                embedder =
                    LessonEmbedder {
                        calls++
                        if (calls > 1) error("embed broke")
                        doubleArrayOf(1.0, 2.0)
                    },
            )
        rag.index(listOf(LessonEntry(id = "lesson-typo", text = "fix the typo")))
        val coordinator = OnDeviceGuardsCoordinator(lessonRag = rag)

        val hint = checkNotNull(coordinator.classifyIntent("fix the typo"))

        assertEquals(Route.CODE_SMALL, hint.route)
        assertTrue(hint.lessonIds.isEmpty())
    }

    @Test
    fun `classifyIntent returns null instead of throwing when the router fails`() {
        val coordinator = OnDeviceGuardsCoordinator(routeIntent = { error("router broke") })

        assertNull(coordinator.classifyIntent("fix the typo"))
    }

    @Test
    fun `classifyIntent returns null when intent routing is off`() {
        val coordinator = OnDeviceGuardsCoordinator(flags = OnDeviceGuardFlags(intentRouting = false))

        assertNull(coordinator.classifyIntent("fix the typo"))
    }

    @Test
    fun `turning one shield off leaves the other shields working`() {
        val coordinator = OnDeviceGuardsCoordinator(flags = OnDeviceGuardFlags(secretMask = false))

        assertNull(coordinator.maskOutbound("use ${ghp()}"))
        assertNotNull(coordinator.duplicateWarning("fix the login crash in LoginViewModel", history))
        assertNotNull(coordinator.digest("3 files changed"))
        assertNotNull(coordinator.classifyIntent("fix the typo"))
    }

    @Test
    fun `no shield throws when every collaborator fails`() {
        val broken =
            OnDeviceGuardsCoordinator(
                maskSecrets = { error("mask broke") },
                findDuplicate = { _, _ -> error("duplicate broke") },
                digestEvents = { error("digest broke") },
                routeIntent = { error("route broke") },
            )

        assertNull(broken.maskOutbound("text"))
        assertNull(broken.duplicateWarning("fix the login crash", history))
        assertNull(broken.digest("3 files changed"))
        assertNull(broken.classifyIntent("fix the typo"))
    }
}
