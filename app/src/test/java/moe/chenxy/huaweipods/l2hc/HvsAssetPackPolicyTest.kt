package moe.chenxy.huaweipods.l2hc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HvsAssetPackPolicyTest {
    private fun validAarch64ElfHeader(): ByteArray = ByteArray(20).also {
        it[0] = 0x7F
        it[1] = 'E'.code.toByte()
        it[2] = 'L'.code.toByte()
        it[3] = 'F'.code.toByte()
        it[4] = 2 // ELF64
        it[5] = 1 // LE
        it[16] = 3 // ET_DYN
        it[18] = 0xB7.toByte() // EM_AARCH64 = 183
    }

    private fun completeStagedSizes(): MutableMap<String, Long> {
        val map = linkedMapOf<String, Long>()
        map[HvsAssetPackPolicy.EXTERNAL_HVS_LIB_NAME] = 226_000L
        map["hvs/hrtfConfig.bin"] = 3_800_000L
        map["hvs/reverbConfig.bin"] = 12_600_000L
        map["hvs/hvs_config.xml"] = 555_000L
        HvsAssetPackPolicy.REQUIRED_ROOM_FILES.forEach {
            map["hvs/$it"] = HvsAssetPackPolicy.ROOM_FILE_SIZE_BYTES
        }
        return map
    }

    @Test
    fun matchesSupportedLayoutsAndRejectsZipSlip() {
        assertEquals("libaudio_hvs_1_5.so", HvsAssetPackPolicy.matchZipEntryTarget("libaudio_hvs_1_5.so"))
        assertEquals("libaudio_hvs_1_5.so", HvsAssetPackPolicy.matchZipEntryTarget("pack/libaudio_hvs_1_5.so"))
        assertEquals(
            "libaudio_hvs_1_5.so",
            HvsAssetPackPolicy.matchZipEntryTarget("jniLibs/arm64-v8a/libaudio_hvs_1_5.so"),
        )
        assertEquals("libl2hcV2.so", HvsAssetPackPolicy.matchZipEntryTarget("pack/libl2hcV2.so"))
        assertEquals("hvs/room_00.bin", HvsAssetPackPolicy.matchZipEntryTarget("assets/hvs/room_00.bin"))
        assertNull(HvsAssetPackPolicy.matchZipEntryTarget("../libaudio_hvs_1_5.so"))
        assertNull(HvsAssetPackPolicy.matchZipEntryTarget("/data/misc/bluetooth/libaudio_hvs_1_5.so"))
        assertNull(HvsAssetPackPolicy.matchZipEntryTarget("hvs\\room_00.bin"))
        assertNull(HvsAssetPackPolicy.matchZipEntryTarget("__MACOSX/hvs/room_00.bin"))
        assertNull(HvsAssetPackPolicy.matchZipEntryTarget("hvs/room_99.bin"))
    }

    @Test
    fun validatesElfHeadersStrictly() {
        assertTrue(HvsAssetPackPolicy.isValidAarch64ElfHeader(validAarch64ElfHeader()))
        val x86 = validAarch64ElfHeader().also { it[18] = 62 }
        assertFalse(HvsAssetPackPolicy.isValidAarch64ElfHeader(x86))
        assertFalse(HvsAssetPackPolicy.isValidAarch64ElfHeader(ByteArray(10)))
    }

    @Test
    fun validatesStagedBundleAtomically() {
        val sizes = completeStagedSizes()
        val headers = mapOf(HvsAssetPackPolicy.EXTERNAL_HVS_LIB_NAME to validAarch64ElfHeader())
        val ok = HvsAssetPackPolicy.validateStagedFiles(sizes, headers)
        assertEquals(HvsAssetPackPolicy.ValidationResult.Valid(false), ok)

        sizes["hvs/room_12.bin"] = 100L
        val badRoom = HvsAssetPackPolicy.validateStagedFiles(sizes, headers)
        assertTrue(badRoom is HvsAssetPackPolicy.ValidationResult.Invalid)
        assertEquals(
            HvsAssetPackPolicy.InvalidReason.BAD_ROOM_SIZE,
            (badRoom as HvsAssetPackPolicy.ValidationResult.Invalid).reason,
        )

        val missing = completeStagedSizes().apply { remove("hvs/hvs_config.xml") }
        val badMissing = HvsAssetPackPolicy.validateStagedFiles(missing, headers)
        assertEquals(
            HvsAssetPackPolicy.InvalidReason.MISSING_ASSET,
            (badMissing as HvsAssetPackPolicy.ValidationResult.Invalid).reason,
        )

        val withVendor = completeStagedSizes().apply { put(HvsAssetPackPolicy.EXTERNAL_L2HC_LIB_NAME, 500_000L) }
        val okWithVendor = HvsAssetPackPolicy.validateStagedFiles(
            withVendor,
            headers + (HvsAssetPackPolicy.EXTERNAL_L2HC_LIB_NAME to validAarch64ElfHeader()),
        )
        assertEquals(HvsAssetPackPolicy.ValidationResult.Valid(true), okWithVendor)
    }

    @Test
    fun validatesHttpsUrlsOnly() {
        assertEquals(
            HvsAssetPackPolicy.DEFAULT_DOWNLOAD_URL,
            HvsAssetPackPolicy.validateDownloadUrl(HvsAssetPackPolicy.DEFAULT_DOWNLOAD_URL),
        )
        assertEquals(HvsAssetPackPolicy.DEFAULT_DOWNLOAD_URL, HvsAssetPackPolicy.resolveDownloadUrl(null))
        assertEquals(HvsAssetPackPolicy.DEFAULT_DOWNLOAD_URL, HvsAssetPackPolicy.resolveDownloadUrl(""))
        assertEquals(HvsAssetPackPolicy.DEFAULT_DOWNLOAD_URL, HvsAssetPackPolicy.resolveDownloadUrl("   "))
        assertEquals(
            "https://mirror.example/pack.apk",
            HvsAssetPackPolicy.resolveDownloadUrl("  https://mirror.example/pack.apk  "),
        )
        assertNotNull(HvsAssetPackPolicy.validateDownloadUrl("https://example.com/hvs-pack.zip"))
        assertNull(HvsAssetPackPolicy.validateDownloadUrl("http://example.com/hvs-pack.zip"))
        assertNull(HvsAssetPackPolicy.validateDownloadUrl("file:///sdcard/hvs.zip"))
        assertNull(HvsAssetPackPolicy.validateDownloadUrl("https://example.com/bad url.zip"))
    }

    @Test
    fun matchesExactUpstreamApkEntries() {
        assertEquals("libaudio_hvs_1_5.so", HvsAssetPackPolicy.matchZipEntryTarget("lib/arm64-v8a/libaudio_hvs_1_5.so"))
        assertEquals("libl2hcV2.so", HvsAssetPackPolicy.matchZipEntryTarget("lib/arm64-v8a/libl2hcV2.so"))
        assertEquals("hvs/hrtfConfig.bin", HvsAssetPackPolicy.matchZipEntryTarget("assets/hvs/hrtfConfig.bin"))
        assertEquals("hvs/reverbConfig.bin", HvsAssetPackPolicy.matchZipEntryTarget("assets/hvs/reverbConfig.bin"))
        assertEquals("hvs/hvs_config.xml", HvsAssetPackPolicy.matchZipEntryTarget("assets/hvs/hvs_config.xml"))
        assertEquals("hvs/room_00.bin", HvsAssetPackPolicy.matchZipEntryTarget("assets/hvs/room_00.bin"))
        assertEquals("hvs/room_24.bin", HvsAssetPackPolicy.matchZipEntryTarget("assets/hvs/room_24.bin"))
    }

    @Test
    fun parsesDiskStatusOutputCorrectly() {
        val status = HvsAssetPackPolicy.parseStatusCheckOutput(
            """
            so_exists=1
            so_size=226000
            hvs_count=28
            room_ok=25
            l2hc_ext=1
            """.trimIndent(),
        )
        assertTrue(status.isComplete)
        assertTrue(status.l2hcExternalExists)
        assertFalse(status.isPartiallyInstalled)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsafeStagingDir() {
        HvsAssetPackPolicy.buildInstallCommand("/cache/foo;rm -rf /", includeL2hcVendor = false)
    }
}
