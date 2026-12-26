package dev.translate.installer.data.remote

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dev.translate.installer.BuildConfig
import dev.translate.installer.domain.GameProfile
import dev.translate.installer.security.BundleFailureCode
import dev.translate.installer.security.BundleValidationException
import dev.translate.installer.security.ImportLimits
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class ReleaseAsset(
    val id: Long?,
    val name: String,
    val size: Long,
    val tagName: String,
    val sha256: String? = null,
) {
    val identity: String
        get() = if (sha256 != null) "sha256:$sha256" else "github:$id"
}

data class DownloadResult(val sha256: String, val bytes: Long)

fun interface DownloadProgressSink {
    fun onProgress(processed: Long, total: Long)
}

class RemoteReleaseClient(
    private val limits: ImportLimits = ImportLimits(),
    private val parser: ReleaseMetadataParser = ReleaseMetadataParser(),
    private val connectionFactory: (URL) -> HttpURLConnection = {
        it.openConnection() as HttpURLConnection
    },
) {
    suspend fun latest(profile: GameProfile): ReleaseAsset {
        if (profile.bundleProfile != GameProfile.BA) {
            return fgoCatalog()[profile.bundleProfile] ?: fail(BundleFailureCode.RELEASE_NOT_FOUND)
        }
        val endpoint = URL("$GITHUB_REPOSITORY/releases/latest")
        return fetchMetadata(endpoint, github = true, maximum = MAX_RELEASE_JSON_BYTES) {
            parser.parse(it, limits.maxArchiveBytes)
        }
    }

    suspend fun fgoCatalog(): Map<GameProfile, ReleaseAsset> =
        fetchMetadata(URL("$R2_ORIGIN/v1/catalog.json"), github = false, maximum = MAX_CATALOG_BYTES) {
            parser.parseFgoCatalog(it, limits.maxArchiveBytes)
        }

    private suspend fun <T> fetchMetadata(
        endpoint: URL,
        github: Boolean,
        maximum: Long,
        parse: (ByteArray) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val response =
                    openConnection(
                        endpoint,
                        if (github) GITHUB_JSON_ACCEPT else "application/json",
                        github,
                    )
                connection = response
                when (response.responseCode) {
                    HttpURLConnection.HTTP_OK -> parse(readBounded(response, maximum))
                    HttpURLConnection.HTTP_NOT_FOUND -> fail(BundleFailureCode.RELEASE_NOT_FOUND)
                    HTTP_RATE_LIMITED,
                    HTTP_TOO_MANY_REQUESTS -> fail(BundleFailureCode.RELEASE_RATE_LIMITED)
                    else -> fail(BundleFailureCode.RELEASE_REQUEST_FAILED)
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: BundleValidationException) {
                throw exception
            } catch (exception: IOException) {
                fail(BundleFailureCode.NETWORK_UNAVAILABLE, exception)
            } catch (exception: RuntimeException) {
                fail(BundleFailureCode.RELEASE_RESPONSE_INVALID, exception)
            } finally {
                connection?.disconnect()
            }
        }

    suspend fun download(
        profile: GameProfile,
        asset: ReleaseAsset,
        destination: File,
        progress: DownloadProgressSink,
        checkpoint: ResumeCheckpoint? = null,
    ): DownloadResult =
        withContext(Dispatchers.IO) {
            val github = profile.bundleProfile == GameProfile.BA
            val endpoint = downloadEndpoint(profile.bundleProfile, asset)
            val validator = checkpoint?.prepare(asset)
            val offset =
                if (checkpoint != null && destination == checkpoint.partial && destination.isFile)
                    destination.length()
                else 0L
            if (offset == asset.size) {
                val result = DownloadResult(hashFile(destination), offset)
                verifyDownloadHash(asset, result, destination, checkpoint)
                progress.onProgress(offset, asset.size)
                return@withContext result
            }
            val connection =
                try {
                    openAsset(endpoint, offset, validator, github)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: BundleValidationException) {
                    throw exception
                } catch (exception: IOException) {
                    fail(BundleFailureCode.NETWORK_UNAVAILABLE, exception)
                } catch (exception: RuntimeException) {
                    fail(BundleFailureCode.DOWNLOAD_FAILED, exception)
                }
            try {
                val resumed =
                    offset > 0 && connection.responseCode == HttpURLConnection.HTTP_PARTIAL
                if (connection.responseCode == 416) {
                    checkpoint?.clear()
                    fail(BundleFailureCode.DOWNLOAD_FAILED)
                }
                val returnedTag = connection.getHeaderField("ETag")
                if (resumed && returnedTag != null && returnedTag != validator) {
                    checkpoint?.clear()
                    fail(BundleFailureCode.DOWNLOAD_SIZE_MISMATCH)
                }
                if (
                    connection.responseCode == HttpURLConnection.HTTP_PARTIAL &&
                        (!resumed ||
                            !validContentRange(
                                connection.getHeaderField("Content-Range"),
                                offset,
                                asset.size,
                            ))
                ) {
                    checkpoint?.clear()
                    fail(BundleFailureCode.DOWNLOAD_SIZE_MISMATCH)
                }
                val start = if (resumed) offset else 0L
                val contentLength = connection.contentLengthLong
                if (
                    contentLength > limits.maxArchiveBytes ||
                        contentLength >= 0 && contentLength != asset.size - start
                ) {
                    checkpoint?.clear()
                    fail(BundleFailureCode.DOWNLOAD_SIZE_MISMATCH)
                }
                if (!resumed && destination.exists()) FileOutputStream(destination).use {}
                checkpoint?.record(
                    asset,
                    connection.getHeaderField("ETag")?.takeIf(::strongETag)
                        ?: validator.takeIf { resumed },
                )
                downloadBody(connection, destination, asset.size, progress, start).also {
                    verifyDownloadHash(asset, it, destination, checkpoint)
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: BundleValidationException) {
                throw exception
            } catch (exception: IOException) {
                fail(BundleFailureCode.NETWORK_UNAVAILABLE, exception)
            } catch (exception: RuntimeException) {
                fail(BundleFailureCode.DOWNLOAD_FAILED, exception)
            } finally {
                connection.disconnect()
            }
        }

    private fun downloadEndpoint(profile: GameProfile, asset: ReleaseAsset): URL {
        if (asset.size !in 1..limits.maxArchiveBytes) fail(BundleFailureCode.RELEASE_ASSET_INVALID)
        if (profile == GameProfile.BA) {
            val id = asset.id ?: fail(BundleFailureCode.RELEASE_ASSET_INVALID)
            if (id <= 0 || asset.sha256 != null) fail(BundleFailureCode.RELEASE_ASSET_INVALID)
            return URL("$GITHUB_REPOSITORY/releases/assets/$id")
        }
        val hash = asset.sha256 ?: fail(BundleFailureCode.RELEASE_ASSET_INVALID)
        if (
            asset.id != null || !SHA256.matches(hash) ||
                asset.name != fgoFilename(profile, asset.tagName)
        ) {
            fail(BundleFailureCode.RELEASE_ASSET_INVALID)
        }
        return URL(R2_ORIGIN + fgoDownloadPath(profile, hash))
    }

    private fun verifyDownloadHash(
        asset: ReleaseAsset,
        result: DownloadResult,
        destination: File,
        checkpoint: ResumeCheckpoint?,
    ) {
        if (asset.sha256 == null || asset.sha256 == result.sha256) return
        if (checkpoint != null && destination == checkpoint.partial) checkpoint.clear()
        else destination.delete()
        fail(BundleFailureCode.DOWNLOAD_HASH_MISMATCH)
    }

    private suspend fun openAsset(
        initial: URL,
        offset: Long,
        validator: String?,
        github: Boolean,
    ): HttpURLConnection {
        var current = initial
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            coroutineContext.ensureActive()
            val connection =
                openConnection(current, if (github) GITHUB_BINARY_ACCEPT else "application/zip", github)
            if (offset > 0 && validator != null) {
                connection.setRequestProperty("Range", "bytes=$offset-")
                connection.setRequestProperty("If-Range", validator)
            }
            val status =
                try {
                    connection.responseCode
                } catch (exception: IOException) {
                    connection.disconnect()
                    throw exception
                }
            when (status) {
                HttpURLConnection.HTTP_OK,
                HttpURLConnection.HTTP_PARTIAL,
                416 -> return connection
                HttpURLConnection.HTTP_MOVED_PERM,
                HttpURLConnection.HTTP_MOVED_TEMP,
                HTTP_SEE_OTHER,
                HTTP_TEMPORARY_REDIRECT,
                HTTP_PERMANENT_REDIRECT -> {
                    val location = connection.getHeaderField("Location")
                    connection.disconnect()
                    if (!github || redirectCount >= MAX_REDIRECTS || location.isNullOrBlank()) {
                        fail(BundleFailureCode.DOWNLOAD_REDIRECT_INVALID)
                    }
                    current = URL(current, location)
                    validateRemoteUrl(current)
                }
                HttpURLConnection.HTTP_NOT_FOUND -> {
                    connection.disconnect()
                    fail(BundleFailureCode.RELEASE_ASSET_INVALID)
                }
                HTTP_RATE_LIMITED,
                HTTP_TOO_MANY_REQUESTS -> {
                    connection.disconnect()
                    fail(BundleFailureCode.RELEASE_RATE_LIMITED)
                }
                else -> {
                    connection.disconnect()
                    fail(BundleFailureCode.DOWNLOAD_FAILED)
                }
            }
        }
        fail(BundleFailureCode.DOWNLOAD_REDIRECT_INVALID)
    }

    private suspend fun downloadBody(
        connection: HttpURLConnection,
        destination: File,
        expectedSize: Long,
        progress: DownloadProgressSink,
        offset: Long,
    ): DownloadResult {
        val digest = MessageDigest.getInstance("SHA-256")
        if (offset > 0)
            destination.inputStream().buffered().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    coroutineContext.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
        var processed = offset
        progress.onProgress(processed, expectedSize)
        var lastProgressAtNanos = 0L
        BufferedInputStream(connection.inputStream).use { input ->
            FileOutputStream(destination, offset > 0).use { fileOutput ->
                BufferedOutputStream(fileOutput).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        coroutineContext.ensureActive()
                        if (read < 0) break
                        if (read == 0) continue
                        processed += read
                        if (processed > expectedSize || processed > limits.maxArchiveBytes) {
                            fail(BundleFailureCode.DOWNLOAD_SIZE_MISMATCH)
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        val now = System.nanoTime()
                        if (
                            processed == expectedSize ||
                                now - lastProgressAtNanos >= PROGRESS_INTERVAL_NANOS
                        ) {
                            lastProgressAtNanos = now
                            progress.onProgress(processed, expectedSize)
                        }
                    }
                    output.flush()
                    fileOutput.fd.sync()
                }
            }
        }
        if (processed != expectedSize) fail(BundleFailureCode.DOWNLOAD_SIZE_MISMATCH)
        return DownloadResult(digest.digest().toHex(), processed)
    }

    private fun openConnection(url: URL, accept: String, github: Boolean): HttpURLConnection {
        validateRemoteUrl(url, if (github) GITHUB_HOSTS else setOf(R2_HOST))
        return connectionFactory(url).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            doInput = true
            setRequestProperty("Accept", accept)
            if (github) setRequestProperty("X-GitHub-Api-Version", API_VERSION)
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept-Encoding", "identity")
        }
    }

    private suspend fun readBounded(connection: HttpURLConnection, maximum: Long): ByteArray {
        val declared = connection.contentLengthLong
        if (declared > maximum) fail(BundleFailureCode.RELEASE_RESPONSE_INVALID)
        val output = ByteArrayOutputStream()
        BufferedInputStream(connection.inputStream).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                coroutineContext.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                total += read
                if (total > maximum) fail(BundleFailureCode.RELEASE_RESPONSE_INVALID)
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    }

    private fun ByteArray.toHex(): String =
        joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private suspend fun hashFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                coroutineContext.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHex()
    }

    private companion object {
        const val GITHUB_REPOSITORY = "https://api.github.com/repos/UdonForMusashi/content-ba"
        const val API_VERSION = "2022-11-28"
        val USER_AGENT = "FateCafe/${BuildConfig.VERSION_NAME}"
        const val GITHUB_JSON_ACCEPT = "application/vnd.github+json"
        const val GITHUB_BINARY_ACCEPT = "application/octet-stream"
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_REDIRECTS = 5
        const val PROGRESS_INTERVAL_NANOS = 250_000_000L
        const val HTTP_SEE_OTHER = 303
        const val HTTP_TEMPORARY_REDIRECT = 307
        const val HTTP_PERMANENT_REDIRECT = 308
        const val HTTP_RATE_LIMITED = 403
        const val HTTP_TOO_MANY_REQUESTS = 429
    }
}

