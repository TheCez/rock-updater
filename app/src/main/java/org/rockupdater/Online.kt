package org.rockupdater

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

private const val REPO = "TheCez/rock-releases"
private const val MAX_DOWNLOAD = 64L shl 20

/** What a tag starts with; null is this app */
private fun prefix(os: Os?) = when (os) { Os.PEBBLE -> "pebbleos-"; Os.ESPRUINO -> "espruino-"; null -> "app-" }
private fun fileName(os: Os?) = when (os) { Os.PEBBLE -> "rock_pebbleos_update.zip"; Os.ESPRUINO -> "rock_espruino_update.zip"; null -> "RockUpdater.apk" }

/** One download of the releases repository. [version] is the build, as the watch and the update file name it. */
data class Release(val os: Os?, val version: String, val beta: Boolean, val url: String, val size: Long, val sha256: String)

/** [latest]: tried on a watch. [beta]: newer than that, and not tried yet; once it is released, it's the latest and no beta any more. */
data class Offers(val latest: Release? = null, val beta: Release? = null) {
    /** What to offer, by the choice between "Latest" and "Beta" */
    fun shown(betas: Boolean) = listOfNotNull(latest, beta.takeIf { betas })
}

private val OURS = Regex("v?(\\d+(?:[v.]\\d+)*)-(\\d{3,5})")

/** "2v29.655-001" is upstream's version 2, 29, 655 and our maintenance 1; the app's "2.10" has no second part. null: a build from before these numbers. */
private fun parts(version: String): Pair<List<Int>, Int>? {
    val (base, ours) = OURS.matchEntire(version)?.destructured ?: if (version.matches(Regex("\\d+(\\.\\d+)*"))) Regex("(.*)()").matchEntire(version)!!.destructured else return null
    return base.split('v', '.').map { it.toIntOrNull() ?: 0 } to (ours.toIntOrNull() ?: 0)
}

/** Upstream's version counts first, then ours. Anything numbered is newer than a build from before the numbers. */
fun newer(a: String, b: String?): Boolean {
    val (x, m) = parts(a) ?: return false
    val (y, n) = b?.let(::parts) ?: return true
    for (i in 0 until maxOf(x.size, y.size)) x.getOrElse(i) { -1 }.compareTo(y.getOrElse(i) { -1 }).let { if (it != 0) return it > 0 }
    return m > n
}

/** Reads GitHub's list of releases. Anything that isn't exactly as expected is left out. */
fun readReleases(json: String): Map<Os?, Offers> {
    val list = JSONArray(json)
    val found = (0 until list.length()).map(list::getJSONObject).filter { !it.optBoolean("draft") }.mapNotNull { release(it) }.filter { parts(it.version) != null }
    return (Os.entries + null).associateWith { os ->
        val best = { beta: Boolean -> found.filter { it.os == os && it.beta == beta }.reduceOrNull { a, b -> if (newer(b.version, a.version)) b else a } }
        val latest = best(false)
        Offers(latest, best(true)?.takeIf { newer(it.version, latest?.version) })
    }
}

private fun release(r: JSONObject): Release? {
    val tag = r.getString("tag_name")
    val os = (Os.entries + null).firstOrNull { tag.startsWith(prefix(it)) } ?: if (tag.startsWith(prefix(null))) null else return null
    val assets = r.getJSONArray("assets")
    val file = (0 until assets.length()).map(assets::getJSONObject).firstOrNull { it.getString("name") == fileName(os) } ?: return null
    val sha = file.optString("digest").removePrefix("sha256:").takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return null
    val url = file.getString("browser_download_url").takeIf { it.startsWith("https://github.com/$REPO/releases/download/") } ?: return null
    return Release(os, tag.removePrefix(prefix(os)), r.getBoolean("prerelease"), url, file.getLong("size"), sha)
}

private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
    connectTimeout = 15_000; readTimeout = 30_000
    setRequestProperty("User-Agent", "RockUpdater")
}

