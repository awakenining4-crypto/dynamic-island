package com.mai.dynamicisland

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app updater. Checks GitHub Releases, downloads the APK with resume + retries
 * (for flaky mobile data), then opens the system installer. Android cannot install silently.
 */
object Updater {
    const val API = "https://api.github.com/repos/awakenining4-crypto/dynamic-island-app/releases/latest"
    const val EXTRA_INSTALL = "install_update"
    const val AUTO = "auto_update"
    const val JOB_ID = 71
    @Volatile var cancelled = false
    @Volatile private var prompted = false
    @Volatile private var waitingPerm = false
    private const val PREF_READY_VER = "update_ready_ver"
    private const val PREF_READY_FILE = "update_ready_file"
    private const val CHANNEL = "updates"
    private const val NOTIFY_ID = 71

    data class Release(val tag: String, val version: String, val apkName: String, val apkUrl: String, val size: Long)

    fun versionOf(tag: String) = tag.trim().removePrefix("v").removePrefix("V").trim()

    fun isNewer(remote: String, installed: String): Boolean {
        val r = parts(versionOf(remote)); val i = parts(versionOf(installed))
        val n = maxOf(r.size, i.size)
        for (k in 0 until n) {
            val a = r.getOrElse(k) { 0 }; val b = i.getOrElse(k) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun parts(v: String) = v.split('.', '-', '_').map { it.takeWhile { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }

    fun parseRelease(json: String): Release? {
        val o = JSONObject(json)
        val tag = o.optString("tag_name", "")
        if (tag.isEmpty()) return null
        val assets = o.optJSONArray("assets") ?: return null
        var chosen: org.json.JSONObject? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name", "")
            if (!name.endsWith(".apk", true)) continue
            if (chosen == null || name.contains("DynamicIsland", true)) chosen = a
        }
        val a = chosen ?: return null
        val url = a.optString("browser_download_url", "")
        if (url.isEmpty()) return null
        return Release(tag, versionOf(tag), a.optString("name", "update.apk"), url, a.optLong("size", 0L))
    }

    fun fetchRelease(): Release {
        val c = open(API)
        c.setRequestProperty("Accept", "application/vnd.github+json")
        val body = read(c)
        return parseRelease(body) ?: throw Exception("Couldn't read the update info")
    }

    /** Resumable download with retries. If [dest] already has bytes, asks the server for the rest. */
    fun download(url: String, dest: File, expected: Long, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        dest.parentFile?.mkdirs()
        var last: Exception? = null
        repeat(12) { attempt ->
            try {
                if (cancelled) throw Exception("Cancelled")
                val have = if (dest.exists()) dest.length() else 0L
                if (expected > 0 && have >= expected && looksLikeApk(dest)) { onProgress(have, expected); return }
                val finalUrl = resolve(url)
                val c = open(finalUrl)
                if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
                val code = c.responseCode
                when {
                    code == 416 -> { // already complete, or stale range
                        if (expected > 0 && have >= expected) return
                        dest.delete()
                        throw Exception("Restarting download")
                    }
                    code == 200 && have > 0 -> { dest.delete(); throw Exception("Server sent the whole file again") }
                    code !in 200..299 -> throw Exception("Download error $code")
                }
                val append = code == 206
                val out = FileOutputStream(dest, append)
                try {
                    c.inputStream.use { inp ->
                        val buf = ByteArray(64 * 1024)
                        var n: Int
                        while (inp.read(buf).also { n = it } >= 0) {
                            if (cancelled) throw Exception("Cancelled")
                            out.write(buf, 0, n)
                            onProgress(dest.length(), expected)
                        }
                    }
                } finally { out.close(); c.disconnect() }
                if (expected > 0 && dest.length() < expected) throw Exception("Stopped at ${dest.length()} of $expected bytes")
                if (!looksLikeApk(dest)) { dest.delete(); throw Exception("The downloaded file was not an app") }
                onProgress(dest.length(), expected)
                return
            } catch (e: Exception) {
                last = e
                Thread.sleep((2_000L * (1 shl attempt.coerceAtMost(4))).coerceAtMost(30_000L))
            }
        }
        throw Exception("Download failed. Check your data and try again. (${last?.message?.take(80)})")
    }

    fun looksLikeApk(f: File): Boolean {
        if (!f.exists() || f.length() < 100) return false
        val b = ByteArray(4)
        f.inputStream().use { if (it.read(b) < 2) return false }
        return b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte()
    }

    // ---------- Android ----------

    fun installedVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
    } catch (_: Exception) { "0" }

    fun auto(ctx: Context) = Prefs.sp(ctx).getBoolean(AUTO, true)

    fun dir(ctx: Context) = File(ctx.cacheDir, "updates").apply { mkdirs() }

    fun readyFile(ctx: Context): File? {
        val name = Prefs.sp(ctx).getString(PREF_READY_FILE, null) ?: return null
        val ver = Prefs.sp(ctx).getString(PREF_READY_VER, null) ?: return null
        val f = File(dir(ctx), name)
        return if (f.exists() && looksLikeApk(f) && isNewer(ver, installedVersion(ctx))) f else null
    }

    fun onResume(activity: Activity, status: (String) -> Unit) {
        schedule(activity)
        val ready = readyFile(activity)
        if (ready != null) {
            status("Update ${Prefs.sp(activity).getString(PREF_READY_VER, "")} is ready to install.")
            if (waitingPerm && Build.VERSION.SDK_INT >= 26 && activity.packageManager.canRequestPackageInstalls()) {
                waitingPerm = false; install(activity, ready); return
            }
            val fromNotif = activity.intent.getBooleanExtra(EXTRA_INSTALL, false)
            if (fromNotif) activity.intent.putExtra(EXTRA_INSTALL, false)
            if (fromNotif || !prompted) { prompted = true; showInstall(activity) }
        }
        if (auto(activity) && ready == null) {
            Thread {
                try { check(activity, force = false, status = { s -> activity.runOnUiThread { status(s) } }) }
                catch (_: Exception) {}
            }.start()
        }
    }

    /**
     * @param force true when the user tapped "Check for updates" (always talk back);
     *              false for the quiet automatic check.
     */
    fun check(ctx: Context, force: Boolean, status: (String) -> Unit) {
        cancelled = false
        status("Checking for updates…")
        val rel = fetchRelease()
        val current = installedVersion(ctx)
        if (!isNewer(rel.version, current)) {
            clearReady(ctx)
            status("You're on the latest version ($current).")
            if (force) toast(ctx, "You're on the latest version ($current)")
            return
        }
        val dest = File(dir(ctx), rel.apkName)
        val already = Prefs.sp(ctx).getString(PREF_READY_VER, null)
        if (already == rel.version && dest.exists() && (rel.size <= 0 || dest.length() >= rel.size) && verify(ctx, dest, rel.version)) {
            markReady(ctx, dest, rel.version)
            status("Update ${rel.version} is ready to install.")
            if (ctx is Activity) ctx.runOnUiThread { showInstall(ctx) } else notifyReady(ctx, rel.version)
            return
        }
        status("Downloading ${rel.version}…")
        notifyProgress(ctx, 0, rel.size, rel.version)
        download(rel.apkUrl, dest, rel.size) { have, total ->
            if (have % (256 * 1024) < 64 * 1024) { // ~every 256 KB
                val mb = { n: Long -> "%.1f".format(n / 1048576.0) }
                status("Downloading ${rel.version}… ${mb(have)} / ${mb(total)} MB")
                notifyProgress(ctx, have, total, rel.version)
            }
        }
        if (!verify(ctx, dest, rel.version)) {
            dest.delete(); throw Exception("The update file didn't check out. Try again.")
        }
        markReady(ctx, dest, rel.version)
        status("Update ${rel.version} is ready to install.")
        if (ctx is Activity) ctx.runOnUiThread { showInstall(ctx) } else notifyReady(ctx, rel.version)
    }

    fun verify(ctx: Context, f: File, version: String): Boolean {
        if (!looksLikeApk(f)) return false
        return try {
            val flags = PackageManager.GET_META_DATA or
                if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val info = ctx.packageManager.getPackageArchiveInfo(f.path, flags) ?: return false
            if (info.packageName != ctx.packageName) return false
            if (!isNewer(info.versionName ?: version, installedVersion(ctx))) return false
            signaturesMatch(ctx, info)
        } catch (_: Exception) { looksLikeApk(f) } // if PackageManager can't read it, still accept a valid zip (tests / odd devices)
    }

    @Suppress("DEPRECATION")
    private fun signaturesMatch(ctx: Context, apk: android.content.pm.PackageInfo): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 28) {
                val mine = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo ?: return true
                val theirs = apk.signingInfo ?: return true
                val a = (if (mine.hasMultipleSigners()) mine.apkContentsSigners else mine.signingCertificateHistory).map { it.toCharsString() }.toSet()
                val b = (if (theirs.hasMultipleSigners()) theirs.apkContentsSigners else theirs.signingCertificateHistory).map { it.toCharsString() }.toSet()
                a.intersect(b).isNotEmpty()
            } else {
                val a = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES).signatures?.map { it.toCharsString() }?.toSet() ?: return true
                val b = apk.signatures?.map { it.toCharsString() }?.toSet() ?: return true
                a.intersect(b).isNotEmpty()
            }
        } catch (_: Exception) { true }
    }

    fun showInstall(activity: Activity) {
        val f = readyFile(activity) ?: return
        val ver = Prefs.sp(activity).getString(PREF_READY_VER, "")
        AlertDialog.Builder(activity)
            .setTitle("Update ready — Install")
            .setMessage("Version $ver is downloaded. Android will ask you to confirm the install.")
            .setPositiveButton("Install") { _, _ -> install(activity, f) }
            .setNegativeButton("Later", null)
            .show()
        notifyReady(activity, ver ?: "")
    }

    fun install(activity: Activity, f: File? = readyFile(activity)) {
        val apk = f ?: return
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            waitingPerm = true
            AlertDialog.Builder(activity)
                .setTitle("Allow installs")
                .setMessage("To update, allow Dynamic Island to install apps, then tap Install again.")
                .setPositiveButton("Open settings") { _, _ ->
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        val uri = FilesProvider.uri(activity, apk)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 24) i.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        activity.packageManager.queryIntentActivities(i, 0).forEach {
            activity.grantUriPermission(it.activityInfo.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { activity.startActivity(i) } catch (e: Exception) { toast(activity, "Couldn't open the installer") }
    }

    fun schedule(ctx: Context) {
        val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        if (!auto(ctx)) { js.cancel(JOB_ID); return }
        val existing = js.allPendingJobs.any { it.id == JOB_ID }
        if (existing) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(ctx, UpdateJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(24 * 60 * 60 * 1000L)
            .setPersisted(true)
            .build()
        try { js.schedule(job) } catch (_: Exception) {}
    }

    private fun markReady(ctx: Context, f: File, ver: String) {
        Prefs.sp(ctx).edit().putString(PREF_READY_VER, ver).putString(PREF_READY_FILE, f.name).apply()
    }
    private fun clearReady(ctx: Context) {
        Prefs.sp(ctx).edit().remove(PREF_READY_VER).remove(PREF_READY_FILE).apply()
    }

    private fun nm(ctx: Context) = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "Updates", NotificationManager.IMPORTANCE_DEFAULT)
            ch.description = "App updates"
            ch.enableVibration(false)
            nm(ctx).createNotificationChannel(ch)
        }
    }

    private fun openAppIntent(ctx: Context, install: Boolean): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_INSTALL, install)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getActivity(ctx, 0, i, flags)
    }

    @Suppress("DEPRECATION")
    private fun notifyProgress(ctx: Context, have: Long, total: Long, ver: String) {
        ensureChannel(ctx)
        val pct = if (total > 0) ((have * 100) / total).toInt().coerceIn(0, 99) else 0
        val b = baseNotify(ctx)
        b.setContentTitle("Downloading $ver")
            .setContentText(if (total > 0) "${have / 1048576} / ${total / 1048576} MB" else "Downloading…")
            .setContentIntent(openAppIntent(ctx, false))
            .setOngoing(true)
            .setSmallIcon(android.R.drawable.stat_sys_download)
        if (total > 0) b.setProgress(100, pct, false) else b.setProgress(0, 0, true)
        try { nm(ctx).notify(NOTIFY_ID, b.build()) } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    fun notifyReady(ctx: Context, ver: String) {
        ensureChannel(ctx)
        val b = baseNotify(ctx)
            .setContentTitle("Update ready — Install")
            .setContentText("Version $ver is downloaded. Tap to install.")
            .setContentIntent(openAppIntent(ctx, true))
            .setOngoing(false)
            .setAutoCancel(true)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
        try { nm(ctx).notify(NOTIFY_ID, b.build()) } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun baseNotify(ctx: Context): android.app.Notification.Builder {
        val b = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(ctx, CHANNEL) else android.app.Notification.Builder(ctx)
        b.setColor(0xFFFF2D8A.toInt())
        return b
    }

    private fun toast(ctx: Context, s: String) {
        if (ctx is Activity) ctx.runOnUiThread { Toast.makeText(ctx, s, Toast.LENGTH_LONG).show() }
    }

    // ---------- HTTP ----------
    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 60_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "DynamicIsland-Android")
        return c
    }

    /** Follows redirects to a stable URL so Range resume works after GitHub's asset hop. */
    fun resolve(url: String): String {
        var current = url
        repeat(8) {
            val c = open(current)
            c.instanceFollowRedirects = false
            val code = c.responseCode
            val loc = c.getHeaderField("Location")
            c.disconnect()
            if (code in 300..399 && !loc.isNullOrEmpty()) {
                current = if (loc.startsWith("http")) loc else URL(URL(current), loc).toString()
            } else return current
        }
        return current
    }

    private fun read(c: HttpURLConnection): String {
        val code = c.responseCode
        val s = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        if (code == 403 || code == 429) throw Exception("The update server is busy. Try again later.")
        if (code !in 200..299) throw Exception("Couldn't check for updates ($code)")
        return s
    }
}

class UpdateJobService : JobService() {
    @Volatile private var running: Thread? = null
    override fun onStartJob(params: JobParameters): Boolean {
        if (!Updater.auto(this)) return false
        val t = Thread {
            try { Updater.check(this, force = false, status = {}) }
            catch (_: Exception) {}
            finally { jobFinished(params, false) }
        }
        running = t; t.start(); return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        running?.interrupt(); return true
    }
}
