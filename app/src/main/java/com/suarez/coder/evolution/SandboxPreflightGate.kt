package com.suarez.coder.evolution

/**
 * Sıcak VPS (sandbox) commit öncesi hızlı derleme kapısı.
 *
 * executionBackend sandbox, strictGuardMode true ve sandboxPreflightCompile true iken commit atılmadan
 * gradlew compileDebugUnitTestKotlin --daemon çalıştırılır; derleme hatası varsa hatanın tam satırı modele döner
 * ve commit yapılmaz. Hiçbir adım model çağırmaz; kapı kapalıysa hiç koşmaz.
 */
class SandboxPreflightGate(
    private val executionBackend: String = "",
    private val strictGuardMode: Boolean = false,
    private val sandboxPreflightCompile: Boolean = true,
    private val runner: (suspend (String) -> String)? = null,
) {
    data class Result(val ran: Boolean, val ok: Boolean, val message: String)

    fun shouldRun(): Boolean = sandboxPreflightCompile && strictGuardMode && executionBackend == "sandbox" && runner != null

    suspend fun check(): Result {
        if (!shouldRun()) return Result(false, true, "")
        val run = runner ?: return Result(false, true, "")
        val output = runCatching { run.invoke(COMMAND) }.getOrElse { e ->
            return Result(true, false, "Sandbox derleme kapısı çalıştırılamadı: " + (e.message ?: e::class.simpleName ?: "hata"))
        }
        val err = firstError(output)
        return if (err == null) Result(true, true, "Sandbox ön derleme geçti.")
        else Result(true, false, "Commit atılmadı: sandbox ön derlemesi hata verdi\n" + err)
    }

    /** Çıktıdan ilk hata satırını (bir önceki/sonraki satır bağlamıyla) çıkarır. */
    fun firstError(output: String): String? {
        val lines = output.lines()
        val idx = lines.indexOfFirst { line -> ERROR_MARKERS.any { line.contains(it) } }
        if (idx < 0) return null
        val from = maxOf(0, idx - 1)
        val to = minOf(lines.size, idx + 3)
        return lines.subList(from, to).joinToString("\n").trim().ifBlank { null }
    }

    companion object {
        const val COMMAND = "./gradlew compileDebugUnitTestKotlin --daemon"
        private val ERROR_MARKERS = listOf("e: file:", "error:", "FAILURE:", "Unresolved reference", "Compilation error")
    }
}
