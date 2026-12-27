package dev.translate.installer.data.remote

import dev.translate.installer.domain.GameProfile
import dev.translate.installer.security.BundleFailureCode
import dev.translate.installer.security.BundleValidationException
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ReleaseMetadataParserTest {
    private val parser = ReleaseMetadataParser()

    @Test
    fun `R2 catalog accepts FGO and Blue Archive profiles`() {
        val naHash = "a".repeat(64)
        val jpHash = "b".repeat(64)
        val baHash = "c".repeat(64)
        val packages =
            parser.parseCatalog(
                catalog(
                    """
                    "na":${entry("na", naHash)},
                    "jp":${entry("jp", jpHash)},
                    "ba":${entry("ba", baHash)},
                    "future":{"ignored":true}
                    """.trimIndent(),
                ),
                100,
            )

        assertEquals(
            mapOf(
                GameProfile.NA to
                    ReleaseAsset(null, "content-na-20261225.zip", 10, "20261225", naHash),
                GameProfile.JP to
                    ReleaseAsset(null, "content-jp-20261225.zip", 10, "20261225", jpHash),
                GameProfile.BA to
                    ReleaseAsset(null, "content-ba-20261225.zip", 10, "20261225", baHash),
            ),
            packages,
        )
    }

    @Test
    fun `R2 catalog rejects paths that do not match profile and ZIP hash`() {
        val hash = "a".repeat(64)
        for (
            path in
                listOf(
                    "https://translate.sakurasaber.com/v1/ba/$hash.zip",
                    "/v1/na/$hash.zip",
                    "/v1/ba/${"b".repeat(64)}.zip",
                    "/v1/ba/$hash.zip?other=1",
                )
        ) {
            assertCode(BundleFailureCode.RELEASE_ASSET_INVALID) {
                parser.parseCatalog(catalog("\"ba\":${entry("ba", hash, path)}"), 100)
            }
        }
    }

    @Test
    fun `R2 catalog rejects a Blue Archive filename from another profile`() {
        val hash = "a".repeat(64)
        val wrong = entry("ba", hash).replace("content-ba-", "content-na-")
        assertCode(BundleFailureCode.RELEASE_ASSET_INVALID) {
            parser.parseCatalog(catalog("\"ba\":$wrong"), 100)
        }
    }

    @Test
    fun `R2 catalog rejects invalid version size duplicate fields and schema`() {
        val entry = entry("jp", "a".repeat(64))
        assertCode(BundleFailureCode.RELEASE_ASSET_INVALID) {
            parser.parseCatalog(catalog("\"jp\":${entry.replace("20261225", "20260230")}"), 100)
        }
        assertCode(BundleFailureCode.RELEASE_ASSET_INVALID) {
            parser.parseCatalog(catalog("\"jp\":$entry"), 9)
        }
        assertCode(BundleFailureCode.RELEASE_RESPONSE_INVALID) {
            parser.parseCatalog(
                catalog("\"jp\":${entry.replace("\"size\":10", "\"size\":10,\"size\":10")}"),
                100,
            )
        }
        assertCode(BundleFailureCode.RELEASE_RESPONSE_INVALID) {
            val wrongSchema =
                catalog("\"jp\":$entry").decodeToString().replace("\"schema\":1", "\"schema\":2")
            parser.parseCatalog(wrongSchema.toByteArray(), 100)
        }
    }

    @Test
    fun `remote URLs allow only the R2 HTTPS origin`() {
        validateRemoteUrl(URL("https://translate.sakurasaber.com/v1/catalog.json"))

        for (
            address in
                listOf(
                    "http://translate.sakurasaber.com/v1/catalog.json",
                    "https://api.github.com/repos/account/content-ba/releases/latest",
                    "https://translate.sakurasaber.com.evil.example/file.zip",
                    "https://example.org/file.zip",
                )
        ) {
            assertCode(BundleFailureCode.DOWNLOAD_REDIRECT_INVALID) {
                validateRemoteUrl(URL(address))
            }
        }
    }

    private fun entry(
        profile: String,
        hash: String,
        download: String = "/v1/$profile/$hash.zip",
    ): String =
        """{"version":"20261225","filename":"content-$profile-20261225.zip","size":10,"sha256":"$hash","download":"$download","revision":"2026122512000000-${"a".repeat(32)}"}"""

    private fun catalog(entries: String): ByteArray =
        """{"schema":1,"packages":{$entries}}""".toByteArray()

    private fun assertCode(code: BundleFailureCode, action: () -> Unit) {
        val exception = assertThrows(BundleValidationException::class.java, action)
        assertEquals(code, exception.code)
    }
}
