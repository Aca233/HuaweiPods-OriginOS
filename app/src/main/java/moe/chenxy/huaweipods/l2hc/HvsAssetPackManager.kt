package moe.chenxy.huaweipods.l2hc

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.chenxy.huaweipods.utils.RootManager
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast

data class HvsRuntimeStatus(
    val assetsReady: Boolean = false,
    val active: Boolean = false,
    val mode: Int = 0,
    val fault: Int = 0,
    val faultName: String = "",
    val source: Int = 0,
    val l2hcVendorSource: Int = 0,
    val received: Boolean = false,
)

sealed class HvsOperationResult {
    data class Success(val sha256: String? = null, val includeL2hcVendor: Boolean = false) :
        HvsOperationResult()
    data class Failure(val message: String) : HvsOperationResult()
}

object HvsAssetPackManager {
    private const val PREF_KEY_URL = "hvs_asset_pack_url"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val BUFFER_SIZE = 16 * 1024

    fun loadSavedUrl(context: Context): String =
        HvsAssetPackPolicy.resolveDownloadUrl(
            context.getSharedPreferences("huaweipods_settings", Context.MODE_PRIVATE)
                .getString(PREF_KEY_URL, ""),
        )

    fun saveUrl(context: Context, url: String) {
        context.getSharedPreferences("huaweipods_settings", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_KEY_URL, url.trim())
            .apply()
    }

    suspend fun inspectDiskStatus(): HvsAssetPackPolicy.HvsDiskStatus =
        withContext(Dispatchers.IO) {
            val result = RootManager.executeCommand(
                HvsAssetPackPolicy.buildStatusCheckCommand(),
                timeoutSeconds = 15L,
            )
            if (!result.isSuccess) {
                HvsAssetPackPolicy.HvsDiskStatus(
                    rootAvailable = false,
                    soExists = false,
                    soSize = 0L,
                    hvsFileCount = 0,
                    validRoomCount = 0,
                    l2hcExternalExists = false,
                )
            } else {
                HvsAssetPackPolicy.parseStatusCheckOutput(result.stdout, rootAvailable = true)
            }
        }

    suspend fun importFromZipUri(
        context: Context,
        uri: Uri,
        onStatus: (String) -> Unit,
    ): HvsOperationResult = withContext(Dispatchers.IO) {
        val stream = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
            ?: return@withContext HvsOperationResult.Failure("无法读取所选文件")
        stream.use { input ->
            installFromZipStream(context, input, sha256 = null, onStatus = onStatus)
        }
    }

    suspend fun downloadAndInstallFromUrl(
        context: Context,
        rawUrl: String,
        onProgress: (Float?, String) -> Unit,
    ): HvsOperationResult = withContext(Dispatchers.IO) {
        val effectiveUrl = HvsAssetPackPolicy.resolveDownloadUrl(rawUrl)
        val validUrl = HvsAssetPackPolicy.validateDownloadUrl(effectiveUrl)
            ?: return@withContext HvsOperationResult.Failure("仅支持有效的 HTTPS 下载链接")
        saveUrl(context, validUrl)

        val tempZip = File(context.cacheDir, "hvs_pack_${System.currentTimeMillis()}.zip")
        try {
            onProgress(null, "正在连接下载服务器…")
            val sha256 = downloadHttpsZip(validUrl, tempZip) { downloaded, total ->
                val progress = if (total > 0L) {
                    (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                } else {
                    null
                }
                val mb = downloaded / (1024f * 1024f)
                val label = if (total > 0L) {
                    val totalMb = total / (1024f * 1024f)
                    "正在下载 %.1f / %.1f MB…".format(mb, totalMb)
                } else {
                    "正在下载 %.1f MB…".format(mb)
                }
                onProgress(progress, label)
            }
            FileInputStream(tempZip).use { fis ->
                installFromZipStream(context, fis, sha256 = sha256) { msg ->
                    onProgress(1f, msg)
                }
            }
        } catch (error: Exception) {
            HvsOperationResult.Failure(error.message ?: "下载失败")
        } finally {
            runCatching { tempZip.delete() }
        }
    }

    suspend fun uninstallExternalAssets(context: Context): HvsOperationResult =
        withContext(Dispatchers.IO) {
            val res = RootManager.executeCommand(
                HvsAssetPackPolicy.buildRemoveCommand(),
                timeoutSeconds = 20L,
            )
            if (!res.isSuccess) {
                return@withContext HvsOperationResult.Failure(
                    res.stderr.ifBlank { "Root 清除失败（exit=${res.exitCode}）" },
                )
            }
            requestBluetoothReload(context)
            HvsOperationResult.Success()
        }

    fun requestBluetoothReload(context: Context) {
        Intent(HuaweiPodsAction.ACTION_HVS_ASSETS_RELOAD).apply {
            setPackage("com.android.bluetooth")
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            context.sendIdentitySharingBroadcast(this)
        }
    }

    fun requestBluetoothStatus(context: Context) {
        Intent(HuaweiPodsAction.ACTION_HVS_STATUS_QUERY).apply {
            setPackage("com.android.bluetooth")
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            context.sendIdentitySharingBroadcast(this)
        }
    }

    private fun installFromZipStream(
        context: Context,
        inputStream: InputStream,
        sha256: String?,
        onStatus: (String) -> Unit,
    ): HvsOperationResult {
        val stageDir = File(context.cacheDir, "hvs_stage_${System.currentTimeMillis()}")
        return try {
            onStatus("正在解压并校验资源包…")
            if (!stageDir.mkdirs() && !stageDir.isDirectory) {
                return HvsOperationResult.Failure("无法创建临时解压目录")
            }
            val fileSizes = linkedMapOf<String, Long>()
            val elfHeaders = linkedMapOf<String, ByteArray>()
            var totalBytes = 0L

            ZipInputStream(BufferedInputStream(inputStream, BUFFER_SIZE)).use { zis ->
                val buf = ByteArray(BUFFER_SIZE)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val targetRel = HvsAssetPackPolicy.matchZipEntryTarget(entry.name)
                    if (targetRel == null) {
                        zis.closeEntry()
                        continue
                    }
                    if (fileSizes.containsKey(targetRel)) {
                        zis.closeEntry()
                        return HvsOperationResult.Failure("资源包存在重复文件：$targetRel")
                    }
                    val outFile = File(stageDir, targetRel)
                    outFile.parentFile?.mkdirs()
                    var entryBytes = 0L
                    val headerBuf = ByteArray(20)
                    var headerFill = 0
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            val read = zis.read(buf)
                            if (read <= 0) break
                            totalBytes += read
                            entryBytes += read
                            if (totalBytes > HvsAssetPackPolicy.MAX_EXTRACTED_TOTAL_BYTES) {
                                zis.closeEntry()
                                return HvsOperationResult.Failure("资源包解压体积超过上限（96 MB）")
                            }
                            if (headerFill < headerBuf.size) {
                                val take = (headerBuf.size - headerFill).coerceAtMost(read)
                                buf.copyInto(headerBuf, headerFill, 0, take)
                                headerFill += take
                            }
                            fos.write(buf, 0, read)
                        }
                    }
                    zis.closeEntry()
                    fileSizes[targetRel] = entryBytes
                    if (targetRel.endsWith(".so")) {
                        elfHeaders[targetRel] = headerBuf.copyOf(headerFill)
                    }
                }
            }

