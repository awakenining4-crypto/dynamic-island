package com.mai.dynamicisland

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Multi-copy App Cloner engine.
 * Supports single APKs and split APKs, streaming zip rewrite with proper alignment
 * (resources.arsc STORED + 4-byte aligned; uncompressed .so STORED + 16384-byte aligned),
 * and on-device v1 + v2 + v3 APK signing via apksig.
 */
object ApkCloner {
    const val ACTION_INSTALL_RESULT = "com.mai.dynamicisland.CLONE_INSTALL_RESULT"
    const val EXTRA_CLONE_PKG = "clone_pkg"
    const val EXTRA_CLONE_LABEL = "clone_label"
    const val EXTRA_ORIG_PKG = "orig_pkg"

    private const val PREF_CLONES = "cloner_registry"
    private const val BUFFER_SIZE = 64 * 1024

    class CancelledException : Exception("Cancelled")

    data class CloneResult(val clonePkg: String, val cloneLabel: String, val apkFiles: List<File>)

    /** Builds a valid Android package name for clone copy #2, #3, #4, ... */
    fun clonePackageName(origPkg: String, cloneNum: Int): String {
        require(cloneNum >= 2) { "cloneNum must be >= 2" }
        val suffix = ".cl$cloneNum"
        val clean = origPkg.trim()
        if (clean.length + suffix.length <= 128) return clean + suffix
        // Truncate safely on segment boundary if extremely long
        val maxBase = 128 - suffix.length
        val cut = clean.take(maxBase).trimEnd('.').ifEmpty { "com.clone.app" }
        return cut + suffix
    }

    /** Finds the lowest free clone number >= 2 not already installed on the phone. */
    fun nextFreeCloneNumber(origPkg: String, installedPackages: Set<String>): Int {
        var n = 2
        while (clonePackageName(origPkg, n) in installedPackages) n++
        return n
    }

    /** Counts how many clones of [origPkg] are currently installed. */
    fun countClonesOf(origPkg: String, installedPackages: Set<String>): Int {
        val prefix = "$origPkg.cl"
        return installedPackages.count { pkg ->
            pkg.startsWith(prefix) && pkg.substring(prefix.length).all { it.isDigit() } && pkg.length > prefix.length
        }
    }

    /** Returns true if [pkg] looks like a clone created by this app. */
    fun isClonePackage(pkg: String): Boolean {
        val idx = pkg.lastIndexOf(".cl")
        if (idx <= 0 || idx + 3 >= pkg.length) return false
        val num = pkg.substring(idx + 3)
        return num.all { it.isDigit() } && (num.toIntOrNull() ?: 0) >= 2
    }

    /**
     * Clones a single APK file (base or split): rewrites AndroidManifest.xml, strips old
     * signatures, aligns STORED entries (resources.arsc -> 4B, .so -> 16KB), and signs v1+v2+v3.
     */
    fun cloneApkFile(
        inputApk: File,
        outputApk: File,
        origPkg: String,
        clonePkg: String,
        cloneNum: Int,
        cloneLabel: String?,
        isSplit: Boolean,
        signer: LocalSigner.SigningIdentity,
        cancelled: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ) {
        val unsignedFile = File(outputApk.parentFile, outputApk.name + ".unsigned.tmp")
        try {
            rewriteAndAlignApk(
                inputApk = inputApk,
                unsignedOut = unsignedFile,
                origPkg = origPkg,
                clonePkg = clonePkg,
                cloneNum = cloneNum,
                cloneLabel = cloneLabel,
                isSplit = isSplit,
                cancelled = cancelled,
                onProgress = onProgress
            )
            if (cancelled()) throw CancelledException()
            onProgress("Signing ${outputApk.name}…")
            LocalSigner.signApk(unsignedFile, outputApk, signer)
        } finally {
            unsignedFile.delete()
        }
    }

