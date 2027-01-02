package dev.translate.installer.privileged

import dev.translate.installer.domain.GameProfile
import dev.translate.installer.domain.ProfileContentPolicy
import dev.translate.installer.domain.decodeTechnical
import dev.translate.installer.io.FileReplacementMode
import dev.translate.installer.io.isStorageFeatureUnsupported
import dev.translate.installer.io.moveReplacingCompatible
import dev.translate.installer.io.syncFileCompatible
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.FileSystemException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest

internal data class PrivilegedProfile(
    val code: Int,
    val packageName: String,
    val destinationRelativeDirectory: String,
    val contentPolicy: ProfileContentPolicy,
)

internal object PrivilegedProfiles {
    val JP = GameProfile.JP.toPrivilegedProfile(1)
    val NA = GameProfile.NA.toPrivilegedProfile(2)
    val BA = GameProfile.BA.toPrivilegedProfile(3)
    val BETTER_JP = GameProfile.BETTER_JP.toPrivilegedProfile(4)
    val BETTER_NA = GameProfile.BETTER_NA.toPrivilegedProfile(5)
    val DUB_JP = GameProfile.DUB_JP.toPrivilegedProfile(6)
    val DUB_NA = GameProfile.DUB_NA.toPrivilegedProfile(7)
    val BETTER_DUB_JP = GameProfile.BETTER_DUB_JP.toPrivilegedProfile(8)
    val BETTER_DUB_NA = GameProfile.BETTER_DUB_NA.toPrivilegedProfile(9)

    fun fromCode(code: Int): PrivilegedProfile = when (code) {
        JP.code -> JP
        NA.code -> NA
        BA.code -> BA
        BETTER_JP.code -> BETTER_JP
        BETTER_NA.code -> BETTER_NA
        DUB_JP.code -> DUB_JP
        DUB_NA.code -> DUB_NA
        BETTER_DUB_JP.code -> BETTER_DUB_JP
        BETTER_DUB_NA.code -> BETTER_DUB_NA
        else -> throw InstallEngineException(InstallError.INVALID_PROFILE)
    }

    private fun GameProfile.toPrivilegedProfile(code: Int) = PrivilegedProfile(
        code = code,
        packageName = packageName,
        destinationRelativeDirectory = destinationRelativeDirectory,
        contentPolicy = contentPolicy,
    )
}

internal enum class InstallError(val serviceCode: Int) {
    INVALID_CALLER(1),
    INVALID_PROFILE(2),
    INVALID_FILE_NAME(3),
    TARGET_UNAVAILABLE(4),
    TARGET_UNSAFE(5),
    TARGET_NOT_WRITABLE(6),
    SOURCE_SIZE_MISMATCH(7),
    SOURCE_HASH_MISMATCH(8),
    IO_FAILURE(9),
    INSUFFICIENT_STORAGE(10),
    TARGET_FILE_MISSING(11),
    TARGET_CHANGED(12),
    RECEIPT_INVALID(13),
    VOICE_BACKUP_INVALID(14),
}

internal class InstallEngineException(
    val error: InstallError,
    cause: Throwable? = null,
) : Exception(error.name, cause)

internal fun interface InstallProgress {
    fun report(phase: Int, fileName: String, processed: Long, total: Long)
}

internal data class PrivilegedInstalledFile(
    val name: String,
    val size: Long,
    val sha256: String,
)

internal class TransactionalFileOperations(
    val sync: (FileChannel) -> Unit = { it.force(true) },
    val atomicMove: (Path, Path) -> Unit = { source, destination ->
        Files.move(
            source,
            destination,
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    },
    val replacementMove: (Path, Path) -> Unit = { source, destination ->
        Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
    },
    val replacementCopy: (Path, Path) -> Unit = { source, destination ->
        Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING)
    },
)

