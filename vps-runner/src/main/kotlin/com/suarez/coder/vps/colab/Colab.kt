package com.suarez.coder.vps.colab

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The user's Google Colab: signing in to it, and the machines that jobs borrow there. A machine costs compute units for as
 * long as it runs, so each belongs to one chat or job and goes back when that has not used it for a while.
 */
class Colab internal constructor(
    private val dir: File,
    private val program: ColabProgram,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val idleMs: Long = IDLE_MS,
    tickMs: Long = TICK_MS,
    /** Where a job's files are on a machine. Not hidden, because the notebook server hands out no hidden files. */
    internal val base: String = "/content/tessera",
) {
    constructor(dir: File) : this(dir, ColabProgram(dir))

    enum class State { OFF, INSTALLING, WAITING, CHECKING, ON, FAILED }

    /** What Google says about the account. [rate] is in units an hour, for everything that runs, the user's own notebooks too. */
    class Usage(
        val balance: Double,
        val rate: Double,
        val atMs: Long,
    )

    /** What went wrong, in words for the model. */
    internal class Refused(
        message: String,
    ) : IOException(message)

    /** The machine did not answer, and nobody knows what it does. A command that runs there goes on. */
    internal class Silent(
        message: String,
    ) : IOException(message)

    /** A machine that [owner], a chat or a job, has right now. */
    internal inner class Lease(
        val name: String,
        val machine: ColabMachine,
        val owner: String,
        @Volatile var rate: Double,
    ) {
        val sinceMs = nowMs()

        @Volatile var lastUseMs = sinceMs

        @Volatile var isInUse = true

        /** The number of the command that was started last. */
        @Volatile var runs = 0

        @Volatile var isRunning = false

        @Volatile var isGone = false

        /** What stands on the machine, with its size and its time. */
        val sent = HashMap<String, String>()

        val units: Double get() = rate * (nowMs() - sinceMs) / MS_AN_HOUR
    }

    private val lock = Any()
    private val file = File(dir, "account.json")
    private val kept: JSONObject = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
    private var state = if (kept.optBoolean("connected")) State.ON else State.OFF
    private var problem = ""
    private var address = ""
    private var waitingSinceMs = 0L
    private var signIn: Process? = null

    /** Grows with every sign-in and sign-out, so that an earlier one that ends late changes nothing. */
    private var attempt = 0
    private var usage: Usage? = null
    private val leases = HashMap<String, Lease>()

    /** Names of machines that could not be given back yet. */
    private val leftovers = LinkedHashSet<String>()
    private val keeper = Executors.newSingleThreadScheduledExecutor { thread(start = false, isDaemon = true, name = "colab-keeper", block = it::run) }

    init {
        if (isConnected) keeper.execute { runCatching { findLeftovers() } }
        keeper.scheduleWithFixedDelay({ runCatching { tick() } }, tickMs, tickMs, TimeUnit.MILLISECONDS)
    }

    val isConnected: Boolean get() = synchronized(lock) { state == State.ON }

    /** The most units that one job may use. */
    val jobLimit: Double get() = synchronized(lock) { kept.optDouble("jobLimit", DEFAULT_JOB_LIMIT) }

    // ---- the account -----------------------------------------------------------------------------------------------

    /** Begins a sign-in. [toJson] then tells how far it is and gives the address to open. */
    fun connect() {
        val mine =
            synchronized(lock) {
                if (state == State.ON || state == State.INSTALLING || state == State.CHECKING || (state == State.WAITING && signIn?.isAlive == true)) return
                state = State.INSTALLING
                problem = ""
                address = ""
                ++attempt
            }
        thread(isDaemon = true, name = "colab-sign-in") {
            val error = runCatching { signIn(mine) }.exceptionOrNull() ?: return@thread
            synchronized(lock) {
                if (mine != attempt) return@synchronized
                state = State.FAILED
                problem = inWords(error.message.orEmpty())
            }
        }
    }

    private fun signIn(mine: Int) {
        program.install()
        val process = program.start("usage")
        synchronized(lock) {
            if (mine != attempt) return ColabProgram.end(process)
            signIn = process
        }
        val err = StringBuffer()
        val reader =
            thread(isDaemon = true, name = "colab-sign-in-reader") {
                runCatching {
                    process.errorStream.bufferedReader().forEachLine { line ->
                        err.append(line).append('\n')
                        val found = ADDRESS.find(line)?.value ?: return@forEachLine
                        synchronized(lock) {
                            if (mine != attempt) return@forEachLine
                            address = withFewerRights(found)
                            state = State.WAITING
                            waitingSinceMs = nowMs()
                        }
                    }
                }
            }
        val out = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        reader.join(READER_MS)
        val answer = ColabProgram.Answer(exitCode, out, err.toString())
        val found = usageIn(answer.out) ?: throw IOException(answer.problem)
        val email = EMAIL.find(program.run("whoami").out)?.groupValues?.get(1).orEmpty()
        synchronized(lock) {
            if (mine != attempt) return
            usage = found
            state = State.ON
            address = ""
            kept.put("connected", true).put("email", email)
            save()
        }
    }

    /** Hands over the code that Google showed. Some people copy the whole address of the page instead. */
    fun enter(code: String): Boolean {
        val given = code.trim().let { if ("code=" in it) URLDecoder.decode(it.substringAfter("code=").substringBefore('&'), "UTF-8") else it }
        if (given.isEmpty() || given.length > MAX_CODE || given.any { it.isWhitespace() }) return false
        val process =
            synchronized(lock) {
                if (state != State.WAITING) return false
                state = State.CHECKING
                signIn ?: return false
            }
        return runCatching { process.outputStream.use { it.write("$given\n".toByteArray()) } }.isSuccess
    }

    /** Gives every machine back and forgets the sign-in. */
    fun disconnect() {
        val process =
            synchronized(lock) {
                attempt++
                state = State.OFF
                address = ""
                problem = ""
                usage = null
                kept.put("connected", false).remove("email")
                save()
                signIn.also { signIn = null }
            }
        process?.let(ColabProgram::end)
        leasesNow().forEach(::giveBack)
        program.forget()
    }

    fun limitJobs(units: Double) {
        synchronized(lock) {
            kept.put("jobLimit", units.coerceIn(MIN_JOB_LIMIT, MAX_JOB_LIMIT))
            save()
        }
    }

    /** For the app. */
    fun toJson(): JSONObject {
        val now = if (isConnected) usage(FRESH_MS) else null
        return synchronized(lock) {
            JSONObject()
                .put("state", state.name)
                .put("address", address)
                .put("problem", problem)
                .put("email", kept.optString("email"))
                .put("balance", now?.balance)
                .put("rate", now?.rate)
                .put("jobLimit", jobLimit)
                .put("month", (kept.optJSONObject("months")?.optDouble(month(), 0.0) ?: 0.0) + leases.values.sumOf { it.units })
                .put(
                    "machines",
                    JSONArray(
                        leases.values.sortedBy { it.sinceMs }.map {
                            JSONObject().put("name", it.name).put("machine", it.machine.id).put("sinceMs", it.sinceMs).put("units", it.units).put("rate", it.rate).put("busy", it.isInUse || it.isRunning)
                        },
                    ),
                ).put("kinds", JSONArray(ColabMachine.entries.map { JSONObject().put("id", it.id).put("rate", rateOf(it)) }))
        }
    }

    /** Null when Google could not be asked. */
    internal fun usage(maxAgeMs: Long): Usage? {
        synchronized(lock) { usage?.takeIf { nowMs() - it.atMs <= maxAgeMs } }?.let { return it }
        val answer = program.run("usage")
        val found = usageIn(answer.out)
        synchronized(lock) {
            if (found != null) usage = found
            if (answer.wantsSignIn && state == State.ON) {
                state = State.FAILED
                problem = "Google oturumu kapanmış. Yeniden bağlan."
                kept.put("connected", false)
                save()
            }
            return usage
        }
    }

    private fun usageIn(out: String): Usage? {
        val balance = BALANCE.find(out)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull() ?: return null
        return Usage(balance, RATE.find(out)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0, nowMs())
    }

    // ---- machines --------------------------------------------------------------------------------------------------

    internal fun leaseOf(owner: String): Lease? = synchronized(lock) { leases[owner] }

    /** The machine that [owner] has, or a new one. An owner has one machine, so another kind takes the place of the first. */
    internal fun open(
        owner: String,
        machine: ColabMachine,
    ): Lease {
        leaseOf(owner)?.let { if (it.machine == machine) return it.also { lease -> lease.isInUse = true } else giveBack(it) }
        val before = usage(FRESH_MS)
        if (!isConnected) throw Refused("the user is signed out of Google Colab. Only they can sign in again, in the app under Ayarlar, Google Colab.")
        if (before != null && before.balance <= 0.0) throw Refused("the account has no compute units left.")
        val name = PREFIX + UUID.randomUUID().toString().take(8)
        val answer =
            try {
                program.run("new", "-s", name, *machine.flags.toTypedArray(), timeoutSec = NEW_SEC)
            } catch (e: InterruptedException) {
                synchronized(lock) { leftovers += name }
                throw e
            }
        if (!answer.isGood) {
            if (answer.exitCode == ColabProgram.TIMED_OUT) synchronized(lock) { leftovers += name }
            throw Refused("Google gave no ${machine.id} machine: ${answer.problem}")
        }
        val lease = Lease(name, machine, owner, rateOf(machine))
        synchronized(lock) { leases[owner] = lease }
        keeper.execute { runCatching { learnRate(lease, before) } }
        return lease
    }

    /** What the account pays for [lease] is what the rate went up by. Google names no price beforehand. */
    private fun learnRate(
        lease: Lease,
        before: Usage?,
    ) {
        val others = synchronized(lock) { leases.values.any { it !== lease && it.sinceMs >= (before?.atMs ?: 0L) } }
        val now = usage(0L)?.rate ?: return
        val rate = now - (before ?: return).rate
        if (others || rate <= 0.0 || lease.isGone) return
        lease.rate = rate
        synchronized(lock) {
            val rates = kept.optJSONObject("rates") ?: JSONObject().also { kept.put("rates", it) }
            rates.put(lease.machine.id, rate)
            save()
        }
    }

    internal fun rateOf(machine: ColabMachine): Double = synchronized(lock) { kept.optJSONObject("rates")?.optDouble(machine.id)?.takeIf { it > 0 } ?: machine.usualRate }

    /**
     * Runs the driver on the machine with [ask] and returns its answer. One connection in ten or so takes half a minute
     * instead of a second or two, and another try is nearly always faster. The driver does nothing twice.
     */
    internal fun drive(
        lease: Lease,
        ask: JSONObject,
        timeoutSec: Long,
    ): JSONObject {
        val mark = "<<${UUID.randomUUID()}>>"
        val encoded = Base64.getEncoder().encodeToString(ask.put("base", base).put("mark", mark).toString().toByteArray())
        val script = File.createTempFile("ask", ".py", program.transferDir())
        try {
            script.writeText("import base64, json\nASK = json.loads(base64.b64decode(\"$encoded\"))\n$DRIVER")
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec)
            var problem = ""
            for (patience in CONNECT_SEC) {
                val answer = call(lease, "exec", "-s", lease.name, "-f", script.path, "--timeout", "0", timeoutSec = timeoutSec, last = mark, connectSec = patience)
                val parts = answer.out.split(mark)
                if (parts.size > 2) return JSONObject(String(Base64.getDecoder().decode(parts[parts.size - 2])))
                problem = answer.problem
                if (System.nanoTime() > until) break
            }
            throw Silent(problem)
        } finally {
            script.delete()
        }
    }

    internal fun upload(
        lease: Lease,
        local: File,
        remote: String,
    ) {
        val answer = transfer(lease, "upload", "-s", lease.name, local.path, remote.removePrefix("/"))
        if (!answer.isGood) throw Refused("the files did not get there: ${answer.problem}")
    }

    internal fun download(
        lease: Lease,
        remote: String,
        local: File,
    ) {
        val answer = transfer(lease, "download", "-s", lease.name, remote.removePrefix("/"), local.path)
        if (!answer.isGood || !local.isFile) throw Refused("the files did not come back: ${answer.problem}")
    }

    private fun transfer(
        lease: Lease,
        vararg args: String,
    ): ColabProgram.Answer = call(lease, *args, timeoutSec = TRANSFER_SEC).let { if (it.isGood) it else call(lease, *args, timeoutSec = TRANSFER_SEC) }

    private fun call(
        lease: Lease,
        vararg args: String,
        timeoutSec: Long,
        last: String? = null,
        connectSec: Int = CONNECT_SEC.first(),
    ): ColabProgram.Answer {
        val answer = program.run(*args, timeoutSec = timeoutSec, last = last, connectSec = connectSec)
        lease.lastUseMs = nowMs()
        if (!answer.isGood && LOST.containsMatchIn(answer.problem)) {
            giveBack(lease)
            throw Refused("the machine is gone, with the files on it. Google takes machines back at times. The next call gets a new one.")
        }
        return answer
    }

    /** The job of [owner] is over. [stays] says that its machine may wait for the next message of the chat. */
    fun jobEnded(
        owner: String,
        stays: Boolean,
    ) {
        val lease = leaseOf(owner) ?: return
        if (!stays || lease.isRunning || lease.rate > MAX_WAITING_RATE) {
            keeper.execute { giveBack(lease) }
        } else {
            lease.lastUseMs = nowMs()
            lease.isInUse = false
        }
    }

    /** Gives back the machine called [name], for a user who does not want to wait. */
    fun stop(name: String): Boolean {
        giveBack(leasesNow().firstOrNull { it.name == name } ?: return false)
        return true
    }

    /** Before the runner ends. A machine that nobody knows of any more would go on using units. */
    fun closeAll() {
        keeper.shutdownNow()
        synchronized(lock) { signIn }?.let(ColabProgram::end)
        leasesNow().map { thread { runCatching { giveBack(it) } } }.forEach { it.join(CLOSE_MS) }
    }

    internal fun giveBack(lease: Lease) {
        synchronized(lock) {
            if (lease.isGone) return
            lease.isGone = true
            if (leases[lease.owner] === lease) leases.remove(lease.owner)
            val months = kept.optJSONObject("months") ?: JSONObject().also { kept.put("months", it) }
            months.put(month(), months.optDouble(month(), 0.0) + lease.units)
            leftovers += lease.name
            save()
        }
        stopLeftover(lease.name)
    }

    private fun stopLeftover(name: String) {
        val answer = program.run("stop", "-s", name)
        if (!answer.isGood && "not found" !in answer.problem) return
        program.forgetMachine(name)
        synchronized(lock) { leftovers -= name }
    }

    /** Machines of an earlier run of this runner, which nobody would use again. */
    private fun findLeftovers() {
        val names = SESSION.findAll(program.run("sessions").out).map { it.groupValues[1] }.toList()
        synchronized(lock) { leftovers += names.filter { name -> leases.values.none { it.name == name } } }
        tick()
    }

    private fun tick() {
        val now = nowMs()
        val stale = synchronized(lock) { signIn.takeIf { state == State.WAITING && now - waitingSinceMs > SIGN_IN_MS } }
        stale?.let(ColabProgram::end)
        leasesNow().filter { !it.isInUse && now - it.lastUseMs > idleMs }.forEach(::giveBack)
        synchronized(lock) { leftovers.toList() }.forEach(::stopLeftover)
    }

    private fun leasesNow(): List<Lease> = synchronized(lock) { leases.values.toList() }

    internal fun transferFile(suffix: String): File = File.createTempFile("files", suffix, program.transferDir())

    private fun month(): String = YearMonth.from(Instant.ofEpochMilli(nowMs()).atOffset(ZoneOffset.UTC)).toString()

    private fun save() {
        dir.mkdirs()
        val part = File(dir, "${file.name}.part")
        part.writeText(kept.toString())
        runCatching { Files.setPosixFilePermissions(part.toPath(), PosixFilePermissions.fromString("rw-------")) }
        Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        private const val PREFIX = "tessera-"
        private const val DEFAULT_JOB_LIMIT = 10.0
        private const val MIN_JOB_LIMIT = 0.5
        private const val MAX_JOB_LIMIT = 500.0

        /** A machine that costs more than this an hour does not wait for the next message. */
        private const val MAX_WAITING_RATE = 3.0
        private const val MS_AN_HOUR = 3_600_000.0
        private const val IDLE_MS = 10 * 60_000L
        private const val TICK_MS = 30_000L
        private const val FRESH_MS = 60_000L
        private const val SIGN_IN_MS = 15 * 60_000L
        private const val READER_MS = 5_000L
        private const val CLOSE_MS = 20_000L
        private const val NEW_SEC = 240L
        private const val TRANSFER_SEC = 600L

        /** How long each try waits for its connection. */
        private val CONNECT_SEC = listOf(10, 10, 60)
        private const val MAX_CODE = 1_000
        private val ADDRESS = Regex("""https://accounts\.google\.com/\S+""")
        private val EMAIL = Regex("""Email: *(\S+@\S+)""")
        private val BALANCE = Regex("""Current balance: *([\d.,]+)""")
        private val RATE = Regex("""Usage rate: *([\d.]+)""")
        private val SESSION = Regex("""(?m)^\[(tessera-[0-9a-f]+)]""")
        private val LOST = Regex("""appears to be lost|Session '[^']*' not found""")

        /** Seeing who the user is, and Colab. The program would also ask for the user's cloud projects and files. */
        private val RIGHTS = listOf("openid", "https://www.googleapis.com/auth/userinfo.email", "https://www.googleapis.com/auth/colaboratory")
        private val SCOPE = Regex("""([?&]scope=)[^&]*""")
        private val DRIVER: String by lazy { Colab::class.java.getResource("/colab/driver.py")!!.readText() }

        internal fun withFewerRights(address: String): String = SCOPE.replace(address) { it.groupValues[1] + URLEncoder.encode(RIGHTS.joinToString(" "), "UTF-8") }

        private fun inWords(problem: String): String =
            when {
                "invalid_grant" in problem || "Malformed" in problem -> "Kod geçersiz ya da süresi dolmuş. Yeniden bağlan ve yeni kodu gir."
                "EOF when reading" in problem || problem.isBlank() -> "Giriş tamamlanmadı. Yeniden dene."
                else -> problem
            }
    }
}
