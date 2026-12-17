package com.suarez.coder.vps.planning

import java.io.File

data class ValidationResult(
    val referencedCount: Int,
    val verifiedCount: Int,
    val missingPaths: List<String>,
    val outOfRangeLines: List<String>,
    val warningBlock: String,
)

/** Validates the planner's file:line anchors without rejecting plans that contain no anchors. */
object FileLinePlanValidator {
    private val referencePattern =
        Regex(
            "(?<![A-Za-z0-9_])((?:[A-Za-z0-9_.-]+/)*[A-Za-z0-9_.-]+\\.[A-Za-z][A-Za-z0-9]{0,11}):(\\d+)(?:-(\\d+))?",
        )
    private val urlPattern = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val newFilePattern = Regex("(?:NEW\\s*:|\\bcreate\\b|yeni\\s+dosya)", RegexOption.IGNORE_CASE)

    fun validate(
        planText: String,
        workdir: File,
    ): ValidationResult {
        if (planText.isBlank()) return ValidationResult(0, 0, emptyList(), emptyList(), "")
        val root = workdir.canonicalFile
        val rootPrefix = root.path + File.separator
        val missing = LinkedHashSet<String>()
        val outOfRange = LinkedHashSet<String>()
        var referenced = 0
        var verified = 0

        val sanitized = urlPattern.replace(planText) { match -> " ".repeat(match.value.length) }
        for (match in referencePattern.findAll(sanitized)) {
            val lineStart = sanitized.lastIndexOf('\n', match.range.first).let { if (it < 0) 0 else it + 1 }
            val lineEnd = sanitized.indexOf('\n', match.range.last).let { if (it < 0) sanitized.length else it }
            val sourceLine = planText.substring(lineStart, lineEnd)
            if (newFilePattern.containsMatchIn(sourceLine)) continue

            val rawPath = match.groupValues[1]
            val firstLine = match.groupValues[2].toIntOrNull() ?: continue
            val lastLine = match.groupValues[3].toIntOrNull() ?: firstLine
            val reference = match.value.trimStart()
            referenced++

            val candidate = File(root, rawPath).canonicalFile
            val confined = candidate.path == root.path || candidate.path.startsWith(rootPrefix)
            if (!confined || !candidate.isFile) {
                missing += rawPath
                continue
            }
            val lineCount = runCatching { candidate.readLines().size }.getOrNull()
            if (lineCount == null) {
                missing += rawPath
                continue
            }
            if (firstLine < 1 || lastLine < firstLine || lastLine > lineCount) {
                outOfRange += "$reference (dosyada $lineCount satır var)"
                continue
            }
            verified++
        }

        val warningBlock =
            if (missing.isEmpty() && outOfRange.isEmpty()) {
                ""
            } else {
                buildString {
                    appendLine("[PLAN_GROUNDING_WARNING]")
                    appendLine(
                        "Plan dosya/satır dayanakları doğrulanamadı; düzenlemeden önce read_file ile gerçek yolu ve satırları doğrula.",
                    )
                    if (missing.isNotEmpty()) appendLine("Bulunamayan veya worktree dışı yollar: ${missing.joinToString(", ")}")
                    if (outOfRange.isNotEmpty()) append("Geçersiz satır aralıkları: ${outOfRange.joinToString(", ")}")
                }
            }
        return ValidationResult(
            referencedCount = referenced,
            verifiedCount = verified,
            missingPaths = missing.toList(),
            outOfRangeLines = outOfRange.toList(),
            warningBlock = warningBlock,
        )
    }
}
