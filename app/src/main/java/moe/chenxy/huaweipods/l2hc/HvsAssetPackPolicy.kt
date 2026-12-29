package moe.chenxy.huaweipods.l2hc

import java.net.URI

/**
 * 纯 JVM 策略：HVS 1.5 外置资源包的 ZIP 条目校验、ELF 头校验、URL 校验与 Root 部署命令构建。
 */
object HvsAssetPackPolicy {
    const val EXTERNAL_BLUETOOTH_DIR = "/data/misc/bluetooth"
    const val EXTERNAL_HVS_LIB_NAME = "libaudio_hvs_1_5.so"
    const val EXTERNAL_L2HC_LIB_NAME = "libl2hcV2.so"
    const val EXTERNAL_HVS_DIR_NAME = "hvs"
    const val ROOM_COUNT = 25
    const val ROOM_FILE_SIZE_BYTES = 0x3a58L // 14,936 bytes
    const val DEFAULT_DOWNLOAD_URL =
        "https://github.com/LostMyMind/CodecInjectorL2HC/releases/download/1.0.7-L2HC-1/CodecInjector-1.0.7-L2HC-1.apk"
    const val MAX_ZIP_DOWNLOAD_BYTES = 64L * 1024 * 1024
    const val MAX_EXTRACTED_TOTAL_BYTES = 96L * 1024 * 1024

    val REQUIRED_ROOM_FILES: List<String> =
        (0 until ROOM_COUNT).map { "room_%02d.bin".format(it) }

    val REQUIRED_HVS_ASSET_FILES: List<String> =
        listOf("hrtfConfig.bin", "reverbConfig.bin", "hvs_config.xml") + REQUIRED_ROOM_FILES

    private val requiredHvsAssetSet: Set<String> = REQUIRED_HVS_ASSET_FILES.toSet()
    private val safePathRegex = Regex("^[A-Za-z0-9/_.-]+$")

    enum class InvalidReason {
        MISSING_LIB,
        BAD_ELF,
        MISSING_ASSET,
        BAD_ROOM_SIZE,
    }

    sealed class ValidationResult {
        data class Valid(val hasOptionalL2hcVendor: Boolean) : ValidationResult()
        data class Invalid(val reason: InvalidReason, val detail: String) : ValidationResult()
    }

    data class HvsDiskStatus(
        val rootAvailable: Boolean,
        val soExists: Boolean,
        val soSize: Long,
        val hvsFileCount: Int,
        val validRoomCount: Int,
        val l2hcExternalExists: Boolean,
    ) {
        val isComplete: Boolean
            get() = soExists &&
                soSize > 0L &&
                hvsFileCount == REQUIRED_HVS_ASSET_FILES.size &&
                validRoomCount == ROOM_COUNT

        val isPartiallyInstalled: Boolean
            get() = !isComplete && (soExists || hvsFileCount > 0)
    }

    /**
     * 把 ZIP 条目路径映射为标准目标相对路径：
     * - `libaudio_hvs_1_5.so`
     * - `libl2hcV2.so`（可选）
     * - `hvs/<name>`
     * 拒绝任何路径穿越、反斜杠、前导 `/` 与 NUL 字节。
     */
    fun matchZipEntryTarget(entryName: String): String? {
        if (entryName.isEmpty() || entryName.contains('\u0000') || entryName.contains('\\')) {
            return null
        }
        if (entryName.startsWith('/') || entryName.endsWith('/')) return null
        val segments = entryName.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (segments.any { it == "__MACOSX" }) return null

        val fileName = segments.last()
        val parent = if (segments.size >= 2) segments[segments.size - 2] else ""
        return when {
            fileName == EXTERNAL_HVS_LIB_NAME -> {
                val allowed = segments.size == 1 ||
                    segments.size == 2 ||
                    (segments.size >= 2 && parent == "arm64-v8a")
                if (allowed) EXTERNAL_HVS_LIB_NAME else null
            }
            fileName == EXTERNAL_L2HC_LIB_NAME -> {
                val allowed = segments.size == 1 ||
                    segments.size == 2 ||
                    (segments.size >= 2 && parent == "arm64-v8a")
                if (allowed) EXTERNAL_L2HC_LIB_NAME else null
            }
            parent == EXTERNAL_HVS_DIR_NAME && fileName in requiredHvsAssetSet -> {
                "$EXTERNAL_HVS_DIR_NAME/$fileName"
            }
            else -> null
        }
    }

