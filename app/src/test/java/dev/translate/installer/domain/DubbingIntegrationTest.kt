package dev.translate.installer.domain

import dev.translate.installer.data.dubbingKey
import dev.translate.installer.data.remote.DownloadProgressSink
import dev.translate.installer.data.remote.ReleaseMetadataParser
import dev.translate.installer.data.remote.RemoteReleaseClient
import dev.translate.installer.data.remote.ResumeCheckpoint
import dev.translate.installer.installer.InstallationReceipt
import dev.translate.installer.installer.InstallationReceiptStore
import dev.translate.installer.installer.ReceiptStatus
import dev.translate.installer.privileged.*
import dev.translate.installer.security.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DubbingIntegrationTest {
    @get:Rule val temp = TemporaryFolder()
    private val games = listOf(GameProfile.JP, GameProfile.NA, GameProfile.BETTER_JP, GameProfile.BETTER_NA)
    private val voices = games.map { requireNotNull(it.dubbingProfile) }
    private val banks = ProfileContentPolicy.SABER_VOICE_FILES
    private val progress = InstallProgress { _, _, _, _ -> }
    private val verifier = BundleVerifier(ManifestSignatureVerifier(ReleaseKeyProvider))

    private val voiceBytes = "dub1".toByteArray()
    private val voiceHash = MessageDigest.getInstance("SHA-256").digest(voiceBytes)
        .joinToString("") { "%02x".format(it) }

    @Test fun voiceChangedWhileCopyingIsNeverOverwritten() {
        val root = temp.newFolder()
        val store = PrivateVoiceBackups(temp.newFolder(), GameProfile.DUB_NA)
        val engine = TransactionalFileEngine({ root })
        val name = banks.first()
        val target = File(root, name).apply { writeText("base") }
        val input = temp.newFile().apply { writeBytes(voiceBytes) }
        val error = assertThrows(InstallEngineException::class.java) {
            input.inputStream().use { stream ->
                engine.installFile(PrivilegedProfiles.DUB_NA, name, stream, 4, voiceHash, InstallProgress { _, _, _, _ ->
                    target.writeText("game")
                }, store)
            }
        }
        assertEquals(InstallError.TARGET_CHANGED, error.error)
        assertEquals("game", target.readText())
        assertEquals(setOf(name), root.list()!!.toSet())
    }

    @Test fun verifyAllVoiceBackupsBeforeRestoringAnyBank() {
        val root = temp.newFolder()
        val engine = TransactionalFileEngine({ root })
        val profile = PrivilegedProfiles.BETTER_DUB_JP
        val privateRoot = temp.newFolder()
        val store = PrivateVoiceBackups(privateRoot, GameProfile.BETTER_DUB_JP)
        val input = temp.newFile().apply { writeBytes(voiceBytes) }
        val records = banks.map { name ->
            File(root, name).writeText("base")
            input.inputStream().use { engine.installFile(profile, name, it, 4, voiceHash, progress, store) }
            PrivilegedInstalledFile(name, 4, voiceHash)
        }
        assertEquals(banks, root.list()!!.toSet())
        val last = privateRoot.walk().single { it.name.endsWith(".bak") && banks.last() in it.name }
        assertTrue(last.delete())
        val missing = assertThrows(InstallEngineException::class.java) { engine.uninstall(profile, records, progress, store) }
        assertEquals(InstallError.VOICE_BACKUP_INVALID, missing.error)
        engine.verifyInstalled(profile, records)
        last.writeText("oops")
        val corrupt = assertThrows(InstallEngineException::class.java) { engine.uninstall(profile, records, progress, store) }
        assertEquals(InstallError.VOICE_BACKUP_INVALID, corrupt.error)
        engine.verifyInstalled(profile, records)
        last.writeText("base")
        engine.uninstall(profile, records, progress, store)
        assertTrue(banks.all { File(root, it).readText() == "base" })
    }

    @Test fun liveKeiBrCatalogAndDownloads() = runBlocking {
        assumeTrue("Opt in with FGO_KEIBR_LIVE=1", System.getenv("FGO_KEIBR_LIVE") == "1")
        val client = RemoteReleaseClient()
        val packages = client.catalog(dubbing = true)
        assertEquals(setOf(GameProfile.DUB_JP, GameProfile.DUB_NA), packages.keys)
        packages.forEach { (profile, asset) ->
            val local = temp.newFile()
            val download = client.download(profile, asset, local, DownloadProgressSink { _, _ -> })
            assertEquals(asset.sha256, download.sha256)
            val bundle = verifier.verifyAndExtract(local, File(temp.root, profile.name), profile)
            assertEquals(asset.tagName, bundle.manifest.version)
            assertEquals(KeiBr.AUTHOR, bundle.manifest.author)
        }
    }

    @Test fun independentDestinationsAndReceipts() {
        val store = InstallationReceiptStore(temp.newFolder(), testOnly = true)
        assertEquals(4, voices.map { dubbingKey(it) }.toSet().size)
        assertNull(GameProfile.BA.dubbingProfile)
        assertEquals(2, voices.map { it.bundleProfile }.toSet().size)
        voices.forEachIndexed { index, profile ->
            val game = games[index]
            assertSame(game, profile.translationProfile)
            assertSame(profile, GameProfile.fromId(profile.profileId))
            assertEquals(game.isBetterFgo, profile.isBetterFgo)
            assertEquals(game.packageName, PrivilegedProfiles.fromCode(index + 6).packageName)
            assertNotEquals(
                ResumeCheckpoint(temp.root, profile).partial,
                ResumeCheckpoint(temp.root, game).partial,
            )
            assertFalse(profile.contentPolicy.isAllowedFileName(ProfileContentPolicy.FGO_SPECIAL_FILE))
            assertFalse(profile.contentPolicy.isAllowedFileName("story.bin"))
            assertFalse(profile.contentPolicy.isAllowedFileName("0".repeat(32)))
            assertFalse(profile.contentPolicy.isValidFileNameSet(banks.drop(1).toSet()))
            assertTrue(banks.none(game.contentPolicy::isAllowedFileName))
            store.save(InstallationReceipt(
                profile, "20270101", ReceiptStatus.INSTALLED,
                banks.map { dev.translate.installer.installer.InstalledFileRecord(it, 4, "a".repeat(64)) },
            ))
            assertNull(store.load(game))
        }
        store.delete(voices.first())
        assertNull(store.load(voices.first()))
        voices.drop(1).forEach { assertEquals(it, store.load(it)?.profile) }
    }

    @Test fun catalogIsIndependentAndRestrictedToKeiBr() = runBlocking {
        val sha = "a".repeat(64)
        val catalog = """{"schema":1,"author":"keibr","collection":"dublagens-kei","packages":{"jp":{"version":"20270101","size":123,"filename":"dublagens-kei-jp-20270101.zip","sha256":"$sha","download":"/v1/dublagens-kei/jp/$sha.zip"}}}"""
        val calls = mutableListOf<String>()
        val client = RemoteReleaseClient(connectionFactory = { url ->
            calls += url.toString()
            response(url, catalog.toByteArray())
        })
        assertEquals(sha, client.latest(GameProfile.BETTER_DUB_JP).sha256)
        assertEquals(listOf("https://translate.sakurasaber.com/v1/dublagens-kei/catalog.json"), calls)
        val parser = ReleaseMetadataParser()
        listOf(
            catalog.replace("keibr", "outro"), catalog.replace("/jp/", "/na/"),
            catalog.replace("/dublagens-kei/", "/"), catalog.replace("dublagens-kei", "dublagens"),
        ).forEach {
            assertThrows(BundleValidationException::class.java) {
                parser.parseCatalog(it.toByteArray(), 1000L, dubbing = true)
            }
        }
        assertThrows(BundleValidationException::class.java) {
            parser.parseCatalog(catalog.toByteArray(), 1000L)
        }
        Unit
    }

    private fun response(url: URL, data: ByteArray) = object : HttpURLConnection(url) {
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun connect() {}
        override fun getResponseCode() = 200
        override fun getContentLengthLong() = data.size.toLong()
        override fun getInputStream() = data.inputStream()
    }

    @Test fun updatesKeepPreviousVoicesAndPreserveGameChanges() {
        val root = temp.newFolder()
        val store = PrivateVoiceBackups(temp.newFolder(), GameProfile.DUB_NA)
        val engine = TransactionalFileEngine({ root })
        val profile = PrivilegedProfiles.DUB_NA
        val names = banks.toList()
        val files = names.map { File(root, it) }
        val error = assertThrows(InstallEngineException::class.java) { engine.probe(profile, 12, names) }
        assertEquals(InstallError.TARGET_FILE_MISSING, error.error)
        files.forEach { it.writeText("base") }
        fun install(payload: String): List<PrivilegedInstalledFile> {
            val voice = temp.newFile().apply { writeText(payload) }
            val digest = MessageDigest.getInstance("SHA-256").digest(voice.readBytes())
                .joinToString("") { "%02x".format(it) }
            engine.probe(profile, 12, names)
            return names.map { name ->
                voice.inputStream().use { engine.installFile(profile, name, it, 4, digest, progress, store) }
                PrivilegedInstalledFile(name, 4, digest)
            }.also { engine.verifyInstalled(profile, it) }
        }
        install("dub1")
        val records = install("dub2")
        files[0].writeText("game")
        assertEquals(banks, root.list()!!.toSet())
        engine.uninstall(profile, records, progress, store)
        assertEquals(listOf("game", "base", "base"), files.map { it.readText() })
    }

    // Local integration fixtures are optional and are not part of the repository.
    @Test fun publishedPackagesVerifyAndRoundTripOnFourDestinations() = runBlocking {
        val location = System.getenv("FGO_KEIBR_STATE")
        assumeTrue("Provide FGO_KEIBR_STATE to test the published ZIPs", !location.isNullOrBlank())
        val state = File(requireNotNull(location))
        val catalog = File(state, "vps/dublagens-kei/catalog.json")
        assertTrue("Dubbing catalog missing from FGO_KEIBR_STATE", catalog.isFile)
        val privateRoot = temp.newFolder()
        val receipts = InstallationReceiptStore(temp.newFolder(), testOnly = true, backupRoot = privateRoot)
        voices.forEachIndexed { index, profile ->
            val store = PrivateVoiceBackups(privateRoot, profile)
            val region = profile.regionCode.lowercase()
            val zip = File(state, "sign/dublagens-kei/$region").listFiles()!!.single { it.extension == "zip" }
            val client = RemoteReleaseClient(connectionFactory = { url ->
                assertEquals("translate.sakurasaber.com", url.host)
                val data = when (url.path) {
                    "/v1/dublagens-kei/catalog.json" -> catalog.readBytes()
                    else -> {
                        assertTrue(url.path.startsWith("/v1/dublagens-kei/$region/"))
                        zip.readBytes()
                    }
                }
                response(url, data)
            })
            val asset = client.latest(profile)
            val local = temp.newFile()
            client.download(profile, asset, local, DownloadProgressSink { _, _ -> })
            val bundle = verifier.verifyAndExtract(local, File(temp.root, profile.name), profile)
            val manifest = bundle.manifest
            assertEquals(KeiBr.KEY_ID, manifest.keyId)
            assertEquals(asset.tagName, manifest.version)
            assertEquals(KeiBr.AUTHOR, manifest.author)
            val other = if (region == "na") GameProfile.DUB_JP else GameProfile.DUB_NA
            for (wrong in listOf(other, games[index], GameProfile.BA)) {
                assertThrows(BundleValidationException::class.java) {
                    verifier.verifyAndExtract(local, File(temp.root, "wrong-${profile.name}-${wrong.name}"), wrong)
                }
            }
            ZipFile(local).use { archive ->
                val parser = StrictJsonParsers()
                val envelope = parser.parseSignatureEnvelope(archive.getInputStream(archive.getEntry("manifest.sig")).readBytes())
                val raw = archive.getInputStream(archive.getEntry("manifest.json")).readBytes()
                val signature = ManifestSignatureVerifier(ReleaseKeyProvider)
                assertThrows(BundleValidationException::class.java) {
                    signature.verify(raw + 32.toByte(), envelope)
                }
                assertThrows(BundleValidationException::class.java) {
                    signature.verify(raw, envelope.copy(keyId = ManifestPolicy.RELEASE_KEY_ID))
                }
                assertThrows(BundleValidationException::class.java) {
                    ManifestPolicy().validate(manifest.copy(author = "outro"), envelope, profile)
                }
            }
            val previous = File(state, "download/$region-100100")
            val target = temp.newFolder()
            val unrelated = File(target, "story.bin").apply { writeText("textos") }
            banks.forEach { File(previous, it).copyTo(File(target, it)) }
            val engine = TransactionalFileEngine({ target })
            val dest = PrivilegedProfiles.fromCode(index + 6)
            engine.probe(dest, manifest.uncompressedSize, banks.toList())
            val records = manifest.files.map { f ->
                File(bundle.extractedDirectory, f.archiveEntry).inputStream().use {
                    engine.installFile(dest, f.name, it, f.size, f.sha256, progress, store)
                }
                PrivilegedInstalledFile(f.name, f.size, f.sha256)
            }
            engine.verifyInstalled(dest, records)
            assertEquals(banks + "story.bin", target.list()!!.toSet())
            assertEquals(3, privateRoot.walk().count { it.extension == "bak" })
            val receipt = InstallationReceipt.fromManifest(profile, manifest, ReceiptStatus.INSTALLED)
            receipts.save(receipt)
            assertEquals(receipt, receipts.load(profile))
            assertNull(receipts.load(games[index]))
            val reopened = PrivateVoiceBackups(privateRoot, profile)
            engine.uninstall(dest, records, progress, reopened)
            receipts.delete(profile)
            assertFalse(privateRoot.walk().any { it.extension == "bak" })
            banks.forEach { assertArrayEquals(File(previous, it).readBytes(), File(target, it).readBytes()) }
            assertEquals("textos", unrelated.readText())
            assertEquals(banks + "story.bin", target.list()!!.toSet())
        }
    }
}
