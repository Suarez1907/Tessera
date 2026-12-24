package com.suarez.coder.vps.core

/**
 * Notices a job that takes a site apart with commands. A page that scripts draw shows nothing to curl, so a model guesses one
 * address after the other, or feels its way through a saved page field by field. The browser of the job knows all of it after
 * one look. Told so, some models go on as before, so the look is taken for them, once for each site.
 */
internal class SiteLooks(
    /** Opens a page and tells which data came with it; null when that shows nothing. Null when the job has no browser. */
    private val look: ((String) -> String?)?,
) {
    private val fetched = HashMap<String, Int>()
    private val pages = HashMap<String, String>()
    private val opened = HashSet<String>()
    private var looks = 0

    /** True for a command that gets something from a site, or that looks into what an earlier one saved. */
    fun isAboutASite(command: String): Boolean = siteOf(command) != null || (fetched.isNotEmpty() && TreeState.LOG_DIR in command)

    /** What to add to the output of [command]; mostly nothing. */
    fun afterCommand(command: String): String {
        val site = siteOf(command) ?: return ""
        val times = fetched.merge(site, 1, Int::plus) ?: 1
        pageOf(command, site)?.let { pages[site] = it }
        val page = pages[site] ?: return ""
        if (look == null || times < LOOK_AT || looks >= MAX_LOOKS || !opened.add(site)) return ""
        looks++
        val data = look.invoke(page) ?: return ""
        return "\n[harness] The browser of this job opened $page as well. This is where the page gets its data, so there is no need to search its scripts for it:\n$data\n" +
            "[harness] ${CoreToolbox.VIEW_PAGE} does the same for another page of the site; its steps can click to another date or tab. If the user named a tool, do with it what they asked for."
    }

    /** Notes that the browser showed [target]. False when that is no page of the internet. */
    fun opened(target: String): Boolean {
        opened += hostIn(ADDRESS.find(target) ?: return false)
        return true
    }

    companion object {
        private const val LOOK_AT = 2
        private const val MAX_LOOKS = 3
        private val ADDRESS = Regex("""https?://([A-Za-z0-9.-]+\.[A-Za-z]{2,})(?::\d+)?([^\s"'`<>|\\)]*)""")
        private val FETCHES = Regex("""(?:^|[\s;&|(`'"])(?:curl|wget|obscura|httpx?|lynx|w3m)\s|requests\.|urllib|urlopen|\bfetch\(""")

        /** Files, code and packages come from here, and a browser shows nothing more of them. */
        private val STORES = Regex("""(?:^|\.)(?:github\.com|githubusercontent\.com|gitlab\.com|pypi\.org|pythonhosted\.org|npmjs\.(?:org|com)|crates\.io|maven\.org|gradle\.org|google\.com|googleapis\.com|huggingface\.co|debian\.org|ubuntu\.com)$""")

        private val DATA_HOST = Regex("""^(?:api|cdn|static|assets?)\d*\.""")

        /** Data, or a file that is a part of a page. */
        private val DATA_PATH = Regex("""/(?:api|_next|graphql|ajax)(?:/|$)|\.(?!(?:html?|php|aspx?|jsp)$)[a-z0-9]{2,5}$""", RegexOption.IGNORE_CASE)

        /** The shell or a script still has to fill something in. */
        private val OPEN_PLACES = Regex("""[{}*$]""")

        /** True for the address of a page of the internet, not of one this machine serves. */
        fun isAPage(target: String): Boolean = ADDRESS.find(target) != null

        /** The site whose page or data [command] gets, without a leading www. */
        fun siteOf(command: String): String? = if (FETCHES.containsMatchIn(command)) ADDRESS.findAll(command).map(::hostIn).firstOrNull { !STORES.containsMatchIn(it) } else null

        /** The page of [site] that [command] gets. Null when it gets only data or files. */
        private fun pageOf(
            command: String,
            site: String,
        ): String? = if (DATA_HOST.containsMatchIn(site)) null else ADDRESS.findAll(command).filter { hostIn(it) == site && isPage(it.groupValues[2]) }.firstOrNull()?.value

        private fun isPage(path: String): Boolean = !OPEN_PLACES.containsMatchIn(path) && !DATA_PATH.containsMatchIn(path.substringBefore('?').substringBefore('#'))

        private fun hostIn(address: MatchResult): String = address.groupValues[1].lowercase().removePrefix("www.")
    }
}
