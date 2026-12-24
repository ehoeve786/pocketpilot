package app.pocketpilot.core.tools

import app.pocketpilot.capability.api.apps.AppAdminArgs
import app.pocketpilot.capability.api.shell.AdbQuery
import app.pocketpilot.capability.api.shell.ShellResult
import app.pocketpilot.capability.api.shell.SystemReader
import app.pocketpilot.core.audit.SecretMasker
import app.pocketpilot.core.model.CapabilityId
import app.pocketpilot.core.model.ContentPart
import app.pocketpilot.core.model.RiskTier
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.ToolAnnotations
import app.pocketpilot.core.model.ToolCall
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolResult
import app.pocketpilot.core.model.ToolSpec
import app.pocketpilot.core.model.int
import app.pocketpilot.core.model.long
import app.pocketpilot.core.model.string
import app.pocketpilot.core.orchestrator.ToolHandler
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

private const val OUTPUT_PROPS =
    """"grep":{"type":"string","description":"Keep only output lines containing this text (ignoring case); saves tokens"},
    "maxChars":{"type":"integer","minimum":200,"maximum":60000,"description":"Default 6000"}"""

private fun readSpec(
    name: String,
    title: String,
    description: String,
    properties: String,
    required: String,
    tier: RiskTier,
) = ToolSpec(
    name = name,
    title = title,
    description = description,
    inputSchema = schema("""{"type":"object","properties":{$properties},"required":[$required],"additionalProperties":false}"""),
    riskTier = tier,
    requiredScopes = setOf(Scope.DEVICE_READ),
    requiredCapabilities = setOf(CapabilityId.RUN_SHELL),
    annotations = ToolAnnotations(readOnly = true),
)

/** Cuts [result] to [maxChars] and says how to see more. */
private fun output(
    result: ShellResult,
    maxChars: Int,
    redact: Boolean = false,
): ToolResult {
    // Personal details are masked in every adb output, not only in logs: a dump can show emails and phone numbers.
    val stdout = LogRedactor.redact(result.stdout.trimEnd())
    val text =
        buildString {
            if (result.timedOut) append("Timed out; partial output.\n")
            if (result.exitCode != 0 && !result.timedOut) append("Exit code ${result.exitCode}\n")
            // Logs are newest last, so they keep their end.
            if (stdout.length > maxChars && redact) append("[cut: ${stdout.length - maxChars} earlier characters; narrow it with grep]\n")
            if (stdout.isEmpty()) append("(no output)") else append(if (redact) stdout.takeLast(maxChars) else stdout.take(maxChars))
            if (stdout.length > maxChars && !redact) {
                append("\n[cut: ${stdout.length - maxChars} more characters; narrow it with grep or raise maxChars]")
            }
            val stderr = result.stderr.trim()
            if (stderr.isNotEmpty()) append("\nstderr: ").append(stderr.take(ERROR_CHARS))
        }
    return ToolResult(content = listOf(ContentPart.Text(text)), isError = result.exitCode != 0 && stdout.isEmpty())
}

private fun ToolCall.maxChars(): Int = (arguments.int("maxChars") ?: DEFAULT_CHARS).coerceIn(200, 60_000)

private const val DEFAULT_CHARS = 6_000
private const val ERROR_CHARS = 500

