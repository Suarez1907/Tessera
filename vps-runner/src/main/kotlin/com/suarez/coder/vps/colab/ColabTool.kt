package com.suarez.coder.vps.colab

import com.suarez.coder.vps.core.BuildCommands
import com.suarez.coder.vps.core.CoreShell
import com.suarez.coder.vps.core.TreeState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Path
import java.util.Base64
import java.util.Locale
import java.util.UUID

/** One job's way to a machine at Google Colab: it sends files there, runs a command, and brings back what came of it. */
class ColabTool internal constructor(
    private val colab: Colab,
    /** The chat or the job whose machine it is. */
    private val owner: String,
    worktree: File,
    /** What git knows of in the worktree, new files too. */
    private val files: () -> List<String>,
    /** How long the machine waits before it says that a command still runs. */
    private val pollSec: Int = POLL_SEC,
) {
    /** [check] tells how a build or test of the whole worktree ended; null for every other command. */
    internal class Result(
        val text: String,
        val check: Boolean? = null,
    )

    /** [name] is the path on the machine, which is the one in the worktree. */
    private class Sending(
        val changed: Map<String, File>,
        val gone: List<String>,
        val withheld: List<String>,
        val missing: List<String>,
    )

    private val root = worktree.canonicalFile
    private val inFile = "${colab.base}-files.tgz"
    private var lease: Colab.Lease? = null

    /** What this job used on machines that it no longer has, and what [lease] had used before the job came to it. */
    private var spentBefore = 0.0
    private var usedBefore = 0.0

    /** Command and wanted files of what runs, for the calls that only wait on. */
    private var command = ""
    private var wanted: List<String> = emptyList()
    private var isWholeTree = false

    private val spent: Double get() = spentBefore + (lease?.let { it.units - usedBefore } ?: 0.0)

    internal fun use(args: JSONObject): Result =
        try {
            val asked = args.optString("command").takeUnless { args.isNull("command") }.orEmpty().trim()
            val minutes = (args.opt("minutes")?.toString()?.toDoubleOrNull() ?: DEFAULT_MINUTES).coerceIn(0.1, MAX_MINUTES)
            when {
                asked.isNotEmpty() -> begin(asked, args, minutes)
                args.optBoolean("stop") -> follow(minutes = 0.0, stop = true)
                else -> follow(minutes)
            }
        } catch (e: Colab.Silent) {
            Result("The connection to the machine fails right now (${e.message}). What runs there goes on. Call run_on_colab without a command to wait for it.")
        } catch (e: Colab.Refused) {
            Result("ERROR: ${e.message}")
        } catch (e: IOException) {
            Result("ERROR: ${e.message ?: e.javaClass.simpleName}")
        }

    private fun begin(
        asked: String,
        args: JSONObject,
        minutes: Double,
    ): Result {
        val current = colab.leaseOf(owner)
        val named = args.optString("machine").takeUnless { args.isNull("machine") }.orEmpty()
        val machine =
            if (named.isBlank()) current?.machine ?: ColabMachine.CPU else ColabMachine.of(named) ?: return Result("ERROR: there is no machine '$named'. Machines: ${ColabMachine.entries.joinToString(", ") { it.id }}.")
        if (current?.isRunning == true) return Result("ERROR: the command before this one still runs. Call run_on_colab without a command to wait on, or with stop=true to end it.")
        val send = listOf(args.opt("send"))
        val sending = collect(send.flatMap(::texts), current?.takeIf { it.machine == machine }?.sent.orEmpty())
        if (sending.missing.isNotEmpty()) return Result("ERROR: not in the worktree: ${sending.missing.joinToString(", ")}.")
        val bytes = sending.changed.values.sumOf { it.length() }
        if (bytes > MAX_UP) return Result("ERROR: that is ${mb(bytes)} to send, and ${mb(MAX_UP)} is the most. Send less, or let the machine download it itself. Largest: ${largest(sending.changed)}.")
        if (spent >= colab.jobLimit) return Result(LIMIT_NOTE.format(Locale.ROOT, colab.jobLimit))

        val lease = take(machine)
        command = asked
        wanted = texts(args.opt("fetch"))
        isWholeTree = "." in send.flatMap(::texts).map { it.trim() }
        val ask = JSONObject().put("run", lease.runs + 1)
        if (sending.changed.isNotEmpty()) {
            val pack = colab.transferFile(".tgz")
            try {
                TarGz.write(sending.changed, pack)
                colab.upload(lease, pack, inFile)
            } finally {
                pack.delete()
            }
            ask.put("unpack", inFile)
        }
        if (sending.gone.isNotEmpty()) ask.put("remove", JSONArray(sending.gone))
        // The build tells whether it passed, not the `tail` behind it.
        ask.put("command", if (BuildCommands.kindOfLine(asked) == null) asked else "set -o pipefail\n$asked")
        lease.runs++
        lease.isRunning = true
        val until = endOf(minutes)
        val first = poll(lease, ask, until)
        sending.changed.forEach { (name, file) -> lease.sent[name] = stampOf(file) }
        lease.sent -= sending.gone.toSet()
        return follow(lease, first, until, withheld = sending.withheld)
    }

    /** Waits on for what runs already, or ends it. */
    private fun follow(
        minutes: Double,
        stop: Boolean = false,
    ): Result {
        val lease = colab.leaseOf(owner)
        if (lease?.isRunning != true) return Result(account(lease))
        adopt(lease)
        val until = endOf(minutes)
        return follow(lease, poll(lease, JSONObject().put("stop", stop).put("run", lease.runs), until), until, isStopped = stop)
    }

    private fun follow(
        lease: Colab.Lease,
        first: JSONObject,
        until: Long,
        withheld: List<String> = emptyList(),
        isStopped: Boolean = false,
    ): Result {
        var answer = first
        while (!answer.optBoolean("done") && !answer.optBoolean("unknown") && !isStopped && System.currentTimeMillis() < until && spent < colab.jobLimit) {
            answer = poll(lease, JSONObject().put("run", lease.runs), until)
        }
        if (answer.optBoolean("unknown")) {
            lease.isRunning = false
            return Result("ERROR: the command never got to the machine. Run it again.")
        }
        val isDone = answer.optBoolean("done")
        val log = logOf(answer)
        // As the machine measured it: the time until the answer was here says little about the command.
        val took = "${answer.optLong("took")} s"
        if (!isDone && !isStopped) {
            if (spent >= colab.jobLimit) {
                colab.giveBack(lease)
                return Result("${LIMIT_NOTE.format(Locale.ROOT, colab.jobLimit)} The command did not end before that, and the machine is given back.\n$log")
            }
            return Result("still running after $took on ${lease.machine.id} (${cost()}). Call run_on_colab without a command to wait on, or with stop=true to end it.\n$log")
        }
        lease.isRunning = false
        val exitCode = if (isDone) answer.optInt("exit", 1) else STOPPED
        val notes =
            listOfNotNull(
                keptLog(lease, answer),
                if (wanted.isEmpty() || !isDone) null else fetch(lease, answer),
                if (withheld.isEmpty()) null else "[harness] Not sent, because such files hold keys: ${withheld.joinToString(", ")}",
            )
        val text = (listOf("exit=$exitCode after $took on ${lease.machine.id} (${cost()})" + if (isStopped) " stopped" else "", log) + notes).filter { it.isNotEmpty() }.joinToString("\n")
        val isCheck = isDone && isWholeTree && BuildCommands.kindOfLine(command) != null && exitCode !in COULD_NOT_RUN
        return Result(text, if (isCheck) exitCode == 0 else null)
    }

    private fun endOf(minutes: Double): Long = System.currentTimeMillis() + (minutes * 60_000).toLong()

    private fun poll(
        lease: Colab.Lease,
        ask: JSONObject,
        until: Long,
    ): JSONObject {
        val wait = ((until - System.currentTimeMillis() + 999) / 1000).toInt().coerceIn(0, pollSec)
        if (wanted.isNotEmpty()) ask.put("fetch", JSONArray(wanted)).put("most", MAX_DOWN)
        return colab.drive(lease, ask.put("wait", wait).put("head", HEAD_BYTES).put("tail", TAIL_BYTES), wait + DRIVE_SEC)
    }

    private fun take(machine: ColabMachine): Colab.Lease = colab.open(owner, machine).also(::adopt)

    private fun adopt(lease: Colab.Lease) {
        if (this.lease === lease) return
        this.lease?.let { spentBefore += it.units - usedBefore }
        this.lease = lease
        // A new machine is this job's from its first second on.
        usedBefore = if (lease.runs == 0) 0.0 else lease.units
    }

    // ---- files there -----------------------------------------------------------------------------------------------

    private fun collect(
        send: List<String>,
        there: Map<String, String>,
    ): Sending {
        val found = LinkedHashMap<String, File>()
        val missing = ArrayList<String>()
        val known by lazy(files)
        for (raw in send) {
            val path = raw.trim().removePrefix("./").trimEnd('/').ifEmpty { "." }
            val place = if (path == ".") root else inside(path)
            val names =
                when {
                    path == "." -> known
                    place != null && place.isDirectory -> place.walkTopDown().onEnter { it.name != ".git" }.filter { it.isFile }.map { it.relativeTo(root).path }.toList()
                    place != null && place.isFile -> listOf(place.relativeTo(root).path)
                    else -> matching(path, known)
                }
            if (names.isEmpty() && path != ".") missing += raw
            // A link may lead out of the worktree. What it leads to inside of it goes along as a plain file.
            names.forEach { name -> inside(name)?.takeIf { it.isFile }?.let { found[name] = it } }
        }
        val withheld = found.keys.filter { KEY_FILE.containsMatchIn(it) }
        found -= withheld.toSet()
        val gone = if (send.isEmpty()) emptyList() else there.keys.filterNot { File(root, it).isFile }
        return Sending(found.filter { (name, file) -> there[name] != stampOf(file) }, gone, withheld, missing)
    }

    private fun matching(
        pattern: String,
        names: List<String>,
    ): List<String> {
        val matcher = runCatching { FileSystems.getDefault().getPathMatcher("glob:$pattern") }.getOrNull() ?: return emptyList()
        return names.filter { matcher.matches(Path.of(it)) }
    }

    private fun stampOf(file: File): String = "${file.length()}:${file.lastModified()}"

    private fun largest(files: Map<String, File>): String = files.entries.sortedByDescending { it.value.length() }.take(3).joinToString(", ") { "${it.key} (${mb(it.value.length())})" }

    private fun inside(path: String): File? = File(root, path).canonicalFile.takeIf { it.path.startsWith(root.path + File.separator) && !it.path.startsWith(File(root, ".git").path) }

    /** Some models write a list as one text. */
    private fun texts(value: Any?): List<String> =
        when (value) {
            null, JSONObject.NULL -> emptyList()
            is JSONArray -> (0 until value.length()).map { value.optString(it) }
            else -> value.toString().trim().let { text -> runCatching { JSONArray(text) }.getOrNull()?.let(::texts) ?: text.split(',', '\n') }
        }.map { it.trim() }.filter { it.isNotEmpty() }

    // ---- files back ------------------------------------------------------------------------------------------------

    private fun fetch(
        lease: Colab.Lease,
        answer: JSONObject,
    ): String {
        val missing = answer.optJSONArray("missing")?.let(::texts).orEmpty()
        val nothing = if (missing.isEmpty()) "" else "[harness] Not on the machine: ${missing.joinToString(", ")}"
        val bytes = answer.optLong("bytes")
        val pack = answer.optString("pack")
        if (pack.isEmpty()) {
            return if (bytes > MAX_DOWN) "[harness] Not fetched: ${answer.optInt("files")} files with ${mb(bytes)}, and ${mb(MAX_DOWN)} is the most. Name fewer, or let the machine upload them." else nothing
        }
        val names = ArrayList<String>()
        val local = colab.transferFile(".tgz")
        try {
            colab.download(lease, pack, local)
            TarGz.read(local, MAX_DOWN) { name -> inside(name)?.takeIf { !it.isDirectory }?.also { names += name } }
        } finally {
            local.delete()
        }
        // They are the same here and there now, so they are not sent again.
        names.forEach { name -> inside(name)?.let { lease.sent[name] = stampOf(it) } }
        val shown = names.take(MAX_NAMED).joinToString(", ") + if (names.size > MAX_NAMED) " and ${names.size - MAX_NAMED} more" else ""
        return "[harness] In the worktree now (${mb(bytes)}): $shown" + if (nothing.isEmpty()) "" else "\n$nothing"
    }

    private fun logOf(answer: JSONObject): String {
        val head = String(Base64.getDecoder().decode(answer.optString("head")))
        val tail = String(Base64.getDecoder().decode(answer.optString("tail")))
        val left = answer.optLong("size") - HEAD_BYTES - TAIL_BYTES
        val text = if (left <= 0) head + tail else "$head\n... [$left more bytes] ...\n$tail"
        // A progress bar writes one line over and over. Only the last state of it says something.
        return CoreShell.clip(BuildCommands.withoutNoise(text.lineSequence().joinToString("\n") { it.trimEnd('\r').substringAfterLast('\r') }))
    }

    /** A log that was cut is kept whole, so that the model can search in it. */
    private fun keptLog(
        lease: Colab.Lease,
        answer: JSONObject,
    ): String? {
        val size = answer.optLong("size")
        if (size <= HEAD_BYTES + TAIL_BYTES || size > MAX_LOG) return null
        val name = "${TreeState.LOG_DIR}/colab-${lease.runs}.log"
        val target = File(root, name).apply { parentFile.mkdirs() }
        return runCatching { colab.download(lease, "${colab.base}/runs/${lease.runs}.log", target) }.exceptionOrNull().let { if (it == null) "[harness] Full output: $name" else null }
    }

    /** So that a question about the units needs no machine. */
    private fun account(lease: Colab.Lease?): String {
        val left = colab.usage(ACCOUNT_AGE_MS)?.let { "%.1f compute units are left".format(Locale.ROOT, it.balance) } ?: "Google does not say how many compute units are left"
        val limit = "One job may use %.1f".format(Locale.ROOT, colab.jobLimit)
        return "Nothing runs${if (lease == null) ", and there is no machine" else " on the ${lease.machine.id} machine"}. $left. $limit, this one used %.2f.".format(Locale.ROOT, spent)
    }

    private fun cost(): String {
        val balance = colab.usage(Long.MAX_VALUE)?.balance
        return "%.2f units so far".format(Locale.ROOT, spent) + if (balance == null) "" else ", %.0f left".format(Locale.ROOT, balance)
    }

    private fun mb(bytes: Long): String = "%.1f MB".format(Locale.ROOT, bytes / 1_000_000.0)

    companion object {
        const val NAME = "run_on_colab"
        internal const val DEFAULT_MINUTES = 10.0
        internal const val MAX_MINUTES = 30.0
        private const val POLL_SEC = 25
        private const val ACCOUNT_AGE_MS = 60_000L
        private const val DRIVE_SEC = 90L
        private const val HEAD_BYTES = 4_000
        private const val TAIL_BYTES = 24_000
        private const val MAX_LOG = 20_000_000L
        private const val MAX_UP = 100_000_000L
        private const val MAX_DOWN = 200_000_000L
        private const val MAX_NAMED = 12
        private const val STOPPED = 137
        private val COULD_NOT_RUN = setOf(126, 127)
        private const val LIMIT_NOTE = "ERROR: this job has used the %.1f compute units that the user allows for one job. They can raise that in the app under Ayarlar, Google Colab."

        /** Files that people keep keys in. Git ignores most of them, but a call can name them. */
        private val KEY_FILE = Regex("""(?i)(^|/)(\.env(\..+)?|\.netrc|\.npmrc|\.pypirc|id_(rsa|dsa|ecdsa|ed25519)|local\.properties|credentials(\.json)?|.+\.(pem|key|p12|pfx|jks|keystore))$""")

        internal val DESCRIPTION: String =
            "Run a bash command on a machine at Google Colab, which the user pays for in compute units. For what this server cannot do or takes too long for: a GPU or TPU (training, " +
                "image, speech and video models, OCR, embeddings), much memory, many cores for a long test suite or data job, or a program you do not trust near this server. " +
                "Everything else belongs in run_shell, which is free and starts at once. The machine is Ubuntu with Python, PyTorch and CUDA, you are root, and it can download from the internet. " +
                "Commands start in an empty folder that keeps the paths of the worktree. Files and installed packages stay between calls. After the last call the machine waits about 10 minutes " +
                "for the next message of the chat; a command that still runs when you finish is ended. Let long work save its state in files, and let it use every core and the GPU: " +
                "test runners take one core unless told otherwise (pytest -n auto with pytest-xdist). Asked how many units are left, call this with no arguments at all: that takes no machine."

        internal val MACHINES: String =
            "Default: the one you have, else cpu. Take the smallest that does it; another kind gives up the one before with its files. Units an hour, about: " +
                ColabMachine.entries.joinToString("; ") { "${it.id} ${it.usualRate.let { rate -> if (rate % 1.0 == 0.0) rate.toInt().toString() else rate.toString() }} (${it.about})" }
    }
}