            when (val validation = HvsAssetPackPolicy.validateStagedFiles(fileSizes, elfHeaders)) {
                is HvsAssetPackPolicy.ValidationResult.Invalid -> {
                    val reason = when (validation.reason) {
                        HvsAssetPackPolicy.InvalidReason.MISSING_LIB ->
                            "缺少 ${validation.detail}"
                        HvsAssetPackPolicy.InvalidReason.BAD_ELF ->
                            "动态库非有效 AArch64 ELF：${validation.detail}"
                        HvsAssetPackPolicy.InvalidReason.MISSING_ASSET ->
                            "缺少配置文件：${validation.detail}"
                        HvsAssetPackPolicy.InvalidReason.BAD_ROOM_SIZE ->
                            "room 文件大小异常：${validation.detail}"
                    }
                    HvsOperationResult.Failure("校验失败：$reason")
                }
                is HvsAssetPackPolicy.ValidationResult.Valid -> {
                    onStatus("正在通过 Root 部署到 /data/misc/bluetooth…")
                    val cmd = HvsAssetPackPolicy.buildInstallCommand(
                        stageDir.absolutePath,
                        validation.hasOptionalL2hcVendor,
                    )
                    val res = RootManager.executeCommand(cmd, timeoutSeconds = 45L)
                    if (!res.isSuccess) {
                        return HvsOperationResult.Failure(
                            res.stderr.ifBlank { "Root 部署失败（exit=${res.exitCode}）" },
                        )
                    }
                    requestBluetoothReload(context)
                    HvsOperationResult.Success(
                        sha256 = sha256,
                        includeL2hcVendor = validation.hasOptionalL2hcVendor,
                    )
                }
            }
        } catch (error: Exception) {
            HvsOperationResult.Failure(error.message ?: "导入失败")
        } finally {
            runCatching { stageDir.deleteRecursively() }
        }
    }

    private fun downloadHttpsZip(
        initialUrl: String,
        targetFile: File,
        onBytes: (Long, Long) -> Unit,
    ): String {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "HuaweiPods-ColorOS")
                setRequestProperty("Accept", "application/octet-stream, */*")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    if (++redirects > MAX_REDIRECTS) {
                        error("重定向次数过多")
                    }
                    val location = conn.getHeaderField("Location").orEmpty()
                    val resolved = runCatching { URL(URL(currentUrl), location).toString() }
                        .getOrNull()
                        .orEmpty()
                    currentUrl = HvsAssetPackPolicy.validateDownloadUrl(resolved)
                        ?: error("拒绝跳转到非 HTTPS 地址")
                    continue
                }
                if (code !in 200..299) {
                    error("服务器返回 HTTP $code")
                }
                val contentLength = conn.contentLengthLong
                if (contentLength > HvsAssetPackPolicy.MAX_ZIP_DOWNLOAD_BYTES) {
                    error("文件超过最大允许体积（64 MB）")
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                val buf = ByteArray(BUFFER_SIZE)
                var lastReport = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(targetFile).use { output ->
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > HvsAssetPackPolicy.MAX_ZIP_DOWNLOAD_BYTES) {
                                error("文件超过最大允许体积（64 MB）")
                            }
                            digest.update(buf, 0, read)
                            output.write(buf, 0, read)
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= 150L || read == -1) {
                                lastReport = now
                                onBytes(total, contentLength)
                            }
                        }
                    }
                }
                onBytes(total, contentLength)
                return digest.digest().joinToString("") { "%02x".format(it) }
            } finally {
                conn.disconnect()
            }
        }
    }
}
