package com.suarez.coder

import com.suarez.coder.evolution.SkeletonFirstWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkeletonFirstWriterTest {

    @Test
    fun returnsNullForStandardModel() {
        assertNull(SkeletonFirstWriter.skeletonFor("app/src/main/java/com/suarez/coder/A.kt", false, 500))
    }

    @Test
    fun returnsNullForSmallFiles() {
        assertNull(SkeletonFirstWriter.skeletonFor("app/src/main/java/com/suarez/coder/A.kt", true, 40))
    }

    @Test
    fun buildsSkeletonForLargeSmallModelFile() {
        val skeleton = SkeletonFirstWriter.skeletonFor("app/src/main/java/com/suarez/coder/Big.kt", true, 200)
        assertNotNull(skeleton)
        assertEquals("app.src.main.java.com.suarez.coder", skeleton!!.pkg)
        assertTrue(skeleton.signatures.any { it.contains("class Big") })
    }
}