class ReleaseMetadataParser {
    fun parse(bytes: ByteArray, maxArchiveBytes: Long): ReleaseAsset =
        parseJson(bytes, MAX_RELEASE_JSON_BYTES) { reader ->
            var tagName: String? = null
            var assets: List<ParsedAsset>? = null
            reader.readObject { name ->
                when (name) {
                    "tag_name" -> tagName = reader.readLimitedString(MAX_TAG_LENGTH)
                    "assets" -> assets = reader.readAssets()
                    else -> reader.skipValue()
                }
            }
            val tag = tagName ?: invalid()
            if (!SAFE_TAG_NAME.matches(tag)) invalid()
            val releaseAssets = assets ?: invalid()
            if (releaseAssets.size != 1) invalidAsset()
            val asset = releaseAssets.single()
            if (
                asset.id <= 0 ||
                    asset.size !in 1..maxArchiveBytes ||
                    asset.state != "uploaded" ||
                    !SAFE_ZIP_NAME.matches(asset.name)
            ) {
                invalidAsset()
            }
            ReleaseAsset(asset.id, asset.name, asset.size, tag)
        }

    fun parseFgoCatalog(bytes: ByteArray, maxArchiveBytes: Long): Map<GameProfile, ReleaseAsset> =
        parseJson(bytes, MAX_CATALOG_BYTES) { reader ->
            var schema: Long? = null
            var packages: Map<GameProfile, ReleaseAsset>? = null
            reader.readObject { name ->
                when (name) {
                    "schema" -> schema = reader.readUnsignedLong()
                    "packages" -> {
                        val entries = mutableMapOf<GameProfile, ReleaseAsset>()
                        reader.readObject { region ->
                            when (region) {
                                "na" ->
                                    entries[GameProfile.NA] = reader.readFgoAsset(GameProfile.NA, maxArchiveBytes)
                                "jp" ->
                                    entries[GameProfile.JP] = reader.readFgoAsset(GameProfile.JP, maxArchiveBytes)
                                else -> reader.skipValue()
                            }
                        }
                        packages = entries
                    }
                    else -> reader.skipValue()
                }
            }
            if (schema != 1L) invalid()
            packages ?: invalid()
        }

