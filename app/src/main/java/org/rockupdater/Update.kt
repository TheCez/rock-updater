package org.rockupdater

import kotlinx.coroutines.delay

enum class Step(val title: String) {
    RESTART("Restart into update mode"),
    ASSETS("Send assets"),
    INSTALL("Store assets on the watch"),
    FIRMWARE("Send firmware"),
    SWITCH("Send the switch program"),
    COPY("Install from the watch's storage"),
    VERIFY("Start and check"),
}

data class Progress(
    val os: Os,
    val steps: List<Step>,
    val step: Step,
    /** Of this step; null when the watch doesn't report any. */
    val stepFraction: Float? = null,
    val overall: Float = 0f,
    val sent: Long = 0,
    val size: Long = 0,
    /** Bytes per second */
    val speed: Float? = null,
    val secondsLeft: Int? = null,
    /** The watch can't be asked to restart: the user has to do it, in the system it runs. */
    val byHand: Os? = null,
    val attempt: Int = 1,
)

/** How the firmware gets on the watch */
enum class Way {
    /** From the copy on the watch: only the small program that installs it is sent */
    COPY,
    /** Sent, packed; the watch keeps a copy and installs that */
    STORE,
    /** Sent straight into place by the watch's bootloader: older files, and if the others don't work */
    PLAIN,
}

/** [copy]: the version that the watch has a copy of */
fun wayFor(bundle: Bundle, copy: String?) = when {
    bundle.storeSize == null -> Way.PLAIN
    copy == bundle.build -> Way.COPY
    else -> Way.STORE
}

class UpdateFailed(message: String) : Exception(message)

/** The watch, as [runUpdate] needs it. */
interface Link {
    /** What the watch runs now */
    val running: Os
    /** Ask it to restart into DfuTarg. False if it can't be asked. [again]: an earlier request failed. */
    suspend fun askRestart(again: Boolean): Boolean
    /** Wait until DfuTarg is there. */
    suspend fun waitForUpdateMode(timeoutMs: Long): Boolean
    /** Send a DFU package; onProgress gets the fraction and the bytes per second. Throws on failure. */
    suspend fun send(zip: java.io.File, onProgress: (Float, Float) -> Unit)
    /** Wait for the new system after the update. */
    suspend fun waitForWatch(timeoutMs: Long): Started
    /** What the app remembers about the watch's assets when it can't ask. */
    var knownAssets: Long?
    /** What the app remembers: the version of this system that the watch has a copy of */
    var knownCopy: String?
    /** The program that installs this system from its copy */
    val switcher: java.io.File
}

/** RUNNING: with the right assets, if the system has any */
enum class Started { RUNNING, WITH_OTHER_ASSETS, BACK_IN_UPDATE_MODE, NOT_SEEN }

/** Time the steps without a transfer usually take; only used for the time left. */
private val FIXED_SECONDS = mapOf(Step.RESTART to 10, Step.INSTALL to 30, Step.VERIFY to 40)

/** How to get into DfuTarg without the app */
fun byHand(os: Os) = when (os) {
    Os.PEBBLE -> "Hold POWER for 6 seconds"
    Os.ESPRUINO -> "On the watch open Settings, Utilities, Reboot to DFU"
}

fun stepsFor(sendAssets: Boolean, way: Way) = Step.entries.filter {
    when (it) {
        Step.ASSETS, Step.INSTALL -> sendAssets
        Step.FIRMWARE -> way != Way.COPY
        Step.SWITCH -> way == Way.COPY
        Step.COPY -> way != Way.PLAIN
        else -> true
    }
}

/** The watch's own work: 30 KB/s from the copy, 20 if it has to store that first (switcher/emulate.py) */
private fun Bundle.copySeconds(steps: List<Step>) = firmwareSize / (if (Step.SWITCH in steps) 30_000f else 20_000f)

private fun Bundle.bytes(step: Step, steps: List<Step>) = when (step) {
    Step.ASSETS -> assetsSize
    Step.FIRMWARE -> storeSize.takeIf { Step.COPY in steps } ?: firmwareSize
    Step.SWITCH -> 4140L
    else -> 0L
}

/** Progress of the whole update and the time left, from the speed (bytes per second) if it is known. */
fun progressAt(bundle: Bundle, steps: List<Step>, step: Step, fraction: Float?, speed: Float?): Progress {
    val rate = speed?.takeIf { it > 100 }
    fun seconds(s: Step) = FIXED_SECONDS[s]?.toFloat() ?: if (s == Step.COPY) bundle.copySeconds(steps) else bundle.bytes(s, steps) / (rate ?: 8000f)
    val done = fraction ?: 0f
    val total = steps.sumOf { seconds(it).toDouble() }
    val past = steps.takeWhile { it != step }.sumOf { seconds(it).toDouble() } + seconds(step) * done
    return Progress(
        bundle.os, steps, step, fraction, (past / total).toFloat().coerceIn(0f, 1f),
        (bundle.bytes(step, steps) * done).toLong(), bundle.bytes(step, steps), rate,
        if (rate == null) null else (total - past).toInt().coerceAtLeast(1),
    )
}

