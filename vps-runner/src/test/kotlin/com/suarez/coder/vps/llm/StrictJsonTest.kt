package com.suarez.coder.vps.llm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StrictJsonTest {
    @Test
    fun takesWhatTheStandardAllows() {
        for (text in listOf(
            "{}",
            " { } \n",
            """{"a":1,"b":[true,false,null,-1.5e+3,0],"c":{"d":"x"}}""",
            """{"content":"line\nnext \"quoted\" \u00e7 ğüş"}""",
        )) {
            assertTrue(text, StrictJson.isObject(text))
        }
    }

    @Test
    fun refusesWhatOnlyLenientParsersRead() {
        for (text in listOf(
            "",
            "null",
            "[1]",
            "\"x\"",
            "{'a':1}",
            "{a:1}",
            """{"a":True}""",
            """{"a":1,}""",
            """{"a":[1,]}""",
            """{"a":01}""",
            """{"a":"x""",
            """{"a":1""",
            """{"a":1}}""",
            """{"a" 1}""",
            """{"a":"\x"}""",
            """{"a":"\u12"}""",
            "{\"a\":\"line\nnext\"}",
        )) {
            assertFalse(text, StrictJson.isObject(text))
        }
    }

    @Test
    fun aLongFileInOneArgumentIsNoProblem() {
        assertTrue(StrictJson.isObject("{\"content\":\"" + "val x = 1\\\\n\\\"".repeat(50_000) + "\"}"))
        assertFalse("nesting has a limit", StrictJson.isObject("{\"a\":" + "[".repeat(5_000) + "]".repeat(5_000) + "}"))
    }
}