/** `adb.query`: any read-only adb shell command, without asking the owner. */
class AdbQueryTool(
    private val reader: SystemReader,
) : ToolHandler {
    override val spec =
        readSpec(
            "adb.query",
            "Read system state",
            "Runs one read-only adb shell command through Shizuku, without opening any app, for troubleshooting and " +
                "anything the other tools do not report. Examples: dumpsys battery, dumpsys batterystats --charged, " +
                "dumpsys meminfo <package>, dumpsys wifi, dumpsys activity activities, dumpsys deviceidle, " +
                "cmd wifi status, cmd package list packages -3, settings get global <key>, getprop ro.build.version.security_patch, " +
                "am get-standby-bucket <package>, appops get <package>, top -b -n 1 -m 10, ps -A, df -h, ip addr, ip route, " +
                "ping -c 3 1.1.1.1, cat /sys/class/power_supply/battery/temp. Allowed programs: " +
                "${AdbQuery.PROGRAMS.joinToString()}; dumpsys -l lists services. Only commands that change nothing run; services " +
                "holding personal data (notifications, accounts, messages, calls, location, clipboard) are refused. " +
                "Words cannot contain spaces or quotes, and there are no pipes: use grep instead. Use shell.exec to change things.",
            """"command":{"type":"string","description":"For example dumpsys battery"},$OUTPUT_PROPS,
            "timeoutMs":{"type":"integer","minimum":1000,"maximum":60000,"description":"Default 15000"}""",
            "\"command\"",
            RiskTier.READ,
        )

    override val timeoutMs: Long = 65_000

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val argv = AdbQuery.split(call.arguments.string("command") ?: invalid("Give command"))
        try {
            AdbQuery.check(argv)
        } catch (e: IllegalArgumentException) {
            invalid(e.message ?: "Not a read-only command")
        }
        val timeout = (call.arguments.long("timeoutMs") ?: 15_000L).coerceIn(1_000, 60_000)
        return output(reader.read(argv, call.arguments.string("grep").orEmpty(), timeout), call.maxChars())
    }
}

/** `adb.logs`: recent logcat lines and crashes, for finding out why an app misbehaves. */
class AdbLogsTool(
    private val reader: SystemReader,
) : ToolHandler {
    override val spec =
        readSpec(
            "adb.logs",
            "Read logs",
            "Reads the phone's recent logs (logcat) through Shizuku, newest last, to find out why an app crashes or " +
                "misbehaves. source: logcat (default), crashes (Java crash stack traces) or anr (apps that froze). " +
                "Give package to see one app only. Emails, phone numbers and tokens are masked.",
            """"package":{"type":"string"},"source":{"type":"string","enum":["logcat","crashes","anr"]},
            "level":{"type":"string","enum":["V","D","I","W","E"],"description":"Lowest level to show, default W"},
            "minutes":{"type":"integer","minimum":1,"maximum":1440,"description":"How far back, default 15"},
            "lines":{"type":"integer","minimum":1,"maximum":2000,"description":"At most this many lines, default 150"},
            $OUTPUT_PROPS""",
            "",
            RiskTier.SENSITIVE,
        )

    override suspend fun targetPackage(call: ToolCall): String? = call.arguments.string("package")

    override suspend fun confirmationDetail(call: ToolCall): String =
        "Read ${call.arguments.string("source") ?: "logcat"} logs of ${call.arguments.string("package") ?: "all apps"}"

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val pkg = call.arguments.string("package")?.also { if (!AppAdminArgs.PACKAGE.matches(it)) invalid("Not a package name: $it") }
        val lines = (call.arguments.int("lines") ?: 150).coerceIn(1, 2_000)
        val grep = call.arguments.string("grep").orEmpty()
        val result =
            when (call.arguments.string("source") ?: "logcat") {
                "crashes" -> {
                    reader
                        .read(listOf("logcat", "-d", "-b", "crash", "-v", "time", "-t", "$lines"), grep, TIMEOUT_MS)
                        .onlyBlocks(pkg) { "FATAL EXCEPTION" in it || "*** ***" in it }
                }

                "anr" -> {
                    reader
                        .read(listOf("dumpsys", "dropbox", "--print", "data_app_anr"), grep, TIMEOUT_MS)
                        .onlyBlocks(pkg) { it.startsWith("========") }
                }

                "logcat" -> {
                    logcat(pkg, call, lines, grep)
                }

                else -> {
                    invalid("source must be logcat, crashes or anr")
                }
            }
        return output(result, call.maxChars(), redact = true)
    }

    private suspend fun logcat(
        pkg: String?,
        call: ToolCall,
        lines: Int,
        grep: String,
    ): ShellResult {
        val level = call.arguments.string("level") ?: "W"
        if (level !in setOf("V", "D", "I", "W", "E")) invalid("level must be V, D, I, W or E")
        val minutes = (call.arguments.int("minutes") ?: 15).coerceIn(1, 1_440)
        val since = "%.3f".format(java.util.Locale.ROOT, (System.currentTimeMillis() - minutes * 60_000L) / 1000.0)
        val argv = mutableListOf("logcat", "-d", "-v", "time", "-T", since, "*:$level")
        var filter = grep
        if (pkg != null) {
            val pid =
                reader
                    .read(listOf("pidof", pkg), "", TIMEOUT_MS)
                    .stdout
                    .trim()
                    .substringBefore(' ')
            // A running app is filtered by process; otherwise keep the lines that name it.
            if (pid.toIntOrNull() != null) {
                argv += "--pid=$pid"
            } else if (filter.isEmpty()) {
                filter = pkg
            }
        }
        val result = reader.read(argv, filter, TIMEOUT_MS)
        return result.copy(
            stdout =
                result.stdout
                    .lineSequence()
                    .toList()
                    .takeLast(lines + 1)
                    .joinToString("\n"),
        )
    }

    /** Keeps the reports (each starting at a line [starts] accepts) that mention [pkg]. */
    private fun ShellResult.onlyBlocks(
        pkg: String?,
        starts: (String) -> Boolean,
    ): ShellResult {
        if (pkg == null) return this
        val blocks = mutableListOf<MutableList<String>>()
        stdout.lineSequence().forEach { line ->
            if (starts(line) ||
                blocks.isEmpty()
            ) {
                blocks += mutableListOf(line)
            } else {
                blocks.last() += line
            }
        }
        val kept = blocks.filter { block -> block.any { pkg in it } }
        return copy(stdout = kept.joinToString("\n") { it.joinToString("\n") })
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
    }
}

