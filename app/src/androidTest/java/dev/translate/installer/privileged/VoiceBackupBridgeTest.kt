package dev.translate.installer.privileged

import android.os.Binder
import android.os.Parcel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.translate.installer.domain.GameProfile
import dev.translate.installer.domain.ProfileContentPolicy
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceBackupBridgeTest {
    @Test fun voiceBackupsRoundTripThroughBinderDescriptors() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.noBackupFilesDir, "test-${UUID.randomUUID()}")
        assertTrue(root.mkdir())
        try {
            val store = PrivateVoiceBackups(root, GameProfile.DUB_JP)
            val bridge = VoiceBackupBridge(store)
            // Force AIDL marshalling even though both sides of this test are in one process.
            val binder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int) =
                    bridge.onTransact(code, data, reply, flags)
            }
            val remote = RemoteVoiceBackups(IVoiceBackups.Stub.asInterface(binder))
            val bytes = ByteArray(1_500_000) { it.toByte() }
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val bank = PrivilegedInstalledFile(ProfileContentPolicy.SABER_VOICE_FILES.first(),
                bytes.size.toLong(), "a".repeat(64))
            assertNull(remote.originalHash(bank))
            val file = File(root, "source").apply { writeBytes(bytes) }
            file.inputStream().use { remote.save(bank, hash, it) }
            assertTrue(file.delete())
            assertEquals(hash, remote.originalHash(bank))
            remote.open(bank, hash).use {
                it.channel.position(0)
                assertArrayEquals(bytes, it.readBytes())
            }
            assertThrows(InstallEngineException::class.java) {
                remote.open(bank, "b".repeat(64)).close()
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