fun fetchReleases(): Map<Os?, Offers> =
    readReleases(open("https://api.github.com/repos/$REPO/releases?per_page=100").run { try { inputStream.reader().readText() } finally { disconnect() } })

/** Downloads into [to] and checks size and SHA-256; a bad file isn't kept. */
fun download(release: Release, to: File, onProgress: (Float) -> Unit): File {
    val hash = MessageDigest.getInstance("SHA-256")
    var done = 0L
    try {
        if (release.size !in 1..MAX_DOWNLOAD) throw BadBundle("This download has an impossible size.")
        val connection = open(release.url)
        try {
            connection.inputStream.use { input ->
                to.outputStream().use { out ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        done += n
                        if (done > release.size) break
                        hash.update(buffer, 0, n); out.write(buffer, 0, n)
                        onProgress(done.toFloat() / release.size)
                    }
                }
            }
        } finally { connection.disconnect() }
        if (done != release.size || hash.digest().joinToString("") { "%02x".format(it) } != release.sha256)
            throw BadBundle("The download is damaged. Try again.")
        return to
    } catch (e: Exception) {
        to.delete()
        throw e as? BadBundle ?: BadBundle("The download stopped. Check the internet connection and try again.")
    }
}

/** Hands a new version of this app to Android, which asks the user, and only takes it with the same signature. */
fun installApp(context: Context, apk: File, onProblem: (String) -> Unit) {
    val installer = context.packageManager.packageInstaller
    val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(context.packageName) })
    val action = "${context.packageName}.INSTALLED"
    val app = context.applicationContext
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION") val ask = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (ask != null) context.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return
                }
                PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> {}
                PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                    onProblem("Android refused it: it's signed with another key. Uninstall this app, then install the new one from GitHub.")
                else -> onProblem("Android couldn't install the new version.")
            }
            app.unregisterReceiver(this)
        }
    }
    if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
    else @Suppress("UnspecifiedRegisterReceiverFlag") app.registerReceiver(receiver, IntentFilter(action))
    installer.openSession(id).use { session ->
        session.openWrite("app", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; session.fsync(out) }
        session.commit(PendingIntent.getBroadcast(app, id, Intent(action).setPackage(app.packageName), PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT).intentSender)
    }
}

fun appVersion(context: Context): String = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"

/** Once a day: tells about each new version once. */
class DailyCheck : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread {
            val ok = try { notifyNew(); true } catch (e: Exception) { false }
            jobFinished(params, !ok)
        }
        return true
    }
    override fun onStopJob(params: JobParameters) = true

    private fun notifyNew() {
        val prefs = getSharedPreferences("releases", MODE_PRIVATE)
        val told = prefs.getStringSet("told", emptySet())!!
        val news = fetchReleases().flatMap { (os, offers) ->
            val mine = if (os == null) appVersion(this) else savedBundle(filesDir, os)?.build
            offers.shown(Memory(this).betas).filter { mine != null && newer(it.version, mine) }
        }.filter { it.url !in told }
        if (news.isEmpty()) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("new", "New versions", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(
            3, android.app.Notification.Builder(this, "new").setSmallIcon(R.drawable.ic_watch).setAutoCancel(true)
                .setContentTitle(if (news.all { it.beta }) "New beta to try" else "New version")
                .setContentText(news.joinToString { "${it.os?.title ?: "Rock Updater"} ${version(it.version)}" })
                .setContentIntent(PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build(),
        )
        prefs.edit().putStringSet("told", told + news.map { it.url }).apply()
    }

    companion object {
        fun plan(context: Context) {
            val jobs = context.getSystemService(JobScheduler::class.java)
            if (jobs.getPendingJob(1) == null) jobs.schedule(
                JobInfo.Builder(1, ComponentName(context, DailyCheck::class.java)).setPeriodic(24 * 3600_000L)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build(),
            )
        }
    }
}
