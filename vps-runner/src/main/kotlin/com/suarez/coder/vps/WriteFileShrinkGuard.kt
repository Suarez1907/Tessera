package com.suarez.coder.vps

/** Rejects accidental whole-file truncation while leaving small rewrites and explicit migrations possible. */
object WriteFileShrinkGuard {
    const val MIN_EXISTING_LINES = 50
    const val SHRINK_RATIO = 0.5

    fun rejectionReason(
        existingContent: String?,
        newContent: String,
        allowDestructiveShrink: Boolean = false,
    ): String? {
        if (allowDestructiveShrink || existingContent == null) return null
        val existingLines = lineCount(existingContent)
        if (existingLines <= MIN_EXISTING_LINES) return null
        val newLines = lineCount(newContent)
        if (newLines >= existingLines * SHRINK_RATIO) return null
        return "write_file rejected: destructive shrink from $existingLines lines to $newLines lines. " +
            "Use replace_in_file/apply_patch surgical edits instead of truncating the file. " +
            "Set allow_destructive_shrink=true only when this replacement is intentional."
    }

    internal fun lineCount(content: String): Int = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
}
