package dev.translate.installer.data.remote

import dev.translate.installer.domain.GameProfile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files

/** Untrusted transport cache only. These bytes still go through signature and file verification. */
class ResumeCheckpoint(root: File, profile: GameProfile) {
    private val directory = File(root, profile.bundleProfile.profileId)
    val partial = File(directory, "bundle.partial")
    private val metadata = File(directory, "identity")

    init {
        check(root.isDirectory || root.mkdirs() || root.isDirectory)
        check(!Files.isSymbolicLink(root.toPath()))
        check(directory.isDirectory || directory.mkdir() || directory.isDirectory)
        check(!Files.isSymbolicLink(directory.toPath()))
        check(directory.canonicalFile.parentFile == root.canonicalFile)
    }

    fun prepare(asset: ReleaseAsset): String? {
        val storedTag =
            runCatching {
                    if (
                        !metadata.isFile ||
                            metadata.length() > 2048 ||
                            Files.isSymbolicLink(metadata.toPath()) ||
                            Files.isSymbolicLink(partial.toPath())
                    )
                        return@runCatching null
                    DataInputStream(metadata.inputStream().buffered()).use { input ->
                        if (
                            input.readLong() != (asset.id ?: 0L) ||
                                input.readUTF() != asset.name ||
                                input.readLong() != asset.size ||
                                input.readUTF() != asset.tagName
                        ) return@use null
                        val tag = input.readUTF()
                        if (asset.sha256 != null && input.readUTF() != asset.sha256) return@use null
                        tag.takeIf { input.read() == -1 }
                    }
                }
                .getOrNull()
        val validator = storedTag?.takeIf(::strongETag)
        if (
            storedTag == null ||
                !partial.isFile ||
                partial.length() > asset.size ||
                (partial.length() < asset.size && validator == null)
        ) {
            clear()
            return null
        }
        return validator
    }

    fun record(asset: ReleaseAsset, etag: String?) {
        val temporary = File(directory, "identity.tmp")
        DataOutputStream(temporary.outputStream().buffered()).use {
            it.writeLong(asset.id ?: 0L)
            it.writeUTF(asset.name)
            it.writeLong(asset.size)
            it.writeUTF(asset.tagName)
            it.writeUTF(etag?.takeIf(::strongETag).orEmpty())
            asset.sha256?.let(it::writeUTF)
        }
        check(!metadata.exists() || metadata.delete())
        check(temporary.renameTo(metadata))
    }

    fun clear() {
        check(!partial.exists() || partial.delete())
        check(!metadata.exists() || metadata.delete())
    }
}

internal fun strongETag(value: String): Boolean =
    value.length in 2..512 &&
        value.startsWith('"') &&
        value.endsWith('"') &&
        value.none { it == '\r' || it == '\n' }

internal fun validContentRange(header: String?, offset: Long, total: Long): Boolean {
    val match =
        Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(header.orEmpty()) ?: return false
    val start = match.groupValues[1].toLongOrNull()
    val end = match.groupValues[2].toLongOrNull()
    val size = match.groupValues[3].toLongOrNull()
    return start == offset && end == total - 1 && size == total
}
