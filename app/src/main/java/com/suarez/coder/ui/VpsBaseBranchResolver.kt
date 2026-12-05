package com.suarez.coder.ui

/**
 * Picks the VPS job base branch. A configured context/default ref wins. Otherwise the repo's
 * real GitHub `default_branch` is used. `main` is only the last resort when that lookup is blank.
 */
internal object VpsBaseBranchResolver {
    fun sanitize(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotBlank() && it.length <= 120 && !it.any(Char::isWhitespace) }

    fun configured(contextRef: String, defaultBranch: String): String? =
        sanitize(contextRef) ?: sanitize(defaultBranch)

    fun resolve(contextRef: String, defaultBranch: String, remoteDefault: String?): String =
        configured(contextRef, defaultBranch) ?: sanitize(remoteDefault) ?: "main"
}
