package com.suarez.coder.vps.colab

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Google's program and its machines, all in [home]. What a machine runs is run here. */
internal class FakeColab(
    private val home: File,
) {
    private val program = File(home, "colab.py").apply { writeText(FakeColab::class.java.getResource("/colab/fake_colab.py")!!.readText()) }
    val account = File(home, "account")
    val work = File(home, "content/tessera/work")

    /** What the program was asked, without the paths. */
    val calls: List<String> get() = File(home, "calls.txt").takeIf { it.isFile }?.readLines().orEmpty()
    val machines: Map<String, Any?> get() = File(home, "machines.json").takeIf { it.isFile }?.let { JSONObject(it.readText()).toMap() }.orEmpty()

    init {
        File(home, "content").mkdirs()
    }

    fun set(vararg values: Pair<String, Any>) = File(home, "control.json").let { file ->
        val now = if (file.isFile) JSONObject(file.readText()) else JSONObject()
        values.forEach { (key, value) -> now.put(key, value) }
        replace(file, now.toString())
    }

    private fun replace(
        file: File,
        text: String,
    ) {
        val draft = File(home, "${file.name}.test").apply { writeText(text) }
        Files.move(draft.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    /** As it is when somebody signed in before. */
    fun signedIn(): FakeColab {
        set("signedOut" to false)
        account.mkdirs()
        File(account, "account.json").writeText("""{"connected":true,"email":"someone@example.com"}""")
        return this
    }

    fun lose() = replace(File(home, "machines.json"), "{}")

    fun colab(
        nowMs: () -> Long = System::currentTimeMillis,
        idleMs: Long = 600_000L,
        tickMs: Long = 600_000L,
    ) = Colab(account, ColabProgram(account, listOf("python3", program.path, home.path)), nowMs, idleMs, tickMs, base = File(home, "content/tessera").path)
}
