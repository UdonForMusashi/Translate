package dev.translate.installer.privileged

import android.os.ParcelFileDescriptor
import java.io.FileInputStream

/** Per-operation callback bound to a single game profile by the app. */
internal class VoiceBackupBridge(private val store: VoiceBackups) : IVoiceBackups.Stub() {
    override fun originalHash(name: String, size: Long, installedHash: String): String? = try {
        store.originalHash(PrivilegedInstalledFile(name, size, installedHash)).orEmpty()
    } catch (_: Exception) {
        null
    }

    override fun save(
        name: String, size: Long, installedHash: String, originalHash: String,
        source: ParcelFileDescriptor,
    ): Int = try {
        ParcelFileDescriptor.AutoCloseInputStream(source).use {
            store.save(PrivilegedInstalledFile(name, size, installedHash), originalHash, it)
        }
        0
    } catch (error: InstallEngineException) {
        error.error.serviceCode
    } catch (_: Exception) {
        InstallError.IO_FAILURE.serviceCode
    }

    override fun open(
        name: String, size: Long, installedHash: String, originalHash: String,
    ): ParcelFileDescriptor? = try {
        store.open(PrivilegedInstalledFile(name, size, installedHash), originalHash).use {
            ParcelFileDescriptor.dup(it.fd)
        }
    } catch (_: Exception) {
        null
    }
}

/** Shizuku gets a read-only descriptor for one verified bank, never a private path. */
internal class RemoteVoiceBackups(private val bridge: IVoiceBackups) : VoiceBackups {
    override fun originalHash(installed: PrivilegedInstalledFile): String? {
        val hash = bridge.originalHash(installed.name, installed.size, installed.sha256) ?: invalidBackup()
        return hash.ifEmpty { null }
    }

    override fun save(installed: PrivilegedInstalledFile, originalHash: String, input: FileInputStream) {
        val code = ParcelFileDescriptor.dup(input.fd).use {
            bridge.save(installed.name, installed.size, installed.sha256, originalHash, it)
        }
        if (code != 0) throw InstallEngineException(
            InstallError.entries.firstOrNull { it.serviceCode == code } ?: InstallError.IO_FAILURE,
        )
    }

    override fun open(installed: PrivilegedInstalledFile, originalHash: String): FileInputStream {
        val descriptor = bridge.open(installed.name, installed.size, installed.sha256, originalHash)
            ?: invalidBackup()
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor)
    }
}