internal class TransactionalFileEngine(
    private val rootResolver: (PrivilegedProfile) -> File,
    private val usableSpaceProvider: (File) -> Long = { it.usableSpace },
    private val fileOperations: TransactionalFileOperations = TransactionalFileOperations(),
) {
    @Synchronized
    fun probe(
        profile: PrivilegedProfile,
        requiredBytes: Long,
        requiredFileNames: List<String> = emptyList(),
    ) = guarded {
        validateRequiredFileNames(profile, requiredFileNames)
        val root = requireRoot(profile)
        cleanupManagedArtifacts(profile, root)
        var existingSize = 0L
        requiredFileNames.forEach { name ->
            if (!profile.contentPolicy.mayCreateMissingFile(name)) {
                val target = safeChild(requireTargetDirectory(profile, root, name), name)
                requireExistingRegularFile(target)
                if (profile.contentPolicy == ProfileContentPolicy.FGO_DUBBING) {
                    if (target.length() !in 1..MAX_FILE_BYTES) unsafe()
                    existingSize += target.length()
                }
            }
        }
        if (profile.contentPolicy == ProfileContentPolicy.FGO_DUBBING &&
            requiredFileNames.isNotEmpty() && existingSize != requiredBytes
        ) throw InstallEngineException(InstallError.TARGET_CHANGED)
        ensureSpace(root, requiredBytes + existingSize, reclaimableBytes = 0)
    }

    @Synchronized
    fun installFile(
        profile: PrivilegedProfile,
        fileName: String,
        input: FileInputStream,
        expectedSize: Long,
        expectedSha256: String,
        progress: InstallProgress,
    ) = guarded {
        val record = validateRecord(profile, fileName, expectedSize, expectedSha256)
        val root = requireRoot(profile)
        cleanupManagedArtifacts(profile, root)
        val targetDirectory = requireTargetDirectory(profile, root, record.name)
        val target = safeChild(targetDirectory, record.name)
        val targetExisted = Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)
        if (targetExisted) {
            requireExistingRegularFile(target)
        } else if (!profile.contentPolicy.mayCreateMissingFile(record.name)) {
            throw InstallEngineException(InstallError.TARGET_FILE_MISSING)
        }
        ensureSpace(targetDirectory, record.size, reclaimableBytes = 0)

        val originalHash = if (profile.contentPolicy == ProfileContentPolicy.FGO_DUBBING) {
            if (target.length() != record.size) throw InstallEngineException(InstallError.TARGET_CHANGED)
            sha256(target)
        } else null
        verifySource(input, record)
        input.channel.position(0)

        val temporary = safeChild(targetDirectory, atomicTemporaryName(record.name))
        deleteManagedTemporary(temporary)
        val targetPermissions = if (targetExisted) readPosixPermissions(target) else null
        try {
            FileChannel.open(
                temporary.toPath(),
                StandardOpenOption.WRITE,
                StandardOpenOption.CREATE_NEW,
                LinkOption.NOFOLLOW_LINKS,
            ).use { output ->
                copyVerifiedSource(input.channel, output, record, progress)
                syncFileCompatible(output, fileOperations.sync)
            }
            verifyTarget(temporary, record)
            targetPermissions?.let { applyPosixPermissions(temporary, it) }

            if (targetExisted) {
                requireExistingRegularFile(target)
            } else if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                unsafe()
            }
            val previousBank = originalHash?.let { expected ->
                if (sha256(target) != expected) throw InstallEngineException(InstallError.TARGET_CHANGED)
                saveVoiceBackup(target, record, expected)
            }
            val replacementMode = moveReplacingCompatible(
                source = temporary.toPath(),
                destination = target.toPath(),
                atomicMove = fileOperations.atomicMove,
                replacementMove = fileOperations.replacementMove,
                replacementCopy = if (profile.contentPolicy != ProfileContentPolicy.BLUE_ARCHIVE_DATABASE) {
                    { source, destination ->
                        copyReplacingWithRollback(
                            profile = profile,
                            root = targetDirectory,
                            source = source,
                            destination = destination,
                            record = record,
                            targetExisted = targetExisted,
                            targetPermissions = targetPermissions,
                        )
                    }
                } else {
                    null
                },
            )
            verifyTarget(target, record)
            previousBank?.let(::deleteManagedTemporary)
            if (replacementMode == FileReplacementMode.REPLACEMENT_COPY) {
                deleteManagedTemporary(temporary)
            }
        } catch (exception: Exception) {
            deleteManagedTemporary(temporary)
            throw exception
        }
    }

    @Synchronized
    fun verifyInstalled(profile: PrivilegedProfile, records: List<PrivilegedInstalledFile>) = guarded {
        validateRecords(profile, records)
        val root = requireRoot(profile)
        cleanupManagedArtifacts(profile, root)
        records.forEach { record ->
            val target = safeChild(
                requireTargetDirectory(profile, root, record.name),
                record.name,
            )
            requireExistingRegularFile(target)
            verifyTarget(target, record)
        }
    }

    @Synchronized
    fun uninstall(
        profile: PrivilegedProfile,
        records: List<PrivilegedInstalledFile>,
        progress: InstallProgress,
    ) = guarded {
        validateRecords(profile, records, allowAlternatives = true)
        val root = requireRoot(profile)
        cleanupManagedArtifacts(profile, root)

        val recordsByName = records.groupBy { it.name }

        // Check the entire restore set before changing the first file. In particular,
        // a missing backup for the last bank must leave all three voices installed.
        val removable = mutableMapOf<String, PrivilegedInstalledFile>()
        recordsByName.forEach { (name, alternatives) ->
            val target = safeChild(requireTargetDirectory(profile, root, name), name)
            if (target.exists()) {
                requireExistingRegularFile(target)
                val match = alternatives.firstOrNull { targetMatches(target, it) } ?: return@forEach
                if (profile.contentPolicy == ProfileContentPolicy.FGO_DUBBING) {
                    requireVoiceBackup(target, match)
                }
                removable[name] = match
            }
        }

        recordsByName.forEach { (name, alternatives) ->
            val target = safeChild(requireTargetDirectory(profile, root, name), name)
            val matched = removable[name]
            if (matched != null && target.exists()) {
                requireExistingRegularFile(target)
                if (targetMatches(target, matched)) {
                    if (profile.contentPolicy == ProfileContentPolicy.FGO_DUBBING) {
                        restoreVoiceBackup(profile, target, matched)
                    } else if (!target.delete()) io()
                }
            }
            val progressSize = alternatives.maxOf { it.size }
            progress.report(PHASE_UNINSTALL, name, progressSize, progressSize)
        }
    }

    // Bind a backup to the exact bank it replaces. A game update must never be
    // overwritten by the backup associated with an earlier dubbing.
    private fun voiceBackup(target: File, installedHash: String): File? {
        val prefix = ".fate-cafe-voice-${target.name}-$installedHash-"
        val root = target.parentFile ?: unsafe()
        val candidates = (root.list() ?: io()).filter { name ->
            name.startsWith(prefix) && name.endsWith(".bak") &&
                SHA_256.matches(name.removePrefix(prefix).removeSuffix(".bak"))
        }
        if (candidates.size > 1) throw InstallEngineException(InstallError.VOICE_BACKUP_INVALID)
        val name = candidates.singleOrNull() ?: return null
        return safeChild(root, name).also {
            val digest = name.removePrefix(prefix).removeSuffix(".bak")
            requireExistingRegularFile(it)
            if (!matchesSnapshot(it, FileSnapshot(target.length(), digest))) {
                throw InstallEngineException(InstallError.VOICE_BACKUP_INVALID)
            }
        }
    }

    private fun requireVoiceBackup(target: File, installed: PrivilegedInstalledFile): File =
        voiceBackup(target, installed.sha256) ?: throw InstallEngineException(InstallError.VOICE_BACKUP_INVALID)

    private fun saveVoiceBackup(target: File, record: PrivilegedInstalledFile, current: String): File? {
        if (target.length() != record.size) throw InstallEngineException(InstallError.TARGET_CHANGED)
        val root = target.parentFile ?: unsafe()
        val previous = voiceBackup(target, current)
        if (current == record.sha256 && previous != null) return null
        val source = previous ?: target
        val originalHash = if (previous == null) current else sha256(source)
        val backup = safeChild(root, ".fate-cafe-voice-${target.name}-${record.sha256}-$originalHash.bak")
        val existing = voiceBackup(target, record.sha256)
        if (existing == backup) return previous
        ensureSpace(root, record.size * 2, reclaimableBytes = 0)
        val temp = safeChild(root, ".fate-cafe-voice-${target.name}.partial")
        deleteManagedTemporary(temp)
        try {
            Files.copy(source.toPath(), temp.toPath())
            verifySnapshot(temp, FileSnapshot(record.size, originalHash))
            FileChannel.open(temp.toPath(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use {
                syncFileCompatible(it, fileOperations.sync)
            }
            if (sha256(target) != current) throw InstallEngineException(InstallError.TARGET_CHANGED)
            existing?.let(::deleteManagedTemporary)
            Files.move(temp.toPath(), backup.toPath())
        } finally {
            deleteManagedTemporary(temp)
        }
        return previous
    }

    private fun restoreVoiceBackup(
        profile: PrivilegedProfile,
        target: File,
        installed: PrivilegedInstalledFile,
    ) {
        val backup = requireVoiceBackup(target, installed)
        val original = installed.copy(sha256 = backup.name.substringAfterLast('-').removeSuffix(".bak"))
        val permissions = readPosixPermissions(target)
        permissions?.let { applyPosixPermissions(backup, it) }
        if (!targetMatches(target, installed)) throw InstallEngineException(InstallError.TARGET_CHANGED)
        val mode = moveReplacingCompatible(
            source = backup.toPath(),
            destination = target.toPath(),
            atomicMove = fileOperations.atomicMove,
            replacementMove = fileOperations.replacementMove,
            replacementCopy = { source, destination ->
                copyReplacingWithRollback(
                    profile, target.parentFile ?: unsafe(), source, destination, original, true, permissions,
                )
            },
        )
        verifyTarget(target, original)
        if (mode == FileReplacementMode.REPLACEMENT_COPY) deleteManagedTemporary(backup)
    }

    private fun verifySource(input: FileInputStream, record: PrivilegedInstalledFile) {
        val channel = input.channel
        channel.position(0)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocateDirect(BUFFER_SIZE)
        var processed = 0L
        while (true) {
            buffer.clear()
            val read = channel.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            processed += read
            if (processed > record.size || processed > MAX_FILE_BYTES) {
                throw InstallEngineException(InstallError.SOURCE_SIZE_MISMATCH)
            }
            buffer.flip()
            digest.update(buffer)
        }
        if (processed != record.size) {
            throw InstallEngineException(InstallError.SOURCE_SIZE_MISMATCH)
        }
        if (digest.digest().toHex() != record.sha256) {
            throw InstallEngineException(InstallError.SOURCE_HASH_MISMATCH)
        }
    }

    private fun copyVerifiedSource(
        source: FileChannel,
        destination: FileChannel,
        record: PrivilegedInstalledFile,
        progress: InstallProgress,
    ) {
        val buffer = ByteBuffer.allocateDirect(BUFFER_SIZE)
        var processed = 0L
        var lastReported = 0L
        while (true) {
            buffer.clear()
            val read = source.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            processed += read
            if (processed > record.size) {
                throw InstallEngineException(InstallError.SOURCE_SIZE_MISMATCH)
            }
            buffer.flip()
            while (buffer.hasRemaining()) destination.write(buffer)
            if (processed == record.size || processed - lastReported >= PROGRESS_STEP) {
                lastReported = processed
                progress.report(PHASE_INSTALL, record.name, processed, record.size)
            }
        }
        if (processed != record.size) {
            throw InstallEngineException(InstallError.SOURCE_SIZE_MISMATCH)
        }
    }

    private fun validateRecords(
        profile: PrivilegedProfile,
        records: List<PrivilegedInstalledFile>,
        allowAlternatives: Boolean = false,
    ) {
        val recordsByName = records.groupBy { it.name }
        val maximumPerName = if (allowAlternatives) MAX_HASHES_PER_NAME else 1
        if (records.isEmpty() || records.size > MAX_FILES ||
            records.toSet().size != records.size ||
            recordsByName.values.any { it.size > maximumPerName }
        ) receiptInvalid()
        records.forEach { validateRecord(profile, it.name, it.size, it.sha256) }
        if (!profile.contentPolicy.isValidFileNameSet(recordsByName.keys)) receiptInvalid()
    }

    private fun validateRequiredFileNames(
        profile: PrivilegedProfile,
        requiredFileNames: List<String>,
    ) {
        if (requiredFileNames.isEmpty()) return
        val names = requiredFileNames.toSet()
        if (requiredFileNames.size > MAX_FILES || names.size != requiredFileNames.size ||
            !profile.contentPolicy.isValidFileNameSet(names)
        ) receiptInvalid()
        requiredFileNames.forEach { requireFileName(profile, it) }
    }

    private fun validateRecord(
        profile: PrivilegedProfile,
        name: String,
        size: Long,
        hash: String,
    ): PrivilegedInstalledFile {
        requireFileName(profile, name)
        if (size < 0 || size > MAX_FILE_BYTES || !SHA_256.matches(hash)) receiptInvalid()
        return PrivilegedInstalledFile(name, size, hash)
    }

    private fun requireRoot(profile: PrivilegedProfile): File {
        val root = rootResolver(profile).absoluteFile
        if (!root.exists() || !root.isDirectory) {
            throw InstallEngineException(InstallError.TARGET_UNAVAILABLE)
        }
        if (Files.isSymbolicLink(root.toPath()) || root.canonicalFile != root) unsafe()
        if (!Files.isWritable(root.toPath())) {
            throw InstallEngineException(InstallError.TARGET_NOT_WRITABLE)
        }
        return root
    }

    private fun requireExistingRegularFile(file: File) {
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw InstallEngineException(InstallError.TARGET_FILE_MISSING)
        }
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) unsafe()
    }

    private fun requireTargetDirectory(
        profile: PrivilegedProfile,
        storyRoot: File,
        fileName: String,
    ): File {
        if (profile.contentPolicy != ProfileContentPolicy.FGO_TRANSLATION ||
            fileName !in ProfileContentPolicy.FGO_SERVANT_FILE_NAMES
        ) return storyRoot

        val dataRoot = storyRoot.parentFile ?: unsafe()
        if (!dataRoot.exists() || !dataRoot.isDirectory ||
            Files.isSymbolicLink(dataRoot.toPath()) || dataRoot.canonicalFile != dataRoot
        ) unsafe()
        val servantRoot = File(dataRoot, SERVANT_DIRECTORY_NAME).absoluteFile
        if (!servantRoot.exists() || !servantRoot.isDirectory) {
            throw InstallEngineException(InstallError.TARGET_UNAVAILABLE)
        }
        if (Files.isSymbolicLink(servantRoot.toPath()) ||
            servantRoot.canonicalFile.parentFile != dataRoot.canonicalFile
        ) unsafe()
        if (!Files.isWritable(servantRoot.toPath())) {
            throw InstallEngineException(InstallError.TARGET_NOT_WRITABLE)
        }
        return servantRoot
    }

    private fun verifyTarget(file: File, record: PrivilegedInstalledFile) {
        if (file.length() != record.size || sha256(file) != record.sha256) {
            throw InstallEngineException(InstallError.SOURCE_HASH_MISMATCH)
        }
    }

    private fun copyReplacingWithRollback(
        profile: PrivilegedProfile,
        root: File,
        source: Path,
        destination: Path,
        record: PrivilegedInstalledFile,
        targetExisted: Boolean,
        targetPermissions: Set<PosixFilePermission>?,
    ) {
        val target = destination.toFile()
        val original = if (targetExisted) {
            requireExistingRegularFile(target)
            FileSnapshot(target.length(), sha256(target))
        } else {
            null
        }
        val rollback = original?.let {
            safeChild(root, rollbackTemporaryName(target.name, it)).also { rollbackFile ->
                deleteManagedTemporary(rollbackFile)
                ensureSpace(root, it.size, reclaimableBytes = 0)
                try {
                    fileOperations.replacementCopy(target.toPath(), rollbackFile.toPath())
                    verifySnapshot(rollbackFile, it)
                } catch (exception: Exception) {
                    if (rollbackFile.exists()) deleteManagedTemporary(rollbackFile)
                    throw exception
                }
            }
        }

        var replacementSucceeded = false
        var originalRestored = false
        try {
            if (!targetExisted && Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) unsafe()
            fileOperations.replacementCopy(source, destination)
            targetPermissions?.let { applyPosixPermissions(target, it) }
            verifyTarget(target, record)
            replacementSucceeded = true
        } catch (replacementFailure: Exception) {
            try {
                if (original != null && rollback != null) {
                    requireExistingRegularFile(rollback)
                    fileOperations.replacementCopy(rollback.toPath(), destination)
                    targetPermissions?.let { applyPosixPermissions(target, it) }
                    verifySnapshot(target, original)
                } else {
                    deleteFailedNewTarget(profile, target)
                }
                originalRestored = true
            } catch (restoreFailure: Exception) {
                restoreFailure.addSuppressed(replacementFailure)
                throw restoreFailure
            }
            throw replacementFailure
        } finally {
            if ((replacementSucceeded || originalRestored) && rollback?.exists() == true) {
                deleteManagedTemporary(rollback)
            }
        }
    }

    private fun verifySnapshot(file: File, snapshot: FileSnapshot) {
        requireExistingRegularFile(file)
        if (file.length() != snapshot.size || sha256(file) != snapshot.sha256) io()
    }

    private fun deleteFailedNewTarget(profile: PrivilegedProfile, target: File) {
        if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        requireExistingRegularFile(target)
        requireFileName(profile, target.name)
        Files.delete(target.toPath())
    }

    private fun targetMatches(file: File, record: PrivilegedInstalledFile): Boolean =
        file.length() == record.size && sha256(file) == record.sha256

    private fun readPosixPermissions(file: File): Set<PosixFilePermission>? = try {
        Files.getFileAttributeView(
            file.toPath(),
            PosixFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )?.readAttributes()?.permissions()
    } catch (exception: Exception) {
        if (!isPosixMetadataUnsupported(exception)) throw exception
        null
    }

    private fun applyPosixPermissions(file: File, permissions: Set<PosixFilePermission>) {
        try {
            Files.getFileAttributeView(
                file.toPath(),
                PosixFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )?.setPermissions(permissions)
        } catch (exception: Exception) {
            if (!isPosixMetadataUnsupported(exception)) throw exception
        }
    }

    private fun isPosixMetadataUnsupported(exception: Exception): Boolean {
        if (isStorageFeatureUnsupported(exception)) return true
        if (exception !is FileSystemException) return false
        val details = "${exception.message.orEmpty()} ${exception.reason.orEmpty()}".lowercase()
        return "operation not permitted" in details
    }

    private fun ensureSpace(root: File, requiredBytes: Long, reclaimableBytes: Long) {
        if (requiredBytes < 0 || requiredBytes > MAX_TOTAL_BYTES || reclaimableBytes < 0) {
            receiptInvalid()
        }
        val usable = usableSpaceProvider(root)
        val effective = if (Long.MAX_VALUE - usable < reclaimableBytes) {
            Long.MAX_VALUE
        } else {
            usable + reclaimableBytes
        }
        if (usable <= 0 || effective < requiredBytes ||
            effective - requiredBytes < MINIMUM_FREE_BYTES
        ) {
            throw InstallEngineException(InstallError.INSUFFICIENT_STORAGE)
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private fun safeChild(parent: File, name: String): File {
        if (name.contains('/') || name.contains('\\') || name.indexOf('\u0000') >= 0) unsafe()
        val child = File(parent, name)
        if (child.canonicalFile.parentFile != parent.canonicalFile) unsafe()
        return child
    }

    private fun requireFileName(profile: PrivilegedProfile, name: String) {
        if (!profile.contentPolicy.isAllowedFileName(name)) {
            throw InstallEngineException(InstallError.INVALID_FILE_NAME)
        }
    }

    private fun cleanupManagedArtifacts(profile: PrivilegedProfile, root: File) {
        cleanupManagedArtifactsInDirectory(profile, root)
        if (profile.contentPolicy != ProfileContentPolicy.FGO_TRANSLATION) return
        val servantRoot = File(root.parentFile ?: return, SERVANT_DIRECTORY_NAME)
        if (servantRoot.exists()) {
            requireTargetDirectory(
                profile,
                root,
                ProfileContentPolicy.FGO_SERVANT_CACHE_FILE,
            )
            cleanupManagedArtifactsInDirectory(profile, servantRoot)
        }
    }

    private fun cleanupManagedArtifactsInDirectory(
        profile: PrivilegedProfile,
        root: File,
    ) {
        val children = root.listFiles() ?: io()
        children.forEach { child ->
            val rollback = parseRollbackTemporaryName(child.name)
            if (rollback != null &&
                isManagedNameForDirectory(profile, root, rollback.originalName)
            ) {
                restoreInterruptedRollback(root, child, rollback)
            }
        }
        children.forEach { child ->
            val prefix = ATOMIC_TEMPORARY_PREFIXES.firstOrNull {
                child.name.startsWith(it) && child.name.endsWith(ATOMIC_TEMPORARY_SUFFIX)
            }
            val originalName = prefix?.let {
                child.name.removePrefix(it).removeSuffix(ATOMIC_TEMPORARY_SUFFIX)
            }
            if (originalName != null && isManagedNameForDirectory(profile, root, originalName)) {
                deleteManagedTemporary(child)
            }
        }
        if (profile.contentPolicy != ProfileContentPolicy.FGO_TRANSLATION) return
        children.forEach { child ->
            if (child.name in LEGACY_FIXED_NAMES || LEGACY_TRANSACTION.matches(child.name)) {
                safeDeleteLegacyTree(child)
            }
        }
    }

    private fun isManagedNameForDirectory(
        profile: PrivilegedProfile,
        directory: File,
        name: String,
    ): Boolean {
        if (!profile.contentPolicy.isAllowedFileName(name)) return false
        if (profile.contentPolicy != ProfileContentPolicy.FGO_TRANSLATION) return true
        val servantName = name in ProfileContentPolicy.FGO_SERVANT_FILE_NAMES
        return servantName == (directory.name == SERVANT_DIRECTORY_NAME)
    }

    private fun atomicTemporaryName(fileName: String) =
        "$ATOMIC_TEMPORARY_PREFIX$fileName$ATOMIC_TEMPORARY_SUFFIX"

    private fun rollbackTemporaryName(fileName: String, snapshot: FileSnapshot) =
        "$ROLLBACK_TEMPORARY_PREFIX${snapshot.size}-${snapshot.sha256}-$fileName" +
            ATOMIC_TEMPORARY_SUFFIX

    private fun parseRollbackTemporaryName(name: String): InterruptedRollback? {
        if (!name.startsWith(ROLLBACK_TEMPORARY_PREFIX) ||
            !name.endsWith(ATOMIC_TEMPORARY_SUFFIX)
        ) {
            return null
        }
        val encoded = name
            .removePrefix(ROLLBACK_TEMPORARY_PREFIX)
            .removeSuffix(ATOMIC_TEMPORARY_SUFFIX)
        val sizeSeparator = encoded.indexOf('-')
        if (sizeSeparator !in 1..10) return null
        val size = encoded.substring(0, sizeSeparator).toLongOrNull() ?: return null
        val hashStart = sizeSeparator + 1
        val hashEnd = hashStart + SHA_256_LENGTH
        if (hashEnd >= encoded.length || encoded[hashEnd] != '-') return null
        val hash = encoded.substring(hashStart, hashEnd)
        val originalName = encoded.substring(hashEnd + 1)
        if (size < 0 || size > MAX_FILE_BYTES || !SHA_256.matches(hash)) return null
        return InterruptedRollback(originalName, FileSnapshot(size, hash))
    }

    private fun restoreInterruptedRollback(
        root: File,
        rollback: File,
        metadata: InterruptedRollback,
    ) {
        requireExistingRegularFile(rollback)
        val target = safeChild(root, metadata.originalName)
        if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            requireExistingRegularFile(target)
        }
        if (!matchesSnapshot(rollback, metadata.snapshot)) {
            if (target.exists() && matchesSnapshot(target, metadata.snapshot)) {
                deleteManagedTemporary(rollback)
                return
            }
            io()
        }
        fileOperations.replacementCopy(rollback.toPath(), target.toPath())
        verifySnapshot(target, metadata.snapshot)
        deleteManagedTemporary(rollback)
    }

    private fun matchesSnapshot(file: File, snapshot: FileSnapshot): Boolean =
        file.length() == snapshot.size && sha256(file) == snapshot.sha256

    private fun deleteManagedTemporary(file: File) {
        val path = file.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) unsafe()
        Files.delete(path)
    }

    private fun safeDeleteLegacyTree(root: File) {
        if (!root.exists()) return
        if (Files.isSymbolicLink(root.toPath())) {
            if (!root.delete()) io()
            return
        }
        if (root.isDirectory) {
            val children = root.listFiles() ?: io()
            children.forEach(::safeDeleteLegacyTree)
        }
        if (!root.delete()) io()
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (exception: InstallEngineException) {
        throw exception
    } catch (exception: SecurityException) {
        throw InstallEngineException(InstallError.TARGET_NOT_WRITABLE, exception)
    } catch (exception: Exception) {
        throw InstallEngineException(InstallError.IO_FAILURE, exception)
    }

    private fun unsafe(): Nothing = throw InstallEngineException(InstallError.TARGET_UNSAFE)
    private fun receiptInvalid(): Nothing = throw InstallEngineException(InstallError.RECEIPT_INVALID)
    private fun io(): Nothing = throw InstallEngineException(InstallError.IO_FAILURE)

    companion object {
        const val PHASE_INSTALL = 1
        const val PHASE_UNINSTALL = 2
        private const val BUFFER_SIZE = 64 * 1024
        private const val PROGRESS_STEP = 1024L * 1024L
        private const val MAX_FILES = 4_094
        private const val MAX_HASHES_PER_NAME = 2
        private const val MAX_FILE_BYTES = 1024L * 1024L * 1024L
        private const val MAX_TOTAL_BYTES = 4L * 1024L * 1024L * 1024L
        private const val SHA_256_LENGTH = 64
        private const val MINIMUM_FREE_BYTES = 64L * 1024L * 1024L
        private const val SERVANT_DIRECTORY_NAME = "bfaa"
        private const val ATOMIC_TEMPORARY_PREFIX = ".fate-cafe-install-"
        private const val ROLLBACK_TEMPORARY_PREFIX = ".fate-cafe-rollback-"
        private val ATOMIC_TEMPORARY_PREFIXES = listOf(
            ATOMIC_TEMPORARY_PREFIX,
            ".barista-latte-install-",
        )
        private const val ATOMIC_TEMPORARY_SUFFIX = ".partial"
        private val SHA_256 = Regex("[0-9a-f]{64}")
        private val LEGACY_TRANSACTION = Regex(
            Regex.escape(decodeTechnical("LnRyYW5zbGF0ZWZnby10eG4t")) +
                "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}",
        )
        private val LEGACY_FIXED_NAMES = setOf(
            decodeTechnical("LnRyYW5zbGF0ZWZnby1sYXN0LWJhY2t1cA=="),
            decodeTechnical("LnRyYW5zbGF0ZWZnby1vYnNvbGV0ZS1iYWNrdXA="),
            decodeTechnical("LnRyYW5zbGF0ZWZnby1wcm9iZQ=="),
        )
    }
}

private data class FileSnapshot(
    val size: Long,
    val sha256: String,
)

private data class InterruptedRollback(
    val originalName: String,
    val snapshot: FileSnapshot,
)

private fun ByteArray.toHex(): String = joinToString("") {
    "%02x".format(it.toInt() and 0xff)
}