    private fun JsonReader.readFgoAsset(profile: GameProfile, maxArchiveBytes: Long): ReleaseAsset {
        var version: String? = null
        var filename: String? = null
        var size: Long? = null
        var sha256: String? = null
        var download: String? = null
        readObject { name ->
            when (name) {
                "version" -> version = readLimitedString(8)
                "filename" -> filename = readLimitedString(MAX_ASSET_NAME_LENGTH)
                "size" -> size = readUnsignedLong()
                "sha256" -> sha256 = readLimitedString(64)
                "download" -> download = readLimitedString(MAX_ASSET_NAME_LENGTH)
                else -> skipValue()
            }
        }
        val date = version ?: invalidAsset()
        val hash = sha256 ?: invalidAsset()
        val bytes = size ?: invalidAsset()
        val name = filename ?: invalidAsset()
        if (
            !DAILY_VERSION.matches(date) || bytes !in 1..maxArchiveBytes ||
                !SHA256.matches(hash) || name != fgoFilename(profile, date) ||
                download != fgoDownloadPath(profile, hash)
        ) {
            invalidAsset()
        }
        try {
            if (LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE).year == 0) invalidAsset()
        } catch (_: DateTimeParseException) {
            invalidAsset()
        }
        return ReleaseAsset(null, name, bytes, date, hash)
    }

    private fun <T> parseJson(bytes: ByteArray, maxBytes: Long, read: (JsonReader) -> T): T {
        if (bytes.isEmpty() || bytes.size > maxBytes) invalid()
        return try {
            JsonReader(InputStreamReader(ByteArrayInputStream(bytes), StandardCharsets.UTF_8))
                .use { reader ->
                    reader.setStrictness(Strictness.STRICT)
                    val value = read(reader)
                    if (reader.peek() != JsonToken.END_DOCUMENT) invalid()
                    value
                }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: BundleValidationException) {
            throw exception
        } catch (exception: Exception) {
            fail(BundleFailureCode.RELEASE_RESPONSE_INVALID, exception)
        }
    }

    private fun JsonReader.readAssets(): List<ParsedAsset> {
        if (peek() != JsonToken.BEGIN_ARRAY) invalid()
        beginArray()
        val assets = mutableListOf<ParsedAsset>()
        while (hasNext()) {
            if (assets.size >= MAX_ASSETS) invalidAsset()
            assets += readAsset()
        }
        endArray()
        return assets
    }

    private fun JsonReader.readAsset(): ParsedAsset {
        var id: Long? = null
        var name: String? = null
        var size: Long? = null
        var state: String? = null
        readObject { field ->
            when (field) {
                "id" -> id = readUnsignedLong()
                "name" -> name = readLimitedString(MAX_ASSET_NAME_LENGTH)
                "size" -> size = readUnsignedLong()
                "state" -> state = readLimitedString(MAX_STATE_LENGTH)
                else -> skipValue()
            }
        }
        return ParsedAsset(
            id = id ?: invalid(),
            name = name ?: invalid(),
            size = size ?: invalid(),
            state = state ?: invalid(),
        )
    }

    private inline fun JsonReader.readObject(readField: (String) -> Unit) {
        if (peek() != JsonToken.BEGIN_OBJECT) invalid()
        beginObject()
        val seen = mutableSetOf<String>()
        while (hasNext()) {
            val name = nextName()
            if (!seen.add(name)) invalid()
            readField(name)
        }
        endObject()
    }

    private fun JsonReader.readLimitedString(maxLength: Int): String {
        if (peek() != JsonToken.STRING) invalid()
        val value = nextString()
        if (value.isEmpty() || value.length > maxLength || value.indexOf('\u0000') >= 0) invalid()
        return value
    }

    private fun JsonReader.readUnsignedLong(): Long {
        if (peek() != JsonToken.NUMBER) invalid()
        val value = nextString()
        if (!UNSIGNED_INTEGER.matches(value)) invalid()
        return value.toLongOrNull() ?: invalid()
    }

    private fun invalid(): Nothing = fail(BundleFailureCode.RELEASE_RESPONSE_INVALID)

    private fun invalidAsset(): Nothing = fail(BundleFailureCode.RELEASE_ASSET_INVALID)

    private data class ParsedAsset(
        val id: Long,
        val name: String,
        val size: Long,
        val state: String,
    )

    private companion object {
        const val MAX_ASSETS = 32
        const val MAX_TAG_LENGTH = 128
        const val MAX_ASSET_NAME_LENGTH = 128
        const val MAX_STATE_LENGTH = 32
        val UNSIGNED_INTEGER = Regex("0|[1-9][0-9]*")
        val SAFE_TAG_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        val SAFE_ZIP_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,123}\\.zip", RegexOption.IGNORE_CASE)
    }
}

