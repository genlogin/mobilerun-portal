package com.mobilerun.portal.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdateCheckerTest {
    @Test
    fun newerMajor_returnsTrue() {
        assertTrue(UpdateChecker.isNewerVersion("2.0.0", "1.9.9"))
    }

    @Test
    fun sameVersion_isNotNewer() {
        assertFalse(UpdateChecker.isNewerVersion("1.0.0", "1.0.0"))
    }

    @Test
    fun olderPatch_isNotNewer() {
        assertFalse(UpdateChecker.isNewerVersion("1.0.0", "1.0.1"))
    }

    @Test
    fun vPrefix_isHandled() {
        assertTrue(UpdateChecker.isNewerVersion("v1.2.0", "1.1.9"))
    }

    @Test
    fun malformedSegment_isTreatedAsZero() {
        assertFalse(UpdateChecker.isNewerVersion("1.0.beta", "1.0.0"))
    }

    @Test
    fun parseFeed_acceptsGenfarmerContract() {
        val info = UpdateChecker.parseFeed(feed(), PACKAGE)

        assertEquals("58", info.latestVersion)
        assertEquals(58L, info.versionCode)
        assertEquals(PACKAGE, info.packageName)
        assertEquals("https://cdn.example.com/genagent_58.apk", info.apkUrl)
        assertEquals("aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d", info.checksum)
    }

    @Test
    fun parseFeed_acceptsStringVersionCodeAndVersionName() {
        val info = UpdateChecker.parseFeed(
            """{"data":{"version_code":"59","version_name":"v1.2.0","download_link":"https://x/y.apk"}}""",
            PACKAGE,
        )

        assertEquals(59L, info.versionCode)
        assertEquals("1.2.0", info.latestVersion)
        assertEquals("", info.checksum)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseFeed_rejectsMissingData() {
        UpdateChecker.parseFeed("""{"version_code":58}""", PACKAGE)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseFeed_rejectsMissingDownloadLink() {
        UpdateChecker.parseFeed(feed(link = ""), PACKAGE)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseFeed_rejectsMalformedChecksum() {
        UpdateChecker.parseFeed(feed(checksum = "not-a-hash"), PACKAGE)
    }

    @Test
    fun matchesChecksum_acceptsSha1AndSha256() {
        val apk = File.createTempFile("genagent-update", ".apk")
        try {
            apk.writeBytes("hello".toByteArray())
            assertTrue(UpdateChecker.matchesChecksum(apk, "aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d"))
            assertTrue(
                UpdateChecker.matchesChecksum(
                    apk,
                    "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
                ),
            )
            assertFalse(UpdateChecker.matchesChecksum(apk, "0000000000000000000000000000000000000000"))
        } finally {
            apk.delete()
        }
    }

    @Test
    fun sha256Hex_hashesBytes() {
        assertEquals(
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            UpdateChecker.sha256Hex("hello".toByteArray()),
        )
    }

    @Test
    fun matchesSha256_rejectsCorruptedApkBytes() {
        val apk = File.createTempFile("portal-update", ".apk")
        try {
            apk.writeBytes("corrupted".toByteArray())
            assertFalse(
                UpdateChecker.matchesSha256(
                    apk,
                    "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
                ),
            )
        } finally {
            apk.delete()
        }
    }

    private fun feed(
        link: String = "https://cdn.example.com/genagent_58.apk",
        checksum: String = "aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d",
    ): String {
        return """{"data":{"version_code":58,"download_link":"$link","checksum":"$checksum"}}"""
    }

    private companion object {
        const val PACKAGE = "com.genfarmer.llmagent"
    }
}