    private fun isOldSignatureEntry(name: String): Boolean {
        if (!name.startsWith("META-INF/")) return false
        val rel = name.substring("META-INF/".length)
        if (rel.contains('/')) return false
        val up = rel.uppercase()
        return up == "MANIFEST.MF" ||
            up.endsWith(".SF") ||
            up.endsWith(".RSA") ||
            up.endsWith(".DSA") ||
            up.endsWith(".EC") ||
            up.startsWith("SIG-")
    }

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count: Long = 0L; private set
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
    }

    private fun rewriteAndAlignApk(
        inputApk: File,
        unsignedOut: File,
        origPkg: String,
        clonePkg: String,
        cloneNum: Int,
        cloneLabel: String?,
        isSplit: Boolean,
        cancelled: () -> Boolean,
        onProgress: (String) -> Unit
    ) {
        val buf = ByteArray(BUFFER_SIZE)
        ZipFile(inputApk).use { zf ->
            CountingOutputStream(BufferedOutputStream(FileOutputStream(unsignedOut), BUFFER_SIZE)).use { cos ->
                ZipOutputStream(cos).use { zos ->
                    val entries = zf.entries()
                    var idx = 0
                    while (entries.hasMoreElements()) {
                        if (cancelled()) throw CancelledException()
                        val entry = entries.nextElement()
                        val name = entry.name
                        if (isOldSignatureEntry(name)) continue
                        idx++
                        if (idx % 120 == 0) onProgress("Packing files ($idx)…")

                        if (name == "AndroidManifest.xml") {
                            val raw = zf.getInputStream(entry).use { it.readBytes() }
                            val rewritten = if (isSplit) {
                                AxmlEditor.rewriteSplitManifest(raw, origPkg, clonePkg, cloneNum)
                            } else {
                                AxmlEditor.rewriteBaseManifest(raw, origPkg, clonePkg, cloneNum, cloneLabel ?: origPkg)
                            }
                            val newEntry = ZipEntry(name).apply {
                                method = ZipEntry.DEFLATED
                                time = entry.time
                            }
                            zos.putNextEntry(newEntry)
                            zos.write(rewritten)
                            zos.closeEntry()
                            continue
                        }

                        val isResourcesArsc = name == "resources.arsc"
                        val isSo = name.endsWith(".so", ignoreCase = true)
                        val mustStore = isResourcesArsc || (entry.method == ZipEntry.STORED)

                        if (mustStore && !entry.isDirectory) {
                            val align = if (isSo) 16384 else 4
                            val size: Long
                            val crcValue: Long
                            if (entry.method == ZipEntry.STORED && entry.size >= 0 && entry.crc >= 0) {
                                size = entry.size
                                crcValue = entry.crc
                            } else {
                                // Compute CRC & uncompressed size by streaming (e.g. if resources.arsc was deflated)
                                val crc = CRC32()
                                var total = 0L
                                zf.getInputStream(entry).use { inp ->
                                    while (true) {
                                        val r = inp.read(buf)
                                        if (r <= 0) break
                                        crc.update(buf, 0, r)
                                        total += r
                                    }
                                }
                                size = total
                                crcValue = crc.value
                            }

                            zos.flush()
                            val nameLen = name.toByteArray(StandardCharsets.UTF_8).size
                            val dataOffsetWithoutExtra = cos.count + 30L + nameLen
                            val rem = (dataOffsetWithoutExtra % align).toInt()
                            val pad = if (rem == 0) 0 else align - rem

                            val newEntry = ZipEntry(name).apply {
                                method = ZipEntry.STORED
                                this.size = size
                                compressedSize = size
                                crc = crcValue
                                time = entry.time
                                if (pad > 0) extra = ByteArray(pad)
                            }
                            zos.putNextEntry(newEntry)
                            zf.getInputStream(entry).use { inp ->
                                while (true) {
                                    if (cancelled()) throw CancelledException()
                                    val r = inp.read(buf)
                                    if (r <= 0) break
                                    zos.write(buf, 0, r)
                                }
                            }
                            zos.closeEntry()
                        } else {
                            val newEntry = ZipEntry(name).apply {
                                method = if (entry.isDirectory) ZipEntry.STORED else ZipEntry.DEFLATED
                                time = entry.time
                                if (entry.isDirectory) {
                                    size = 0
                                    compressedSize = 0
                                    crc = 0
                                }
                            }
                            zos.putNextEntry(newEntry)
                            if (!entry.isDirectory) {
                                zf.getInputStream(entry).use { inp ->
                                    while (true) {
                                        if (cancelled()) throw CancelledException()
                                        val r = inp.read(buf)
                                        if (r <= 0) break
                                        zos.write(buf, 0, r)
                                    }
                                }
                            }
                            zos.closeEntry()
                        }
                    }
                }
            }
        }
    }

    /**
     * Clones base APK + all split APKs of [appInfo] into cacheDir/cloner_work and returns signed APKs.
     */
    fun cloneInstalledApp(
        ctx: Context,
        appInfo: ApplicationInfo,
        cloneNum: Int,
        cloneLabel: String,
        cancelled: () -> Boolean,
        onProgress: (String) -> Unit
    ): CloneResult {
        val origPkg = appInfo.packageName
        val clonePkg = clonePackageName(origPkg, cloneNum)
        val workDir = File(ctx.cacheDir, "cloner_work").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }
        onProgress("Preparing signing key…")
        val signer = LocalSigner.getOrCreateIdentity(File(ctx.filesDir, "cloner_keys"))

        val baseIn = File(appInfo.publicSourceDir)
        val splitsIn = (appInfo.splitPublicSourceDirs ?: emptyArray()).map { File(it) }.filter { it.exists() }
        val outFiles = ArrayList<File>(1 + splitsIn.size)

        onProgress("Cloning base APK (1/${1 + splitsIn.size})…")
        val baseOut = File(workDir, "base.apk")
        cloneApkFile(
            inputApk = baseIn,
            outputApk = baseOut,
            origPkg = origPkg,
            clonePkg = clonePkg,
            cloneNum = cloneNum,
            cloneLabel = cloneLabel,
            isSplit = false,
            signer = signer,
            cancelled = cancelled,
            onProgress = onProgress
        )
        outFiles.add(baseOut)

        splitsIn.forEachIndexed { i, splitFile ->
            if (cancelled()) throw CancelledException()
            onProgress("Cloning split ${i + 1}/${splitsIn.size}…")
            val splitOut = File(workDir, "split_${i}_${splitFile.name}")
            cloneApkFile(
                inputApk = splitFile,
                outputApk = splitOut,
                origPkg = origPkg,
                clonePkg = clonePkg,
                cloneNum = cloneNum,
                cloneLabel = null,
                isSplit = true,
                signer = signer,
                cancelled = cancelled,
                onProgress = onProgress
            )
            outFiles.add(splitOut)
        }

        return CloneResult(clonePkg, cloneLabel, outFiles)
    }

    /**
     * Installs single or multi-APK (base + splits) via PackageInstaller.Session.
     */
    fun installApks(ctx: Context, origPkg: String, result: CloneResult) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(result.clonePkg)
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        val buf = ByteArray(BUFFER_SIZE)
        try {
            result.apkFiles.forEachIndexed { i, apk ->
                session.openWrite("apk_$i.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { inp ->
                        while (true) {
                            val r = inp.read(buf)
                            if (r <= 0) break
                            out.write(buf, 0, r)
                        }
                    }
                    session.fsync(out)
                }
            }
            val intent = Intent(ctx, CloneInstallReceiver::class.java).apply {
                action = ACTION_INSTALL_RESULT
                putExtra(EXTRA_CLONE_PKG, result.clonePkg)
                putExtra(EXTRA_CLONE_LABEL, result.cloneLabel)
                putExtra(EXTRA_ORIG_PKG, origPkg)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(ctx, sessionId, intent, flags)
            session.commit(pi.intentSender)
        } catch (e: Exception) {
            try { session.abandon() } catch (_: Exception) {}
            throw e
        } finally {
            try { session.close() } catch (_: Exception) {}
        }
    }

    fun recordClone(ctx: Context, clonePkg: String, label: String) {
        ctx.getSharedPreferences(PREF_CLONES, Context.MODE_PRIVATE)
            .edit().putString(clonePkg, label).apply()
    }

    fun recordedClones(ctx: Context): Map<String, String> {
        val sp = ctx.getSharedPreferences(PREF_CLONES, Context.MODE_PRIVATE)
        val out = LinkedHashMap<String, String>()
        for ((k, v) in sp.all) if (v is String) out[k] = v
        return out
    }
}

/** Receives PackageInstaller session callbacks for App Cloner. */
class CloneInstallReceiver : BroadcastReceiver() {
    companion object {
        @Volatile var listener: ((status: Int, clonePkg: String, message: String?) -> Unit)? = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val clonePkg = intent.getStringExtra(ApkCloner.EXTRA_CLONE_PKG) ?: ""
        val cloneLabel = intent.getStringExtra(ApkCloner.EXTRA_CLONE_LABEL) ?: clonePkg
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmIntent = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            if (confirmIntent != null) {
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { context.startActivity(confirmIntent) } catch (_: Exception) {}
            }
            return
        }

        if (status == PackageInstaller.STATUS_SUCCESS && clonePkg.isNotBlank()) {
            ApkCloner.recordClone(context, clonePkg, cloneLabel)
            // Clean up temp cloned APKs after successful install
            try { File(context.cacheDir, "cloner_work").deleteRecursively() } catch (_: Exception) {}
        }

        listener?.invoke(status, clonePkg, msg)
    }
}
