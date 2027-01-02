package dev.translate.installer.privileged

import dev.translate.installer.domain.GameProfile
import dev.translate.installer.domain.ProfileContentPolicy
import dev.translate.installer.installer.InstallationReceipt
import dev.translate.installer.installer.InstallationReceiptStore
import dev.translate.installer.installer.InstalledFileRecord
import dev.translate.installer.installer.ReceiptStatus
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceBackupsTest {
    @get:Rule val temp = TemporaryFolder()
    private val game by lazy { temp.newFolder() }
    private val privateRoot by lazy { temp.newFolder() }
    private val engine = TransactionalFileEngine({ game })
    private val store by lazy { PrivateVoiceBackups(privateRoot, GameProfile.DUB_NA) }
    private val profile = PrivilegedProfiles.DUB_NA
    private val banks = ProfileContentPolicy.SABER_VOICE_FILES
    private val installed = banks.map { PrivilegedInstalledFile(it, 4, digest("dub1")) }
    private val progress = InstallProgress { _, _, _, _ -> }

    private fun digest(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun install(bank: PrivilegedInstalledFile, backups: VoiceBackups = store) {
        temp.newFile().apply { writeText("dub1") }.inputStream().use {
            engine.installFile(profile, bank.name, it, bank.size, bank.sha256, progress, backups)
        }
    }

    @Test fun gameFolderCopiesAreIgnoredAndLeftUntouched() {
        val ignored = installed.map { bank ->
            File(game, bank.name).writeText("base")
            val file = File(game, ".fate-cafe-voice-${bank.name}-${digest("base")}-${digest("past")}.bak")
            file.writeText("past")
            install(bank)
            file
        }
        engine.verifyVoiceBackups(profile, installed, store)
        installed.forEach { assertEquals(digest("base"), store.originalHash(it)) }
        engine.uninstall(profile, installed, progress, store)
        assertTrue(banks.all { File(game, it).readText() == "base" })
        assertTrue(ignored.all { it.readText() == "past" })
        assertEquals(banks + ignored.map { it.name }, game.list()!!.toSet())
    }

    @Test fun aMissingPrivateCopyBlocksReinstallWhileTheDubIsStillActive() {
        installed.forEach { bank ->
            File(game, bank.name).writeText("base")
            install(bank)
        }
        val last = installed.last()
        val backup = privateRoot.walk().single { it.name.startsWith(last.name) && it.extension == "bak" }
        assertTrue(backup.delete())
        val failure = assertThrows(InstallEngineException::class.java) {
            engine.verifyVoiceBackups(profile, installed, store)
        }
        assertEquals(InstallError.VOICE_BACKUP_INVALID, failure.error)
        engine.verifyInstalled(profile, installed)
        File(game, last.name).writeText("game")
        engine.verifyVoiceBackups(profile, installed, store)
        install(last)
        engine.uninstall(profile, installed, progress, store)
        assertEquals("game", File(game, last.name).readText())
    }

    @Test fun failedPrivateWriteLeavesGameUnchangedAndCanBeRetried() {
        val bank = installed.first()
        val target = File(game, bank.name).apply { writeText("base") }
        val failing = object : VoiceBackups by store {
            override fun save(installed: PrivilegedInstalledFile, originalHash: String, input: FileInputStream) {
                throw InstallEngineException(InstallError.INSUFFICIENT_STORAGE)
            }
        }
        val failure = assertThrows(InstallEngineException::class.java) { install(bank, failing) }
        assertEquals(InstallError.INSUFFICIENT_STORAGE, failure.error)
        assertEquals("base", target.readText())
        assertEquals(setOf(bank.name), game.list()!!.toSet())
        install(bank)
        assertEquals("dub1", target.readText())
        assertEquals(digest("base"), store.originalHash(bank))
    }

    @Test fun privateCopyMustBeVerifiedBeforeReplacingTheGameFile() {
        val bank = installed.first()
        val target = File(game, bank.name).apply { writeText("base") }
        val faulty = object : VoiceBackups by store {
            override fun save(installed: PrivilegedInstalledFile, originalHash: String, input: FileInputStream) = Unit
        }
        val error = assertThrows(InstallEngineException::class.java) { install(bank, faulty) }
        assertEquals(InstallError.VOICE_BACKUP_INVALID, error.error)
        assertEquals("base", target.readText())
        assertEquals(setOf(bank.name), game.list()!!.toSet())
    }

    @Test fun missingPrivateStorageCannotCauseAFallbackToTheGameDirectory() {
        val bank = installed.first()
        val target = File(game, bank.name).apply { writeText("base") }
        val input = temp.newFile().apply { writeText("dub1") }
        val outside = temp.newFolder()
        Files.createSymbolicLink(File(privateRoot, "voice-backups").toPath(), outside.toPath())
        for (backups in listOf(null, store)) {
            assertThrows(InstallEngineException::class.java) {
                input.inputStream().use {
                    engine.installFile(profile, bank.name, it, bank.size, bank.sha256, progress, backups)
                }
            }
            assertEquals("base", target.readText())
            assertEquals(setOf(target.name), game.list()!!.toSet())
            assertTrue(outside.list()!!.isEmpty())
        }
    }

    @Test fun profilesAndCleanupAreIndependentEvenWithIdenticalDubbedBytes() {
        val receipts = InstallationReceiptStore(temp.newFolder(), testOnly = true, backupRoot = privateRoot)
        val profiles = GameProfile.entries.filter { it.isDubbing }
        profiles.forEachIndexed { index, destination ->
            val original = "old$index"
            val source = temp.newFile().apply { writeText(original) }
            val copies = PrivateVoiceBackups(privateRoot, destination)
            installed.forEach { bank ->
                source.inputStream().use { copies.save(bank, digest(original), it) }
            }
            receipts.save(InstallationReceipt(destination, "20270101", ReceiptStatus.INSTALLED,
                installed.map { InstalledFileRecord(it.name, it.size, it.sha256) }))
        }
        receipts.delete(profiles.first())
        profiles.forEachIndexed { index, destination ->
            val copies = PrivateVoiceBackups(privateRoot, destination)
            for (bank in installed) {
                if (index == 0) assertNull(copies.originalHash(bank))
                else copies.open(bank, digest("old$index")).use {
                    assertEquals("old$index", String(it.readBytes()))
                }
            }
        }
    }
}
