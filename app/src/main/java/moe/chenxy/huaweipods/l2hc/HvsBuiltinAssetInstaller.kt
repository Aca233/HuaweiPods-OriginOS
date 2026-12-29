package moe.chenxy.huaweipods.l2hc

import android.content.Context
import android.system.Os
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.hook.Log

/**
 * Extracts the 28 APK-bundled HVS 1.5 configuration files (`assets/hvs/`) into
 * `/data/misc/bluetooth/hvs_builtin` inside the `com.android.bluetooth` process so HVS 1.5 works
 * out of the box alongside the bundled `libaudio_hvs_1_5.so` without manual file pushing.
 *
 * External assets (`/data/misc/bluetooth/hvs` + `/data/misc/bluetooth/libaudio_hvs_1_5.so`) are
 * never touched and retain priority in `hvs_stage.cpp` (never mixing external and builtin sets).
 */
internal object HvsBuiltinAssetInstaller {
    private const val TAG = "HuaweiPods-HVS"
    private const val BUILTIN_DIR = "/data/misc/bluetooth/hvs_builtin"
    private const val TMP_DIR = "/data/misc/bluetooth/hvs_builtin.tmp"
    private const val MANIFEST = ".manifest"
    private const val LIB_ENTRY = "lib/arm64-v8a/libaudio_hvs_1_5.so"

    @Volatile
    private var installed = false

    fun installAsync(context: Context, onComplete: (Boolean) -> Unit) {
        if (installed) {
            onComplete(true)
            return
        }
        val appContext = context.applicationContext ?: context
        Thread(
            {
                val ok = ensureInstalled(appContext)
                onComplete(ok)
            },
            "HuaweiPods-hvs-builtin-extract",
        ).apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    @Synchronized
    fun ensureInstalled(context: Context): Boolean {
        if (installed) return true
        val apk = findModuleApk(context)
        if (apk == null) {
            Log.w(TAG, "HVS builtin extract skipped: module APK path unavailable")
            return false
        }
        val target = File(BUILTIN_DIR)
        val tmp = File(TMP_DIR)
        return try {
            ZipFile(apk).use { zip ->
                val expectedManifest = buildManifest(zip, apk)
                if (expectedManifest == null) {
                    Log.w(TAG, "HVS builtin extract skipped: APK missing bundled HVS entries path=$apk")
                    return false
                }
                if (isCurrent(target, expectedManifest, zip)) {
                    installed = true
                    Log.i(TAG, "HVS builtin assets already up to date dir=$BUILTIN_DIR")
                    return true
                }
                tmp.deleteRecursively()
                if (!tmp.mkdirs() && !tmp.isDirectory) {
                    Log.w(TAG, "HVS builtin extract failed: cannot mkdir $TMP_DIR")
                    return false
                }
                for (name in HvsAssetPackPolicy.REQUIRED_HVS_ASSET_FILES) {
                    val entry = zip.getEntry("assets/hvs/$name")
                    if (entry == null || entry.isDirectory) {
                        tmp.deleteRecursively()
                        Log.w(TAG, "HVS builtin extract failed: missing entry $name")
                        return false
                    }
                    val out = File(tmp, name)
                    if (!copyEntry(zip, entry, out)) {
                        tmp.deleteRecursively()
                        Log.w(TAG, "HVS builtin extract failed: copy failed $name")
                        return false
                    }
                    fixMode(out, directory = false)
                    L2hcNative.hvsRestorecon(out.absolutePath)
                }
                val manifestFile = File(tmp, MANIFEST)
                FileOutputStream(manifestFile).use { fos ->
                    fos.write(expectedManifest.toByteArray(StandardCharsets.UTF_8))
                    fos.fd.sync()
                }
                fixMode(manifestFile, directory = false)
                fixMode(tmp, directory = true)
                L2hcNative.hvsRestorecon(tmp.absolutePath)
                target.deleteRecursively()
                if (!tmp.renameTo(target)) {
                    tmp.deleteRecursively()
                    Log.w(TAG, "HVS builtin extract failed: rename $TMP_DIR -> $BUILTIN_DIR")
                    return false
                }
                fixMode(target, directory = true)
                L2hcNative.hvsRestorecon(target.absolutePath)
                installed = true
                Log.i(
                    TAG,
                    "HVS builtin assets installed count=${HvsAssetPackPolicy.REQUIRED_HVS_ASSET_FILES.size} dir=$BUILTIN_DIR",
                )
                true
            }
        } catch (error: Throwable) {
            tmp.deleteRecursively()
            Log.w(TAG, "HVS builtin extract failed", error)
            false
        }
    }

    private fun findModuleApk(context: Context): File? {
        runCatching {
            val loc = HvsBuiltinAssetInstaller::class.java.protectionDomain?.codeSource?.location
            if (loc != null) {
                val uri = loc.toURI()
                if (uri.scheme == null || uri.scheme == "file") {
                    val file = File(uri)
                    if (file.isFile && file.name.endsWith(".apk")) return file
                }
            }
        }
        runCatching {
            val ai = context.packageManager.getApplicationInfo(BuildConfig.APPLICATION_ID, 0)
            val file = File(ai.sourceDir)
            if (file.isFile) return file
        }
        runCatching {
            val pkgCtx = context.createPackageContext(BuildConfig.APPLICATION_ID, 0)
            val file = File(pkgCtx.applicationInfo.sourceDir)
            if (file.isFile) return file
        }
        return null
    }

    private fun buildManifest(zip: ZipFile, apk: File): String? {
        val sb = StringBuilder()
        sb.append("hvs_builtin_v1\n")
        sb.append("apk=").append(apk.length()).append(':').append(apk.lastModified()).append('\n')
        val lib = zip.getEntry(LIB_ENTRY) ?: return null
        if (lib.isDirectory) return null
        sb.append(LIB_ENTRY).append('=').append(lib.size).append(':').append(lib.crc).append('\n')
        for (name in HvsAssetPackPolicy.REQUIRED_HVS_ASSET_FILES) {
            val entry = zip.getEntry("assets/hvs/$name") ?: return null
            if (entry.isDirectory) return null
            sb.append(name).append('=').append(entry.size).append(':').append(entry.crc).append('\n')
        }
        return sb.toString()
    }

    private fun isCurrent(target: File, expectedManifest: String, zip: ZipFile): Boolean {
        if (!target.isDirectory) return false
        val manifest = File(target, MANIFEST)
        if (!manifest.isFile) return false
        return runCatching {
            val actual = FileInputStream(manifest).use { it.readBytes().toString(StandardCharsets.UTF_8) }
            if (actual != expectedManifest) return@runCatching false
            HvsAssetPackPolicy.REQUIRED_HVS_ASSET_FILES.all { name ->
                val entry = zip.getEntry("assets/hvs/$name")
                val file = File(target, name)
                entry != null && file.isFile && file.length() == entry.size
            }
        }.getOrDefault(false)
    }

    private fun copyEntry(zip: ZipFile, entry: ZipEntry, out: File): Boolean = runCatching {
        out.parentFile?.let { parent ->
            if (!parent.isDirectory && !parent.mkdirs()) return false
        }
        zip.getInputStream(entry).use { input ->
            FileOutputStream(out).use { output ->
                val buf = ByteArray(32 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    total += n
                }
                total == entry.size
            }
        }
    }.getOrDefault(false)

    private fun fixMode(file: File, directory: Boolean) {
        runCatching {
            Os.chown(file.absolutePath, Os.getuid(), Os.getgid())
            Os.chmod(file.absolutePath, if (directory) 0b111_101_101 else 0b110_100_100)
        }
    }
}