    /** 检查 ELF64 Little-Endian ET_DYN EM_AARCH64 文件头（至少 20 字节）。 */
    fun isValidAarch64ElfHeader(header: ByteArray): Boolean {
        if (header.size < 20) return false
        if (header[0] != 0x7F.toByte() ||
            header[1] != 'E'.code.toByte() ||
            header[2] != 'L'.code.toByte() ||
            header[3] != 'F'.code.toByte()
        ) {
            return false
        }
        if (header[4] != 2.toByte() || header[5] != 1.toByte()) return false
        val eType = (header[16].toInt() and 0xFF) or ((header[17].toInt() and 0xFF) shl 8)
        val eMachine = (header[18].toInt() and 0xFF) or ((header[19].toInt() and 0xFF) shl 8)
        return eType == 3 && eMachine == 183
    }

    fun validateStagedFiles(
        fileSizes: Map<String, Long>,
        elfHeaders: Map<String, ByteArray>,
    ): ValidationResult {
        val hvsLibSize = fileSizes[EXTERNAL_HVS_LIB_NAME]
        if (hvsLibSize == null || hvsLibSize <= 0L) {
            return ValidationResult.Invalid(InvalidReason.MISSING_LIB, EXTERNAL_HVS_LIB_NAME)
        }
        val hvsHeader = elfHeaders[EXTERNAL_HVS_LIB_NAME]
        if (hvsHeader == null || !isValidAarch64ElfHeader(hvsHeader)) {
            return ValidationResult.Invalid(InvalidReason.BAD_ELF, EXTERNAL_HVS_LIB_NAME)
        }
        for (name in REQUIRED_HVS_ASSET_FILES) {
            val key = "$EXTERNAL_HVS_DIR_NAME/$name"
            val size = fileSizes[key]
            if (size == null || size <= 0L) {
                return ValidationResult.Invalid(InvalidReason.MISSING_ASSET, key)
            }
            if (name in REQUIRED_ROOM_FILES && size != ROOM_FILE_SIZE_BYTES) {
                return ValidationResult.Invalid(
                    InvalidReason.BAD_ROOM_SIZE,
                    "$key ($size != $ROOM_FILE_SIZE_BYTES)",
                )
            }
        }
        val vendorSize = fileSizes[EXTERNAL_L2HC_LIB_NAME]
        val hasOptionalVendor = vendorSize != null && vendorSize > 0L
        if (hasOptionalVendor) {
            val vendorHeader = elfHeaders[EXTERNAL_L2HC_LIB_NAME]
            if (vendorHeader == null || !isValidAarch64ElfHeader(vendorHeader)) {
                return ValidationResult.Invalid(InvalidReason.BAD_ELF, EXTERNAL_L2HC_LIB_NAME)
            }
        }
        return ValidationResult.Valid(hasOptionalVendor)
    }

    fun resolveDownloadUrl(savedOrInput: String?): String =
        savedOrInput?.trim().orEmpty().ifBlank { DEFAULT_DOWNLOAD_URL }

