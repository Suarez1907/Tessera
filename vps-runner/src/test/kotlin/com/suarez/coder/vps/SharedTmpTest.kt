package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Test

class SharedTmpTest {
    private fun moved(command: String) = SharedTmp.moved(command, "/w/tmp")

    @Test
    fun wordsOfTheCommandAreMoved() {
        assertEquals("nohup x > /w/tmp/a.log 2>&1 & tail /w/tmp/a.log", moved("nohup x > /tmp/a.log 2>&1 & tail /tmp/a.log"))
        assertEquals("cd /w/tmp; ls /w/tmp/ && x >/w/tmp/b --out=/w/tmp/c", moved("cd /tmp; ls /var/tmp/ && x >/tmp/b --out=/tmp/c"))
        assertEquals("/w/tmp", moved("/tmp"))
        assertEquals("/w/tmp/x.log", SharedTmp.movedPath("/tmp/x.log", "/w/tmp"))
    }

    @Test
    fun whatMayBeMeantForAFileStays() {
        for (command in listOf("cat ./tmp/a /srv/tmp/b /tmpfs/c", "echo 'rm /tmp/a' >> clean.sh", "echo \"cd /tmp\" \\\" > x", "cat > run.sh <<'E'\ncp a /tmp/a\nE")) {
            assertEquals(command, moved(command))
        }
        assertEquals("cat > /w/tmp/r.sh <<E\ncp a /tmp/a\nE\nbash /w/tmp/r.sh", moved("cat > /tmp/r.sh <<E\ncp a /tmp/a\nE\nbash /tmp/r.sh"))
        assertEquals("tmp/x", SharedTmp.movedPath("tmp/x", "/w/tmp"))
    }
}
