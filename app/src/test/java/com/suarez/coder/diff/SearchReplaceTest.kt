package com.suarez.coder.diff

class SearchReplaceTest {

    @Case
    fun testParseMarkdownHeadingPath() {
        val input = "### path/to/file.kt\n<<<<<<< SEARCH\nold line\n=======\nnew line\n>>>>>>> REPLACE"
        val result = SearchReplace.parse(input)
        Checks.assertTrue(result.errors.isEmpty())
        Checks.assertEquals(1, result.blocks.size)
        Checks.assertEquals("path/to/file.kt", result.blocks[0].path)
    }

    @Case
    fun testParsePathWithSpaces() {
        val input = "path/with spaces/file.kt\n<<<<<<< SEARCH\nold line\n=======\nnew line\n>>>>>>> REPLACE"
        val result = SearchReplace.parse(input)
        Checks.assertTrue(result.errors.isEmpty())
        Checks.assertEquals(1, result.blocks.size)
        Checks.assertEquals("path/with spaces/file.kt", result.blocks[0].path)
    }

    @Case
    fun testParsePathAfterEmptyLines() {
        val input = "path/to/file.kt\n\n<<<<<<< SEARCH\nold line\n=======\nnew line\n>>>>>>> REPLACE"
        val result = SearchReplace.parse(input)
        Checks.assertTrue(result.errors.isEmpty())
        Checks.assertEquals(1, result.blocks.size)
        Checks.assertEquals("path/to/file.kt", result.blocks[0].path)
    }
}