    fun validateDownloadUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 0x20 }) {
            return null
        }
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        val host = uri.host ?: return null
        if (host.isBlank()) return null
        return trimmed
    }

    fun buildInstallCommand(stagingDir: String, includeL2hcVendor: Boolean): String {
        require(stagingDir.startsWith("/") && safePathRegex.matches(stagingDir) && !stagingDir.contains("..")) {
            "Unsafe stagingDir: $stagingDir"
        }
        val tmpDir = "$EXTERNAL_BLUETOOTH_DIR/.hvs_stage_tmp"
        val vendorCopy = if (includeL2hcVendor) {
            """
            cp -f '$stagingDir/$EXTERNAL_L2HC_LIB_NAME' '$tmpDir/$EXTERNAL_L2HC_LIB_NAME'
            chmod 0644 '$tmpDir/$EXTERNAL_L2HC_LIB_NAME'
            chown bluetooth:bluetooth '$tmpDir/$EXTERNAL_L2HC_LIB_NAME'
            mv -f '$tmpDir/$EXTERNAL_L2HC_LIB_NAME' '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_L2HC_LIB_NAME'
            """.trimIndent()
        } else {
            ""
        }
        return """
            set -e
            rm -rf '$tmpDir'
            mkdir -p '$tmpDir/$EXTERNAL_HVS_DIR_NAME'
            cp -f '$stagingDir/$EXTERNAL_HVS_LIB_NAME' '$tmpDir/$EXTERNAL_HVS_LIB_NAME'
            cp -f '$stagingDir/$EXTERNAL_HVS_DIR_NAME/'* '$tmpDir/$EXTERNAL_HVS_DIR_NAME/'
            chown -R bluetooth:bluetooth '$tmpDir'
            chmod 0755 '$tmpDir/$EXTERNAL_HVS_DIR_NAME'
            chmod 0644 '$tmpDir/$EXTERNAL_HVS_LIB_NAME' '$tmpDir/$EXTERNAL_HVS_DIR_NAME/'*
            $vendorCopy
            rm -rf '$EXTERNAL_BLUETOOTH_DIR/${EXTERNAL_HVS_DIR_NAME}.old'
            if [ -d '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_DIR_NAME' ]; then
              mv '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_DIR_NAME' '$EXTERNAL_BLUETOOTH_DIR/${EXTERNAL_HVS_DIR_NAME}.old'
            fi
            mv '$tmpDir/$EXTERNAL_HVS_DIR_NAME' '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_DIR_NAME'
            mv -f '$tmpDir/$EXTERNAL_HVS_LIB_NAME' '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_LIB_NAME'
            rm -rf '$EXTERNAL_BLUETOOTH_DIR/${EXTERNAL_HVS_DIR_NAME}.old' '$tmpDir'
            command -v restorecon >/dev/null 2>&1 && restorecon -RF '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_DIR_NAME' '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_LIB_NAME' ${if (includeL2hcVendor) "'$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_L2HC_LIB_NAME'" else ""} >/dev/null 2>&1 || true
        """.trimIndent()
    }

    fun buildRemoveCommand(): String = """
        set -e
        rm -rf '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_DIR_NAME' '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_LIB_NAME' '$EXTERNAL_BLUETOOTH_DIR/.hvs_stage_tmp' '$EXTERNAL_BLUETOOTH_DIR/${EXTERNAL_HVS_DIR_NAME}.old'
    """.trimIndent()

    fun buildStatusCheckCommand(): String = """
        so_exists=0
        so_size=0
        if [ -f '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_LIB_NAME' ]; then
          so_exists=1
          so_size=${'$'}(wc -c < '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_LIB_NAME' | tr -d ' ')
        fi
        hvs_count=0
        room_ok=0
        for f in hrtfConfig.bin reverbConfig.bin hvs_config.xml; do
          p='$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_DIR_NAME/'"${'$'}f"
          if [ -f "${'$'}p" ]; then
            sz=${'$'}(wc -c < "${'$'}p" | tr -d ' ')
            [ "${'$'}sz" -gt 0 ] && hvs_count=${'$'}((hvs_count + 1))
          fi
        done
        for i in 00 01 02 03 04 05 06 07 08 09 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24; do
          p='$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_HVS_DIR_NAME/room_'"${'$'}i"'.bin'
          if [ -f "${'$'}p" ]; then
            sz=${'$'}(wc -c < "${'$'}p" | tr -d ' ')
            [ "${'$'}sz" -gt 0 ] && hvs_count=${'$'}((hvs_count + 1))
            [ "${'$'}sz" -eq $ROOM_FILE_SIZE_BYTES ] && room_ok=${'$'}((room_ok + 1))
          fi
        done
        l2hc_ext=0
        [ -f '$EXTERNAL_BLUETOOTH_DIR/$EXTERNAL_L2HC_LIB_NAME' ] && l2hc_ext=1
        printf 'so_exists=%s\nso_size=%s\nhvs_count=%s\nroom_ok=%s\nl2hc_ext=%s\n' "${'$'}so_exists" "${'$'}so_size" "${'$'}hvs_count" "${'$'}room_ok" "${'$'}l2hc_ext"
    """.trimIndent()

    fun parseStatusCheckOutput(stdout: String, rootAvailable: Boolean = true): HvsDiskStatus {
        val values = stdout.lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null
                else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }
            .toMap()
        return HvsDiskStatus(
            rootAvailable = rootAvailable,
            soExists = values["so_exists"] == "1",
            soSize = values["so_size"]?.toLongOrNull() ?: 0L,
            hvsFileCount = values["hvs_count"]?.toIntOrNull() ?: 0,
            validRoomCount = values["room_ok"]?.toIntOrNull() ?: 0,
            l2hcExternalExists = values["l2hc_ext"] == "1",
        )
    }
}
