package dev.translate.installer.data.remote

import dev.translate.installer.domain.GameProfile
import dev.translate.installer.security.BundleFailureCode
import dev.translate.installer.security.BundleValidationException
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResumableDownloadTest {
    @get:Rule val temporary = TemporaryFolder()
    private val body = "abcdefghij".toByteArray()
    private val asset = ReleaseAsset(null, "content-ba-20261225.zip", 10, "20261225", hash(body))
    private val fgoAsset = ReleaseAsset(null, "content-na-20261225.zip", 10, "20261225", hash(body))
    private val progress = DownloadProgressSink { _, _ -> }

    @Test
    fun `network interruption retains prefix and resumes with validator and full hash`() =
        runBlocking {
            val checkpoint = ResumeCheckpoint(temporary.root, GameProfile.NA)
            val first = Stub(200, body, mapOf("ETag" to "\"one\""), failAt = 4)
            val second =
                Stub(
                    206,
                    body.copyOfRange(4, 10),
                    mapOf("ETag" to "\"one\"", "Content-Range" to "bytes 4-9/10"),
                )
            val replies = ArrayDeque(listOf(first, second))
            val client = RemoteReleaseClient(connectionFactory = { replies.removeFirst() })
            try {
                client.download(GameProfile.NA, fgoAsset, checkpoint.partial, progress, checkpoint)
                fail("Expected network failure")
            } catch (e: BundleValidationException) {
                assertEquals(BundleFailureCode.NETWORK_UNAVAILABLE, e.code)
            }
            assertEquals(4L, checkpoint.partial.length())
            val restored = ResumeCheckpoint(temporary.root, GameProfile.BETTER_NA)
            val result =
                client.download(GameProfile.BETTER_NA, fgoAsset, restored.partial, progress, restored)
            assertEquals("bytes=4-", second.requested["Range"])
            assertEquals("\"one\"", second.requested["If-Range"])
            assertArrayEquals(body, checkpoint.partial.readBytes())
            assertEquals(hash(body), result.sha256)
        }

    @Test
    fun `FGO and Blue Archive download their selected R2 catalog ZIPs`() = runBlocking {
        val requests = mutableListOf<String>()
        val r2Catalog = """{"schema":1,"packages":{"na":{"version":"${fgoAsset.tagName}","filename":"${fgoAsset.name}","size":${fgoAsset.size},"sha256":"${fgoAsset.sha256}","download":"/v1/na/${fgoAsset.sha256}.zip"},"ba":{"version":"${asset.tagName}","filename":"${asset.name}","size":${asset.size},"sha256":"${asset.sha256}","download":"/v1/ba/${asset.sha256}.zip"}}}"""
        val origin = "https://translate.sakurasaber.com"
        val catalogUrl = "$origin/v1/catalog.json"
        val zipUrl = "$origin/v1/na/${fgoAsset.sha256}.zip"
        val baZipUrl = "$origin/v1/ba/${asset.sha256}.zip"
        val client = RemoteReleaseClient(connectionFactory = { url ->
            val address = url.toString()
            requests += address
            val response = when (address) {
                catalogUrl -> r2Catalog.toByteArray()
                zipUrl, baZipUrl -> body
                else -> error("Unexpected URL $address")
            }
            Stub(200, response, emptyMap())
        })
        val latest = client.latest(GameProfile.BETTER_NA)
        assertEquals(fgoAsset, latest)
        val file = temporary.newFile("translation.zip")
        assertEquals(fgoAsset.sha256, client.download(GameProfile.BETTER_NA, latest, file, progress).sha256)
        assertArrayEquals(body, file.readBytes())
        try {
            client.latest(GameProfile.JP)
            fail("Expected the unpublished region to be unavailable")
        } catch (exception: BundleValidationException) {
            assertEquals(BundleFailureCode.RELEASE_NOT_FOUND, exception.code)
        }
        assertEquals(asset, client.latest(GameProfile.BA))
        val baFile = temporary.newFile("blue-archive.zip")
        assertEquals(asset.sha256, client.download(GameProfile.BA, asset, baFile, progress).sha256)
        assertArrayEquals(body, baFile.readBytes())
        assertEquals(listOf(catalogUrl, zipUrl, catalogUrl, catalogUrl, baZipUrl), requests)
    }

    @Test
    fun `Blue Archive rejects the legacy GitHub asset identity`() = runBlocking {
        val legacy = ReleaseAsset(11, "content-ba-20261225.zip", 10, "20261225")
        val client = RemoteReleaseClient(connectionFactory = { error("Unexpected HTTP request") })
        try {
            client.download(GameProfile.BA, legacy, temporary.newFile("legacy.zip"), progress)
            fail("Legacy GitHub asset accepted")
        } catch (exception: BundleValidationException) {
            assertEquals(BundleFailureCode.RELEASE_ASSET_INVALID, exception.code)
        }
    }

    @Test
    fun `same-day catalog revision replaces the partial when only its hash changes`() = runBlocking {
        val checkpoint = ResumeCheckpoint(temporary.root, GameProfile.NA)
        checkpoint.partial.writeBytes(body.copyOfRange(0, 4))
        checkpoint.record(fgoAsset, "\"old\"")
        val correctedBody = "ABCDEFGHIJ".toByteArray()
        val correctedAsset = fgoAsset.copy(sha256 = hash(correctedBody))
        val response = Stub(200, correctedBody, mapOf("ETag" to "\"new\""))
        RemoteReleaseClient(connectionFactory = { response })
            .download(GameProfile.NA, correctedAsset, checkpoint.partial, progress, checkpoint)
        assertNull(response.requested["Range"])
        assertArrayEquals(correctedBody, checkpoint.partial.readBytes())
    }

    @Test
    fun `R2 hash mismatch rejects downloaded bytes and a complete cached file`() = runBlocking {
        val checkpoint = ResumeCheckpoint(temporary.root, GameProfile.NA)
        val wrongBody = "ABCDEFGHIJ".toByteArray()
        for (cached in listOf(false, true)) {
            if (cached) {
                checkpoint.partial.writeBytes(wrongBody)
                checkpoint.record(fgoAsset, null)
            }
            val client = RemoteReleaseClient(connectionFactory = {
                check(!cached) { "A complete file should be checked locally" }
                Stub(200, wrongBody, emptyMap())
            })
            try {
                client.download(GameProfile.NA, fgoAsset, checkpoint.partial, progress, checkpoint)
                fail("Same-sized ZIP with an incorrect hash was accepted")
            } catch (exception: BundleValidationException) {
                assertEquals(BundleFailureCode.DOWNLOAD_HASH_MISMATCH, exception.code)
            }
            assertFalse(checkpoint.partial.exists())
        }
    }

    @Test
    fun `R2 download rejects redirection even on the catalog host`() = runBlocking {
        val file = temporary.newFile("translation.zip")
        val urls = mutableListOf<URL>()
        val client = RemoteReleaseClient(connectionFactory = {
            urls += it
            Stub(302, byteArrayOf(), mapOf("Location" to "/other.zip"))
        })
        try {
            client.download(GameProfile.NA, fgoAsset, file, progress)
            fail("R2 redirect accepted")
        } catch (exception: BundleValidationException) {
            assertEquals(BundleFailureCode.DOWNLOAD_REDIRECT_INVALID, exception.code)
        }
        assertEquals(listOf("/v1/na/${fgoAsset.sha256}.zip"), urls.map { it.path })
    }

    @Test
    fun `server ignoring range replaces the prefix instead of appending`() = runBlocking {
        val checkpoint = prefix()
        val response = Stub(200, body, mapOf("ETag" to "\"two\""))
        RemoteReleaseClient(connectionFactory = { response })
            .download(GameProfile.BA, asset, checkpoint.partial, progress, checkpoint)
        assertArrayEquals(body, checkpoint.partial.readBytes())
    }

    @Test
    fun `changed release identity discards old bytes before requesting`() = runBlocking {
        val checkpoint = prefix()
        val changedBody = "ABCDEFGHIJ".toByteArray()
        val changedAsset = asset.copy(sha256 = hash(changedBody))
        val response = Stub(200, changedBody, mapOf("ETag" to "\"new\""))
        RemoteReleaseClient(connectionFactory = { response })
            .download(GameProfile.BA, changedAsset, checkpoint.partial, progress, checkpoint)
        assertNull(response.requested["Range"])
        assertArrayEquals(changedBody, checkpoint.partial.readBytes())
    }

    @Test
    fun `malformed content range clears transport cache and is rejected`() = runBlocking {
        val checkpoint = prefix()
        val response =
            Stub(
                206,
                body.copyOfRange(4, 10),
                mapOf("ETag" to "\"one\"", "Content-Range" to "bytes 3-8/10"),
            )
        try {
            RemoteReleaseClient(connectionFactory = { response })
                .download(GameProfile.BA, asset, checkpoint.partial, progress, checkpoint)
            fail("Invalid range accepted")
        } catch (e: BundleValidationException) {
            assertEquals(BundleFailureCode.DOWNLOAD_SIZE_MISMATCH, e.code)
        }
        assertFalse(checkpoint.partial.exists())
    }

    @Test
    fun `changed validator in partial response is rejected`() = runBlocking {
        val checkpoint = prefix()
        val response =
            Stub(
                206,
                body.copyOfRange(4, 10),
                mapOf("ETag" to "\"two\"", "Content-Range" to "bytes 4-9/10"),
            )
        try {
            RemoteReleaseClient(connectionFactory = { response })
                .download(GameProfile.BA, asset, checkpoint.partial, progress, checkpoint)
            fail("Changed range accepted")
        } catch (e: BundleValidationException) {
            assertEquals(BundleFailureCode.DOWNLOAD_SIZE_MISMATCH, e.code)
        }
        assertFalse(checkpoint.partial.exists())
    }

    @Test
    fun `weak validator restarts an incomplete download`() = runBlocking {
        val checkpoint = prefix()
        checkpoint.record(asset, "W/\"one\"")
        val response = Stub(200, body, emptyMap())
        RemoteReleaseClient(connectionFactory = { response })
            .download(GameProfile.BA, asset, checkpoint.partial, progress, checkpoint)
        assertNull(response.requested["Range"])
        assertArrayEquals(body, checkpoint.partial.readBytes())
    }

    @Test
    fun `complete cache is rehashed and reused without another transfer`() = runBlocking {
        val checkpoint = prefix()
        checkpoint.partial.writeBytes(body)
        val client = RemoteReleaseClient(connectionFactory = { error("Unexpected HTTP transfer") })
        assertEquals(
            hash(body),
            client.download(GameProfile.BA, asset, checkpoint.partial, progress, checkpoint).sha256,
        )
    }

    @Test
    fun `416 clears prefix so next attempt requests complete resource`() = runBlocking {
        val checkpoint = prefix()
        try {
            RemoteReleaseClient(connectionFactory = { Stub(416, byteArrayOf(), emptyMap()) })
                .download(GameProfile.BA, asset, checkpoint.partial, progress, checkpoint)
            fail("416 accepted")
        } catch (e: BundleValidationException) {
            assertEquals(BundleFailureCode.DOWNLOAD_FAILED, e.code)
        }
        assertFalse(checkpoint.partial.exists())
    }

    @Test
    fun `redirect to untrusted host never receives request`() = runBlocking {
        val checkpoint = prefix()
        var calls = 0
        val client =
            RemoteReleaseClient(
                connectionFactory = {
                    calls++
                    Stub(302, byteArrayOf(), mapOf("Location" to "https://example.org/bundle"))
                }
            )
        try {
            client.download(GameProfile.BA, asset, checkpoint.partial, progress, checkpoint)
            fail("Unsafe redirect accepted")
        } catch (e: BundleValidationException) {
            assertEquals(BundleFailureCode.DOWNLOAD_REDIRECT_INVALID, e.code)
        }
        assertEquals(1, calls)
    }

    private fun prefix(): ResumeCheckpoint =
        ResumeCheckpoint(temporary.root, GameProfile.BA).also {
            it.partial.writeBytes(body.copyOfRange(0, 4))
            it.record(asset, "\"one\"")
        }

    @Test
    fun `explicit cancellation propagates without becoming a network failure`() = runBlocking {
        val checkpoint = prefix()
        val response = Stub(200, body, mapOf("ETag" to "\"new\""))
        try {
            RemoteReleaseClient(connectionFactory = { response })
                .download(
                    GameProfile.BA,
                    asset,
                    checkpoint.partial,
                    DownloadProgressSink { _, _ ->
                        throw kotlinx.coroutines.CancellationException("User cancelled")
                    },
                    checkpoint,
                )
            fail("Cancellation ignored")
        } catch (_: kotlinx.coroutines.CancellationException) {}
    }

    private fun hash(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 255)
        }

    private class Stub(
        private val status: Int,
        private val bytes: ByteArray,
        private val headers: Map<String, String>,
        private val failAt: Int? = null,
    ) : HttpURLConnection(URL("https://translate.sakurasaber.com/test")) {
        val requested = mutableMapOf<String, String>()

        override fun setRequestProperty(key: String, value: String) {
            requested[key] = value
        }

        override fun getResponseCode() = status

        override fun getContentLengthLong() = bytes.size.toLong()

        override fun getHeaderField(name: String) = headers[name]

        override fun connect() {}

        override fun disconnect() {}

        override fun usingProxy() = false

        override fun getInputStream(): InputStream {
            val input = ByteArrayInputStream(bytes)
            var read = 0
            return object : InputStream() {
                override fun read(): Int {
                    if (failAt != null && read >= failAt) throw IOException("Disconnected")
                    return input.read().also { if (it >= 0) read++ }
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (failAt != null && read >= failAt) throw IOException("Disconnected")
                    val count =
                        input.read(
                            buffer,
                            offset,
                            if (failAt != null) minOf(length, failAt - read) else length,
                        )
                    if (count > 0) read += count
                    return count
                }
            }
        }
    }
}