internal fun validateRemoteUrl(url: URL, allowedHosts: Set<String> = GITHUB_HOSTS) {
    val uri =
        try {
            URI(url.toString())
        } catch (exception: Exception) {
            fail(BundleFailureCode.DOWNLOAD_REDIRECT_INVALID, exception)
        }
    val host = uri.host?.lowercase() ?: fail(BundleFailureCode.DOWNLOAD_REDIRECT_INVALID)
    if (
        uri.scheme != "https" ||
            uri.userInfo != null ||
            uri.fragment != null ||
            uri.port !in listOf(-1, 443) ||
            host !in allowedHosts
    ) {
        fail(BundleFailureCode.DOWNLOAD_REDIRECT_INVALID)
    }
}

private fun fail(code: BundleFailureCode, cause: Throwable? = null): Nothing =
    throw BundleValidationException(code, cause)

private const val R2_HOST = "translate.sakurasaber.com"
private const val R2_ORIGIN = "https://$R2_HOST"
private const val MAX_RELEASE_JSON_BYTES = 1L * 1024 * 1024
private const val MAX_CATALOG_BYTES = 64L * 1024
private val GITHUB_HOSTS = setOf("api.github.com", "release-assets.githubusercontent.com")
private val DAILY_VERSION = Regex("[0-9]{8}")
internal val SHA256 = Regex("[0-9a-f]{64}")

private fun fgoFilename(profile: GameProfile, date: String) =
    "content-${profile.name.lowercase()}-$date.zip"

private fun fgoDownloadPath(profile: GameProfile, sha256: String) =
    "/v1/${profile.name.lowercase()}/$sha256.zip"