/**
 * The whole update. Returns whether the watch was seen running with the new assets afterwards.
 * Any failure leaves the watch in DfuTarg, so running it again continues.
 */
suspend fun runUpdate(
    link: Link, bundle: Bundle, assetsWanted: Boolean, lastSpeed: Float?, report: (Progress) -> Unit,
): Boolean {
    val sendAssets = assetsWanted && bundle.assetsCrc != null
    var way = wayFor(bundle, link.knownCopy)
    var steps = stepsFor(sendAssets, way)
    var speed = lastSpeed
    var overall = 0f
    fun at(step: Step, fraction: Float? = null, attempt: Int = 1, byHand: Os? = null) {
        val p = progressAt(bundle, steps, step, fraction, speed)
        overall = maxOf(overall, p.overall) // a better speed estimate must not move the bar backwards
        report(p.copy(overall = overall, attempt = attempt, byHand = byHand))
    }

    suspend fun send(step: Step, zip: java.io.File) {
        for (attempt in 1..3) {
            at(step, 0f, attempt)
            try {
                link.send(zip) { fraction, rate ->
                    if (rate > 100) speed = rate
                    at(step, fraction, attempt)
                }
                return
            } catch (e: UpdateFailed) {
                if (attempt == 3) throw e
                delay(2000)
                if (!link.waitForUpdateMode(30_000)) throw e
            }
        }
    }

    at(Step.RESTART)
    if (!link.waitForUpdateMode(1500)) {
        // The connection may drop just then, or Android's list of the watch's services may be out of date
        val asked = (1..3).any { link.askRestart(again = it > 1) || link.waitForUpdateMode(4000) }
        if (!asked) at(Step.RESTART, byHand = link.running)
        if (!link.waitForUpdateMode(if (asked) 45_000 else 180_000)) {
            throw UpdateFailed(
                if (asked) "The watch didn't enter update mode. ${byHand(link.running)}, then try again."
                else "The watch wasn't found in update mode. ${byHand(link.running)}, then try again.",
            )
        }
    }
    if (sendAssets) {
        link.knownAssets = null
        send(Step.ASSETS, bundle.assets)
        at(Step.INSTALL)
        delay(4000) // the installer starts; it returns to DfuTarg only once everything is stored and checked
        if (!link.waitForUpdateMode(120_000)) {
            throw UpdateFailed("The watch couldn't store the assets. If its screen is red, press POWER, then try again.")
        }
        link.knownAssets = bundle.assetsCrc
    }
    suspend fun install(): Started {
        when (way) {
            Way.COPY -> send(Step.SWITCH, link.switcher)
            Way.STORE -> {
                link.knownCopy = null
                send(Step.FIRMWARE, bundle.store)
                // Now, not once the watch is seen: PebbleOS may reconnect late. Without a good copy, the switch
                // program comes back to DfuTarg and the firmware is sent again.
                link.knownCopy = bundle.build
            }
            Way.PLAIN -> send(Step.FIRMWARE, bundle.firmware)
        }
        if (way != Way.PLAIN) {
            at(Step.COPY)
            delay(4000) // the program starts; it returns to DfuTarg only if it can't install
            if (link.waitForUpdateMode((bundle.copySeconds(steps) * 1000).toLong())) return Started.BACK_IN_UPDATE_MODE
        }
        at(Step.VERIFY)
        if (way == Way.PLAIN) delay(8000) // it is still in DfuTarg for a moment
        return link.waitForWatch(120_000)
    }

    var started = install()
    while (started == Started.BACK_IN_UPDATE_MODE && way != Way.PLAIN) {
        // No (good) copy, or this watch's bootloader doesn't allow it. Then the longer way.
        link.knownCopy = null
        way = if (way == Way.COPY) Way.STORE else Way.PLAIN
        steps = stepsFor(sendAssets, way)
        overall = 0f
        started = install()
    }
    return when (started) {
        Started.RUNNING -> true
        Started.NOT_SEEN -> false
        Started.BACK_IN_UPDATE_MODE, Started.WITH_OTHER_ASSETS -> {
            if (bundle.assetsCrc == null) throw UpdateFailed("${bundle.os.title} didn't start properly. Try again.")
            link.knownAssets = null // send them again next time
            throw UpdateFailed("${bundle.os.title} didn't start properly. Try again: the assets will be sent again too.")
        }
    }
}
