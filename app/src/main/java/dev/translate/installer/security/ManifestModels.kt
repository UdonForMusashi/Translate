package dev.translate.installer.security

data class LocalBundleManifest(
    val schemaVersion: Long,
    val keyId: String,
    val profile: String,
    val profileId: String,
    val packageName: String,
    val destinationDirectory: String,
    val version: String,
    val createdAt: String,
    val fileCount: Long,
    val uncompressedSize: Long,
    val files: List<ManifestFile>,
    val collection: String? = null,
    val author: String? = null,
    val servants: List<VoiceServant>? = null,
)

data class VoiceServant(val id: Long, val name: String, val files: Set<String>)

data class ManifestFile(
    val name: String,
    val archiveEntry: String,
    val destinationDirectory: String?,
    val size: Long,
    val sha256: String,
)

data class SignatureEnvelope(
    val schemaVersion: Long,
    val keyId: String,
    val algorithm: String,
    val signature: ByteArray,
)