/** Masks personal data that apps write to their logs. */
internal object LogRedactor {
    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val PHONE = Regex("\\+\\d{7,15}\\b|\\(?\\b\\d{3}\\)?[ .-]\\d{3}[ .-]\\d{4}\\b")

    /** The Wi-Fi network name in `dumpsys wifi` and `cmd wifi` output, which can show where the owner is. */
    private val NETWORK_NAME = Regex("(?i)(\"?SSID\"?\\s*[:=]\\s*|SSID\\s+)(\"[^\"]*\"|[^\\s,]+)")

    /** Tokens and keys first, as the audit log masks them in commands, then personal details. */
    fun redact(text: String): String =
        SecretMasker
            .mask(text)
            .replace(EMAIL, "[email]")
            .replace(PHONE, "[phone]")
            .replace(NETWORK_NAME) { "${it.groupValues[1]}[network]" }
}

/**
 * `device.battery_usage`: the apps that used the most battery since the last full charge. batterystats
 * lists usage by user ID, which models cannot turn into app names, so they ended up paging through
 * Settings instead.
 */
class BatteryUsageTool(
    private val reader: SystemReader,
) : ToolHandler {
    override val spec =
        readSpec(
            "device.battery_usage",
            "Battery use by app",
            "Lists the apps that used the most battery since the phone was last fully charged, with estimated mAh " +
                "and their share of what apps used, read through Shizuku without opening any app. Use it instead of " +
                "Settings > Battery. It also gives what the battery really drained, and warns when the estimates or an app's " +
                "CPU count cannot be right.",
            """"top":{"type":"integer","minimum":1,"maximum":50,"description":"How many apps, default 10"}""",
            "",
            RiskTier.READ,
        )

    override val timeoutMs: Long = 65_000

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val top = (call.arguments.int("top") ?: DEFAULT_TOP).coerceIn(1, MAX_TOP)
        val stats = reader.read(CHARGED, "uid", STATS_TIMEOUT_MS)
        val usage = BatteryUsage.parse(stats.stdout)
        if (usage.isEmpty()) {
            return ToolResult.error(
                ToolErrorCode.ELEMENT_NOT_FOUND,
                "Android reported no battery use per app yet",
                "Try again later, or read dumpsys batterystats --charged with adb.query",
            )
        }
        val packages =
            BatteryUsage.packagesByUid(
                reader.read(listOf("cmd", "package", "list", "packages", "-U"), "", LIST_TIMEOUT_MS).stdout,
            )
        // The checks run side by side and each one may fail: without them the list is still shown.
        var onBatteryMs: Long? = null
        val (drained, cpu) =
            coroutineScope {
                // Each checkin read keeps only the lines it needs: the whole dump can pass the shell's output limit,
                // which would cut the per-app lines. The bt and pws lines are one line each.
                // What the battery really lost, to check the per-app estimates against. The text dump is read only
                // when the checkin dump has no power summary.
                val drain =
                    async {
                        optional { BatteryUsage.checkinDrain(read(CHECKIN, ",l,pws,")) }
                            ?: optional { BatteryUsage.actualDrain(read(CHARGED, "drain")) }
                    }
                // How long the stats cover: right after a full charge they are minutes old.
                val realtime = async { optional { BatteryUsage.batteryRealtimeMs(read(CHECKIN, ",l,bt,")) } }
                // Some builds overcount an app's CPU time, which then dominates its mAh. Read only once the time on
                // battery is known, since the check needs it.
                val counters =
                    async {
                        optional { realtime.await()?.let { cpuCheck(usage.take(top).map { u -> u.first }.toSet(), packages, it) } }
                    }
                onBatteryMs = realtime.await()
                drain.await() to counters.await().orEmpty()
            }
        return ToolResult.success(BatteryUsage.format(usage, packages, top, drained, cpu, onBatteryMs))
    }

    private suspend fun cpuCheck(
        uids: Set<Int>,
        packages: Map<Int, List<String>>,
        realtime: Long,
    ): Map<Int, BatteryUsage.CpuVerdict> {
        val counted = BatteryUsage.cpuByUid(read(CHECKIN, ",l,cpu,"))
        val cores = read(listOf("nproc"), "").trim().toIntOrNull()?.takeIf { it > 0 } ?: return emptyMap()
        // Only the listed apps' processes, which keeps the output small.
        val apps = BatteryUsage.appUids(uids, packages)
        val live =
            if (apps.isEmpty()) {
                emptyList()
            } else {
                val argv = listOf("top", "-b", "-n", "1", "-u", apps.joinToString(","), "-o", "PID,ETIME,TIME+,NAME")
                BatteryUsage.liveProcesses(read(argv, ""))
            }
        return BatteryUsage.checkCpu(uids, counted, realtime, cores, live, packages)
    }

    private suspend fun read(
        argv: List<String>,
        filter: String,
    ): String = reader.read(argv, filter, CHECK_TIMEOUT_MS).stdout

    private suspend fun <T> optional(block: suspend () -> T?): T? =
        try {
            withTimeoutOrNull(CHECK_BUDGET_MS) { block() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private companion object {
        const val DEFAULT_TOP = 10
        const val MAX_TOP = 50
        const val STATS_TIMEOUT_MS = 45_000L
        const val LIST_TIMEOUT_MS = 15_000L
        const val CHECK_TIMEOUT_MS = 10_000L
        const val CHECK_BUDGET_MS = 18_000L
        val CHARGED = listOf("dumpsys", "batterystats", "--charged")
        val CHECKIN = CHARGED + "--checkin"
    }
}

/** Reads the "Estimated power use" lines of `dumpsys batterystats`. */
internal object BatteryUsage {
    /** "UID u0a234: 45.6 fg: ..." (Android 12+) or "Uid u0a234: 45.6 ( cpu=... )" (older). */
    private val LINE = Regex("^\\s*UID (\\S+): ([0-9.]+)", RegexOption.IGNORE_CASE)
    private val APP_UID = Regex("u(\\d+)a(\\d+)")
    private val SYSTEM_UID = Regex("u(\\d+)s(\\d+)")
    private val PACKAGE = Regex("^package:(\\S+) uid:(\\d+)")

    /** "Capacity: 5000, ..., Computed drain: 125, actual drain: 125"; older versions give a range, "actual drain: 120-130". */
    private val ACTUAL_DRAIN = Regex("actual drain: ([0-9.]+)(?:-([0-9.]+))?", RegexOption.IGNORE_CASE)

    /** Estimates this far above the real drain mean the phone's accounting is off, not that apps used that much. */
    private const val IMPLAUSIBLE_RATIO = 1.5

    /** Under an hour on battery, the per-app figures cover too little use to act on. */
    const val FRESH_STATS_MS = 60 * 60 * 1000L
    private val SYSTEM_NAMES =
        mapOf(
            0 to "Kernel and root processes",
            1000 to "Android system",
            1001 to "Phone and mobile network",
            1002 to "Bluetooth",
            1010 to "Wi-Fi",
            1013 to "Media server",
            1041 to "Audio server",
            1047 to "Camera server",
        )
    private const val FIRST_APP_UID = 10_000
    private const val PER_USER = 100_000
    private const val NAMES_SHOWN = 3

    /** mAh per uid, highest first; a uid listed twice keeps its first figure. */
    fun parse(dump: String): List<Pair<Int, Double>> {
        val result = LinkedHashMap<Int, Double>()
        for (line in dump.lineSequence()) {
            val match = LINE.find(line) ?: continue
            val uid = uid(match.groupValues[1]) ?: continue
            val mah = match.groupValues[2].toDoubleOrNull() ?: continue
            result.putIfAbsent(uid, mah)
        }
        return result.toList().filter { it.second > 0 }.sortedByDescending { it.second }
    }

    /** mAh the battery really lost since the last full charge, or null when it is not reported or still zero. */
    fun actualDrain(dump: String): Double? {
        val match = ACTUAL_DRAIN.find(dump) ?: return null
        val low = match.groupValues[1].toDoubleOrNull() ?: return null
        val high = match.groupValues[2].toDoubleOrNull() ?: low
        return ((low + high) / 2).takeIf { it > 0 }
    }

    /** Why an app's CPU count, and so its mAh, cannot be trusted. Seconds are CPU seconds since the last charge. */
    sealed interface CpuVerdict {
        /** More CPU than every core running flat out for the whole time on battery. */
        data class Impossible(
            val countedS: Long,
            val maxS: Long,
        ) : CpuVerdict

        /** Far more than its running processes use at their current pace over the time on battery. */
        data class Overcounted(
            val countedS: Long,
            val paceS: Long,
        ) : CpuVerdict
    }

    /** A running process from `top -o PID,ETIME,TIME+,NAME`. */
    data class LiveProcess(
        val name: String,
        val elapsedS: Long,
        val cpuS: Double,
    )

    /** "9,10285,l,cpu,321103,604492,0": user and system CPU ms. */
    private val CPU_LINE = Regex("^9,(\\d+),l,cpu,(\\d+),(\\d+)")

    /** "9,0,l,bt,startCount,batteryRealtimeMs,..." */
    private val BT_LINE = Regex("^9,0,l,bt,[^,]*,(\\d+),")
    private val PWS_LINE = Regex("^9,0,l,pws,[^,]*,[^,]*,(\\d+(?:\\.\\d+)?),(\\d+(?:\\.\\d+)?)")

    /** "31725       06:19   0:14.25 app.pocketpilot.oss" */
    private val TOP_LINE = Regex("^\\s*\\d+\\s+((?:\\d+-)?[\\d:]+)\\s+([\\d:.]+)\\s+(\\S+)\\s*$")

    /** An overcount is only called out past this many CPU seconds and this many times the current pace. */
    private const val OVERCOUNT_MIN_S = 300L
    private const val OVERCOUNT_RATIO = 10

    /** Processes this young say too little about an app's pace. */
    private const val MIN_ELAPSED_S = 60L

    /** CPU ms per uid from the `l,cpu` lines of `dumpsys batterystats --charged --checkin`. */
    fun cpuByUid(checkin: String): Map<Int, Long> =
        checkin
            .lineSequence()
            .mapNotNull { CPU_LINE.find(it.trim()) }
            .associate { it.groupValues[1].toInt() to it.groupValues[2].toLong() + it.groupValues[3].toLong() }

    /**
     * mAh the battery really lost since the last full charge, from the checkin power summary
     * (`9,0,l,pws,capacity,computed,minDrained,maxDrained`), or null when it is missing or still zero.
     */
    fun checkinDrain(checkin: String): Double? {
        val (low, high) = (checkin.lineSequence().firstNotNullOfOrNull { PWS_LINE.find(it.trim()) } ?: return null).destructured
        return ((low.toDouble() + high.toDouble()) / 2).takeIf { it > 0 }
    }

    /** Time on battery since the last charge, from the checkin `bt` line. */
    fun batteryRealtimeMs(checkin: String): Long? =
        checkin
            .lineSequence()
            .firstNotNullOfOrNull { BT_LINE.find(it.trim()) }
            ?.groupValues
            ?.get(1)
            ?.toLongOrNull()
            ?.takeIf { it > 0 }

    fun liveProcesses(top: String): List<LiveProcess> =
        top
            .lineSequence()
            .mapNotNull { line ->
                val match = TOP_LINE.find(line) ?: return@mapNotNull null
                val elapsed = clockSeconds(match.groupValues[1]) ?: return@mapNotNull null
                val cpu = clockSeconds(match.groupValues[2]) ?: return@mapNotNull null
                LiveProcess(match.groupValues[3], elapsed.toLong(), cpu)
            }.toList()

    /**
     * Flags [uids] whose counted CPU cannot be right: above [cores] times the time on battery, or, for an app with
     * running processes, over [OVERCOUNT_RATIO] times what they would use at their current pace. The second can also
     * mean the app was busy earlier and has calmed down, so it is worded as likely rather than certain.
     */
    fun checkCpu(
        uids: Set<Int>,
        countedMs: Map<Int, Long>,
        batteryRealtimeMs: Long,
        cores: Int,
        live: List<LiveProcess>,
        packages: Map<Int, List<String>>,
    ): Map<Int, CpuVerdict> {
        val result = mutableMapOf<Int, CpuVerdict>()
        for (uid in uids) {
            val counted = (countedMs[uid] ?: continue) / 1000
            val max = batteryRealtimeMs / 1000 * cores
            if (counted > max) {
                result[uid] = CpuVerdict.Impossible(counted, max)
                continue
            }
            if (counted < OVERCOUNT_MIN_S || appUids(setOf(uid), packages).isEmpty()) continue
            val names = packages[uid].orEmpty()
            val own = live.filter { p -> p.elapsedS >= MIN_ELAPSED_S && names.any { p.name == it || p.name.startsWith("$it:") } }
            if (own.isEmpty()) continue
            val pace = own.sumOf { it.cpuS / it.elapsedS } * batteryRealtimeMs / 1000
            if (counted > pace * OVERCOUNT_RATIO) result[uid] = CpuVerdict.Overcounted(counted, pace.toLong())
        }
        return result
    }

    /** Uids among [uids] that belong to installed apps; shared system uids run processes not named after a package. */
    fun appUids(
        uids: Set<Int>,
        packages: Map<Int, List<String>>,
    ): List<Int> = uids.filter { it % PER_USER >= FIRST_APP_UID && !packages[it].isNullOrEmpty() }.sorted()

    /** "[[dd-]hh:]mm:ss[.xx]" as seconds. */
    private fun clockSeconds(text: String): Double? {
        val days = text.substringBefore('-', "0").toLongOrNull() ?: return null
        val parts = text.substringAfter('-').split(':')
        if (parts.size !in 2..3) return null
        var seconds = 0.0
        for (part in parts) seconds = seconds * 60 + (part.toDoubleOrNull() ?: return null)
        return days * 86_400 + seconds
    }

    /** `cmd package list packages -U` as uid to package names. */
    fun packagesByUid(list: String): Map<Int, List<String>> =
        list
            .lineSequence()
            .mapNotNull { PACKAGE.find(it.trim()) }
            .groupBy({ it.groupValues[2].toInt() }, { it.groupValues[1] })

    /**
     * The [top] uids by name. With [drained], the real loss since the last charge, it is said when the estimates cannot
     * be right: their sum well above the drain, or one app above all of it. Some builds overcount an app's CPU time.
     */
    fun format(
        usage: List<Pair<Int, Double>>,
        packages: Map<Int, List<String>>,
        top: Int,
        drained: Double? = null,
        cpu: Map<Int, CpuVerdict> = emptyMap(),
        onBatteryMs: Long? = null,
    ): String {
        val total = usage.sumOf { it.second }
        return buildString {
            if (drained == null) {
                append("Battery use since the last full charge, about ${whole(total)} mAh by apps and the system:")
            } else {
                append("Battery use since the last full charge: the battery drained about ${whole(drained)} mAh, ")
                append("and the estimates for apps and the system add up to about ${whole(total)} mAh:")
            }
            for ((uid, mah) in usage.take(top)) {
                append("\n").append(name(uid, packages)).append(": ")
                append("%.1f mAh (%.0f%%)".format(Locale.ROOT, mah, mah * 100 / total))
                if (drained != null && mah > drained) append(", more than the whole drain, so not plausible")
                when (val verdict = cpu[uid]) {
                    is CpuVerdict.Impossible -> {
                        append(
                            ", but Android counts ${minutes(verdict.countedS)} of CPU for it, more than all cores could " +
                                "give in the time on battery (${minutes(verdict.maxS)}), so this figure is wrong",
                        )
                    }

                    is CpuVerdict.Overcounted -> {
                        append(
                            ", but Android counts ${minutes(verdict.countedS)} of CPU for it while its running processes " +
                                "would use about ${minutes(verdict.paceS)} at their current pace, so this figure is likely overcounted",
                        )
                    }

                    null -> {}
                }
            }
            if (drained != null && total > drained * IMPLAUSIBLE_RATIO) {
                append("\nWarning: the estimates add up to %.1f times what the battery drained, ".format(Locale.ROOT, total / drained))
                append("so Android's accounting on this phone is off. Compare apps with each other, and check a suspect app ")
                append("with top or dumpsys cpuinfo before acting on its mAh.")
            }
            if (cpu.isNotEmpty()) {
                append("\nNote: some phones overcount an app's CPU time, which then makes up most of its mAh. ")
                append("Check a flagged app with top before acting on it.")
            }
            if (onBatteryMs != null && onBatteryMs < FRESH_STATS_MS) {
                append("\nNote: the stats were reset ${minutes(onBatteryMs / 1000)} ago, at the last full charge, so the per-app ")
                append("figures are unreliable this soon. Read them again after an hour or more on battery.")
            }
        }
    }

    private fun whole(value: Double): String = "%.0f".format(Locale.ROOT, value)

    private fun minutes(seconds: Long): String = if (seconds < 120) "$seconds s" else "${seconds / 60} min"

    private fun name(
        uid: Int,
        packages: Map<Int, List<String>>,
    ): String {
        val appId = uid % PER_USER
        SYSTEM_NAMES[appId]?.let { return it }
        val names = packages[uid] ?: packages[appId].orEmpty()
        return when {
            names.isEmpty() && appId < FIRST_APP_UID -> "System uid $uid"
            names.isEmpty() -> "Uninstalled or unknown app (uid $uid)"
            names.size <= NAMES_SHOWN -> names.joinToString()
            else -> names.take(NAMES_SHOWN).joinToString() + " and ${names.size - NAMES_SHOWN} more"
        }
    }

    private fun uid(text: String): Int? {
        text.toIntOrNull()?.let { return it }
        APP_UID.matchEntire(text)?.let { return it.groupValues[1].toInt() * PER_USER + FIRST_APP_UID + it.groupValues[2].toInt() }
        SYSTEM_UID.matchEntire(text)?.let { return it.groupValues[1].toInt() * PER_USER + it.groupValues[2].toInt() }
        // Isolated processes ("u0i12") are left out: the dump does not say which app each belongs to.
        return null
    }
}
