package com.suarez.coder.vps.core

/**
 * Notices a job that takes a site apart with commands. A page that scripts draw shows nothing to curl, so a model guesses one
 * address after the other, or feels its way through a saved page field by field. The browser of the job knows all of it after
 * one look, and nobody thinks of it when the user named another tool. So it is mentioned, once.
 */
internal class SiteLooks(
    private val hasBrowser: Boolean,
) {
    private val fetched = HashMap<String, Int>()
    private val opened = HashSet<String>()
    private var isTold = false

    /** True for a command that gets something from a site, or that looks into what an earlier one saved. */
    fun isAboutASite(command: String): Boolean = siteOf(command) != null || (fetched.isNotEmpty() && TreeState.LOG_DIR in command)

    /** What to add to the output of [command]; mostly nothing. */
    fun afterCommand(command: String): String {
        val site = siteOf(command) ?: return ""
        val times = fetched.merge(site, 1, Int::plus) ?: 1
        if (!hasBrowser || isTold || times < TELL_AT || site in opened) return ""
        isTold = true
        return "\n[harness] Looking for where $site gets its data? Open the page with ${CoreToolbox.VIEW_PAGE} before the next command: it lists every request that brought data with its address, saves the answers, " +
            "and shows which fields they hold; its steps can click to another date or tab. If the user named a tool, do with it what they asked for once you know the address."
    }

    /** Notes that the browser showed [target]. False when that is no page of the internet. */
    fun opened(target: String): Boolean {
        opened += hostIn(ADDRESS.find(target) ?: return false)
        return true
    }

    companion object {
        private const val TELL_AT = 2
        private val ADDRESS = Regex("""https?://([A-Za-z0-9.-]+\.[A-Za-z]{2,})""")
        private val FETCHES = Regex("""(?:^|[\s;&|(`'"])(?:curl|wget|obscura|httpx?|lynx|w3m)\s|requests\.|urllib|urlopen|\bfetch\(""")

        /** Files, code and packages come from here, and a browser shows nothing more of them. */
        private val STORES = Regex("""(?:^|\.)(?:github\.com|githubusercontent\.com|gitlab\.com|pypi\.org|pythonhosted\.org|npmjs\.(?:org|com)|crates\.io|maven\.org|gradle\.org|google\.com|googleapis\.com|huggingface\.co|debian\.org|ubuntu\.com)$""")

        /** The site whose page or data [command] gets, without a leading www. */
        fun siteOf(command: String): String? = if (FETCHES.containsMatchIn(command)) ADDRESS.findAll(command).map(::hostIn).firstOrNull { !STORES.containsMatchIn(it) } else null

        private fun hostIn(address: MatchResult): String = address.groupValues[1].lowercase().removePrefix("www.")
    }
}
