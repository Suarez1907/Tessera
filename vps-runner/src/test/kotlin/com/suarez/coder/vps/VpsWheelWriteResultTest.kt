package com.suarez.coder.vps

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsWheelWriteResultTest {

    @Test
    fun rejectedWriteFileIsNotAnEdit() {
        val rejected = "ENGELLENDİ / ERROR: yazma reddedildi (allow_destructive_shrink gerekli)\n" +
            "write_file reddedildi; dosyayı değiştirmek için apply_patch (veya patch_file) kullan."
        assertFalse(VpsWheelJobRunner.wroteFile("write_file", "src/App.kt", rejected))
    }

    @Test
    fun failedPatchIsNotAnEdit() {
        assertFalse(VpsWheelJobRunner.wroteFile("patch_file", "src/App.kt", "ARAÇ HATASI (patch_file): no match"))
    }

    @Test
    fun successfulWriteAndDeleteAreEdits() {
        assertTrue(VpsWheelJobRunner.wroteFile("write_file", "src/App.kt", "Yazıldı: src/App.kt (120 satır)"))
        assertTrue(VpsWheelJobRunner.wroteFile("patch_file", "src/App.kt", "patch OK"))
        assertTrue(VpsWheelJobRunner.wroteFile("delete_file", "src/Old.kt", "silindi"))
    }

    @Test
    fun readOnlyToolsAndBlankPathsAreNotEdits() {
        assertFalse(VpsWheelJobRunner.wroteFile("read_file", "src/App.kt", "fun main() {}"))
        assertFalse(VpsWheelJobRunner.wroteFile("write_file", "", "Yazıldı"))
    }
}
