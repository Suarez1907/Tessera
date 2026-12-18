package com.suarez.coder.vps

/**
 * Deterministic compactor for raw unified `git diff` output.
 *
 * - Splits the diff into per-file sections at `diff --git a/... b/...` boundaries.
 * - Replaces noisy/generated file bodies (lockfiles, minified assets, snapshots,
 *   SVGs, binary diffs) with a compact one-line summary.
 * - Prioritizes test files, then source files, then everything else; sections that
 *   no longer fit within [maxChars] are truncated cleanly at line boundaries with an
 *   explicit `[... truncated K chars ...]` marker (never mid-line).
 *
 * Completely self-contained: no dependencies beyond the Kotlin stdlib.
 */
object GitDiffCompactor {
    data class CompactedDiff(
        val text: String,
        val totalFiles: Int,
        val omittedFiles: List<String>,
        val truncatedFiles: List<String>,
        val originalChars: Int,
        val compactedChars: Int,
    )

    private data class Section(
        val path: String,
        val body: String,
        val added: Int,
        val removed: Int,
        val noisy: Boolean,
        val priority: Int,
        val originalIndex: Int,
    )

    private const val TRUNCATION_MARKER_PREFIX = "[... truncated "
    private const val TRUNCATION_MARKER_SUFFIX = " chars ...]"

    fun compact(
        raw: String,
        maxChars: Int = 18_000,
    ): CompactedDiff {
        val originalChars = raw.length
        val sections = splitSections(raw)
        if (sections.isEmpty()) {
            return CompactedDiff(
                text = raw,
                totalFiles = 0,
                omittedFiles = emptyList(),
                truncatedFiles = emptyList(),
                originalChars = originalChars,
                compactedChars = originalChars,
            )
        }

        val omittedFiles = mutableListOf<String>()
        val truncatedFiles = mutableListOf<String>()

        // Deterministic ordering: priority (tests first), then original diff order.
        val ordered = sections.sortedWith(compareBy({ it.priority }, { it.originalIndex }))

        val kept = mutableListOf<Pair<String, String>>() // (sectionKey, rendered)
        var used = 0
        for (section in ordered) {
            val rendered =
                if (section.noisy) {
                    "[omitted generated/lockfile diff: ${section.path} (+${section.added}/-${section.removed} lines)]"
                } else {
                    section.body
                }
            val renderedLen = rendered.length + newlineLen(kept)
            if (used + renderedLen <= maxChars) {
                kept.add(section.path to rendered)
                used += renderedLen
                continue
            }
            // Section does not fully fit: try to truncate it cleanly.
            val remaining = maxChars - used
            if (remaining > 0) {
                val truncated = truncateCleanly(rendered, remaining)
                if (truncated != null) {
                    val truncatedLen = truncated.length + newlineLen(kept)
                    if (used + truncatedLen <= maxChars) {
                        kept.add(section.path to truncated)
                        used += truncatedLen
                        truncatedFiles.add(section.path)
                        continue
                    }
                }
            }
            omittedFiles.add(section.path)
        }

        // Restore original diff order for the final text.
        val keptByPath = LinkedHashMap<String, String>()
        for ((path, rendered) in kept) {
            keptByPath[path] = rendered
        }
        val orderedKept =
            sections
                .filter { it.path in keptByPath }
                .map { keptByPath.getValue(it.path) }

        val text = orderedKept.joinToString("\n")
        return CompactedDiff(
            text = text,
            totalFiles = sections.size,
            omittedFiles = omittedFiles,
            truncatedFiles = truncatedFiles,
            originalChars = originalChars,
            compactedChars = text.length,
        )
    }

    private fun newlineLen(kept: List<Pair<String, String>>): Int = if (kept.isEmpty()) 0 else 1

    private fun splitSections(raw: String): List<Section> {
        if (raw.isBlank()) return emptyList()
        // Normalize CRLF so line accounting is deterministic.
        val lines = raw.replace("\r\n", "\n").split("\n")
        val sections = mutableListOf<Section>()
        var currentBucket: MutableList<String>? = null
        var idx = 0
        for (line in lines) {
            if (line.startsWith("diff --git ")) {
                if (currentBucket != null) {
                    sections.add(buildSection(currentBucket, idx++))
                }
                currentBucket = mutableListOf(line)
            } else if (currentBucket != null) {
                currentBucket.add(line)
            }
        }
        if (currentBucket != null) sections.add(buildSection(currentBucket, idx))
        return sections
    }

