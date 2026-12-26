package dev.translate.installer.data.remote

import dev.translate.installer.audit.MessageCode
import dev.translate.installer.audit.OperationPhase
import dev.translate.installer.audit.OperationStatus
import dev.translate.installer.audit.TransactionEventEmitter
import dev.translate.installer.data.importer.BundleSourceResult
import dev.translate.installer.data.importer.BundleStager
import dev.translate.installer.data.importer.ImportedBundle
import dev.translate.installer.domain.GameProfile
import dev.translate.installer.security.BundleFailureCode
import dev.translate.installer.security.BundleValidationException
import dev.translate.installer.security.ImportLimits
import dev.translate.installer.security.ensureSufficientStorage
import java.io.File

data class RemoteImportedBundle(
    private val staged: ImportedBundle,
    val releaseAsset: ReleaseAsset,
) {
    val verifiedBundle
        get() = staged.verifiedBundle

    val archiveSha256
        get() = staged.archiveSha256

    val sourceDisplayName
        get() = staged.sourceDisplayName

    fun isCurrent(latest: ReleaseAsset): Boolean =
        releaseAsset == latest &&
            verifiedBundle.archiveFile.isFile &&
            verifiedBundle.archiveFile.length() == latest.size
}

class RemoteBundleImporter(
    private val client: RemoteReleaseClient,
    private val stager: BundleStager,
    private val limits: ImportLimits = ImportLimits(),
    private val transport:
        (suspend (GameProfile, ReleaseAsset, File, DownloadProgressSink) -> BundleSourceResult)? =
        null,
) {
    suspend fun import(
        transactionId: String,
        selectedProfile: GameProfile,
        events: TransactionEventEmitter,
    ): RemoteImportedBundle {
        val asset = latest(selectedProfile, events)
        return download(transactionId, selectedProfile, asset, events)
    }

    suspend fun latest(
        selectedProfile: GameProfile,
        events: TransactionEventEmitter,
    ): ReleaseAsset {
        events.emit(
            phase = OperationPhase.DOWNLOAD,
            status = OperationStatus.STARTED,
            messageCode = MessageCode.RELEASE_LOOKUP_STARTED,
        )
        val asset = client.latest(selectedProfile)
        events.emit(
            phase = OperationPhase.DOWNLOAD,
            status = OperationStatus.SUCCEEDED,
            messageCode = MessageCode.RELEASE_LOOKUP_SUCCEEDED,
            fileRelativePath = asset.tagName,
            bytesTotal = asset.size,
        )
        return asset
    }

    suspend fun download(
        transactionId: String,
        selectedProfile: GameProfile,
        asset: ReleaseAsset,
        events: TransactionEventEmitter,
    ): RemoteImportedBundle {
        val staged =
            stager.stage(
                transactionId,
                selectedProfile,
                events,
                expectedVersion = asset.tagName.takeIf { asset.sha256 != null },
            ) { partial ->
                ensureSufficientStorage(
                    directory = partial.parentFile ?: partial,
                    requiredBytes = asset.size,
                    limits = limits,
                )
                events.emit(
                    phase = OperationPhase.DOWNLOAD,
                    status = OperationStatus.STARTED,
                    messageCode = MessageCode.DOWNLOAD_STARTED,
                    fileRelativePath = asset.name,
                    bytesTotal = asset.size,
                )
                val progress = DownloadProgressSink { processed, total ->
                    events.emit(
                        phase = OperationPhase.DOWNLOAD,
                        status = OperationStatus.PROGRESS,
                        messageCode = MessageCode.DOWNLOAD_PROGRESS,
                        fileRelativePath = asset.name,
                        bytesProcessed = processed,
                        bytesTotal = total,
                    )
                }
                val transported = transport?.invoke(selectedProfile, asset, partial, progress)
                val result =
                    if (transported != null) DownloadResult(transported.sha256, partial.length())
                    else
                        client.download(
                            profile = selectedProfile,
                            asset = asset,
                            destination = partial,
                            progress = progress,
                        )
                if (asset.sha256 != null && asset.sha256 != result.sha256) {
                    throw BundleValidationException(BundleFailureCode.DOWNLOAD_HASH_MISMATCH)
                }
                events.emit(
                    phase = OperationPhase.DOWNLOAD,
                    status = OperationStatus.SUCCEEDED,
                    messageCode = MessageCode.DOWNLOAD_SUCCEEDED,
                    fileRelativePath = asset.name,
                    bytesProcessed = result.bytes,
                    bytesTotal = asset.size,
                )
                BundleSourceResult(result.sha256, asset.name)
            }
        return RemoteImportedBundle(staged, asset)
    }
}
