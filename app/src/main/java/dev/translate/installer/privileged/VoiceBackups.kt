package dev.translate.installer.privileged

import dev.translate.installer.domain.GameProfile
import dev.translate.installer.domain.ProfileContentPolicy
import dev.translate.installer.io.moveReplacingCompatible
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/** The app owns the directory. The installer can only transfer an approved voice bank. */
internal interface VoiceBackups {
    fun originalHash(installed: PrivilegedInstalledFile): String?
    fun save(installed: PrivilegedInstalledFile, originalHash: String, input: FileInputStream)
    fun open(installed: PrivilegedInstalledFile, originalHash: String): FileInputStream
}

internal fun invalidBackup(): Nothing = throw InstallEngineException(InstallError.VOICE_BACKUP_INVALID)

internal class PrivateVoiceBackups(noBackupFilesDir: File, profile: GameProfile) : VoiceBackups {
    init { require(profile.isDubbing) }

    private val parent = File(noBackupFilesDir, "voice-backups")
    private val root = File(parent, profile.profileId)

    private fun directory(): File {
        for (dir in listOf(parent, root)) {
            if (Files.isSymbolicLink(dir.toPath()) || (!dir.isDirectory && !dir.mkdir())) invalidBackup()
        }
        return root
    }

    private fun prefix(record: PrivilegedInstalledFile): String {
        if (record.name !in ProfileContentPolicy.SABER_VOICE_FILES ||
            !SHA.matches(record.sha256) || record.size !in 1..MAX_BYTES
        ) invalidBackup()
        return "${record.name}-${record.sha256}-"
    }

    private fun find(record: PrivilegedInstalledFile): File? {
        val prefix = prefix(record)
        val files = directory().listFiles()?.filter {
            it.name.startsWith(prefix) && it.name.endsWith(".bak") &&
                SHA.matches(it.name.removePrefix(prefix).removeSuffix(".bak"))
        } ?: invalidBackup()
        if (files.size > 1) invalidBackup()
        return files.singleOrNull()?.also { verify(it, record.size, it.digestInName()) }
    }

    private fun File.digestInName() = name.substringAfterLast('-').removeSuffix(".bak")

    override fun originalHash(installed: PrivilegedInstalledFile): String? = find(installed)?.digestInName()

    override fun open(installed: PrivilegedInstalledFile, originalHash: String): FileInputStream {
        val file = find(installed) ?: invalidBackup()
        if (file.digestInName() != originalHash) invalidBackup()
        return FileInputStream(file)
    }

    override fun save(installed: PrivilegedInstalledFile, originalHash: String, input: FileInputStream) {
        if (!SHA.matches(originalHash)) invalidBackup()
        val previous = find(installed)
        if (previous?.digestInName() == originalHash) return
        val name = prefix(installed)
        val destination = File(root, "$name$originalHash.bak")
        if (root.usableSpace < installed.size + RESERVE) {
            throw InstallEngineException(InstallError.INSUFFICIENT_STORAGE)
        }
        val temp = File(root, "${installed.name}.partial")
        if (Files.exists(temp.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(temp.toPath(), LinkOption.NOFOLLOW_LINKS) || !temp.delete()) invalidBackup()
        }
        if (!temp.createNewFile()) invalidBackup()
        try {
            FileOutputStream(temp).use { output ->
                val buffer = ByteArray(64 * 1024)
                var remaining = installed.size
                while (remaining > 0) {
                    val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (n <= 0) invalidBackup()
                    output.write(buffer, 0, n)
                    remaining -= n
                }
                if (input.read() != -1) invalidBackup()
                output.fd.sync()
            }
            verify(temp, installed.size, originalHash)
            moveReplacingCompatible(temp.toPath(), destination.toPath())
            verify(destination, installed.size, originalHash)
            if (previous != null && !previous.delete()) invalidBackup()
        } finally {
            temp.delete()
        }
    }

    private fun verify(file: File, size: Long, expected: String) {
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() != size) invalidBackup()
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        if (digest.digest().joinToString("") { "%02x".format(it) } != expected) invalidBackup()
    }

    /** Called only after the corresponding receipt was committed or removed. */
    fun retain(installed: List<PrivilegedInstalledFile>) {
        val keep = installed.map(::prefix)
        if (Files.isSymbolicLink(parent.toPath()) || Files.isSymbolicLink(root.toPath())) return
        root.listFiles()?.forEach { file ->
            if (file.name.substringBefore('-') in ProfileContentPolicy.SABER_VOICE_FILES &&
                BACKUP_NAME.matches(file.name) && keep.none { file.name.startsWith(it) } &&
                Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) file.delete()
        }
    }

    private companion object {
        val SHA = Regex("[0-9a-f]{64}")
        val BACKUP_NAME = Regex("[0-9a-f]{32}-[0-9a-f]{64}-[0-9a-f]{64}[.]bak")
        const val MAX_BYTES = 1024L * 1024 * 1024
        const val RESERVE = 64L * 1024 * 1024
    }
}