    private fun buildSection(
        lines: List<String>,
        originalIndex: Int,
    ): Section {
        val header = lines.first()
        val path = extractPath(header) ?: "unknown"
        var added = 0
        var removed = 0
        var binary = false
        for (line in lines) {
            when {
                line.startsWith("+") && !line.startsWith("+++") -> added++
                line.startsWith("-") && !line.startsWith("---") -> removed++
                line.startsWith("Binary files ") && line.contains(" differ") -> binary = true
            }
        }
        val noisy = binary || isNoisyPath(path)
        return Section(
            path = path,
            body = lines.joinToString("\n"),
            added = added,
            removed = removed,
            noisy = noisy,
            priority = priorityOf(path),
            originalIndex = originalIndex,
        )
    }

    private fun extractPath(header: String): String? {
        // diff --git a/<path> b/<path>
        val marker = " b/"
        val idx = header.lastIndexOf(marker)
        if (idx < 0) return null
        val path = header.substring(idx + marker.length)
        return path.ifBlank { null }
    }

    private fun isNoisyPath(path: String): Boolean {
        val lower = path.lowercase()
        val fileName = lower.substringAfterLast('/')
        return when {
            fileName == "package-lock.json" -> true
            fileName == "yarn.lock" -> true
            fileName == "pnpm-lock.yaml" -> true
            fileName == "cargo.lock" -> true
            fileName.endsWith(".lock") -> true
            fileName.endsWith(".min.js") -> true
            fileName.endsWith(".min.css") -> true
            fileName.endsWith(".svg") -> true
            fileName.endsWith(".snap") -> true
            else -> false
        }
    }

    private fun priorityOf(path: String): Int {
        val lower = path.lowercase()
        val fileName = lower.substringAfterLast('/')
        val isTest =
            lower.contains("/test/") ||
                lower.contains("/tests/") ||
                lower.contains("/androidtest/") ||
                fileName.contains("test") ||
                fileName.endsWith("spec.ts") ||
                fileName.endsWith("spec.js")
        val isSource =
            lower.endsWith(".kt") ||
                lower.endsWith(".java") ||
                lower.endsWith(".kts") ||
                lower.endsWith(".py") ||
                lower.endsWith(".ts") ||
                lower.endsWith(".js") ||
                lower.endsWith(".go") ||
                lower.endsWith(".rs") ||
                lower.endsWith(".c") ||
                lower.endsWith(".cpp") ||
                lower.endsWith(".h") ||
                lower.endsWith(".hpp") ||
                lower.endsWith(".swift") ||
                lower.endsWith(".rb") ||
                lower.endsWith(".scala")
        return when {
            isTest -> 0
            isSource -> 1
            else -> 2
        }
    }

    /**
     * Truncates [text] to at most [budget] characters, cutting only at line
     * boundaries and appending an explicit marker. Returns null when the budget
     * is too small to even hold the marker.
     */
    private fun truncateCleanly(
        text: String,
        budget: Int,
    ): String? {
        // Compute marker length for a given dropped count deterministically.
        fun markerFor(dropped: Int): String = "$TRUNCATION_MARKER_PREFIX$dropped$TRUNCATION_MARKER_SUFFIX"
        // Start with an estimate, then adjust for digit-count changes.
        var dropped = (text.length - budget).coerceAtLeast(0)
        var candidate = markerFor(dropped)
        if (budget <= candidate.length) return null
        while (true) {
            val keep = budget - candidate.length
            if (keep <= 0) return null
            val cut = text.lastIndexOf('\n', keep - 1)
            val keptText = if (cut < 0) text.substring(0, keep) else text.substring(0, cut)
            val newDropped = text.length - keptText.length
            val newMarker = markerFor(newDropped)
            if (newMarker == candidate) {
                return keptText + "\n" + newMarker
            }
            dropped = newDropped
            candidate = newMarker
            if (budget <= candidate.length) return null
        }
    }
}
