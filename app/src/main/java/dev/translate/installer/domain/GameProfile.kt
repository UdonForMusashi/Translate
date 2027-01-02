package dev.translate.installer.domain

import kotlin.io.encoding.Base64

enum class GameProfile(
    val profileId: String,
    val displayName: String,
    val packageName: String,
    val destinationRelativeDirectory: String,
    val contentPolicy: ProfileContentPolicy,
    val isUserSelectable: Boolean,
) {
    JP(
        profileId = "fgo-jp",
        displayName = "Fate/Grand Order — Japão",
        packageName = "com.aniplex.fategrandorder",
        destinationRelativeDirectory = "files/data/d713/",
        contentPolicy = ProfileContentPolicy.FGO_TRANSLATION,
        isUserSelectable = true,
    ),
    NA(
        profileId = "fgo-na",
        displayName = "Fate/Grand Order — América do Norte",
        packageName = "com.aniplex.fategrandorder.en",
        destinationRelativeDirectory = "files/data/d713/",
        contentPolicy = ProfileContentPolicy.FGO_TRANSLATION,
        isUserSelectable = true,
    ),
    BETTER_JP(
        profileId = "better-fgo-jp",
        displayName = "BetterFGO — Japão",
        packageName = "io.rayshift.betterfgo",
        destinationRelativeDirectory = "files/data/d713/",
        contentPolicy = ProfileContentPolicy.FGO_TRANSLATION,
        isUserSelectable = true,
    ),
    BETTER_NA(
        profileId = "better-fgo-na",
        displayName = "BetterFGO — América do Norte",
        packageName = "io.rayshift.betterfgo.en",
        destinationRelativeDirectory = "files/data/d713/",
        contentPolicy = ProfileContentPolicy.FGO_TRANSLATION,
        isUserSelectable = true,
    ),
    BA(
        profileId = "blue-archive-global",
        displayName = "Blue Archive (Global)",
        packageName = "com.nexon.bluearchive",
        destinationRelativeDirectory = "files/PUB/Resource/Preload/TableBundles/",
        contentPolicy = ProfileContentPolicy.BLUE_ARCHIVE_DATABASE,
        isUserSelectable = true,
    ),
    DUB_JP(
        profileId = "fgo-dublagens-jp",
        displayName = "FGO JP · PT-BR · KeiBr",
        packageName = JP.packageName,
        destinationRelativeDirectory = JP.destinationRelativeDirectory,
        contentPolicy = ProfileContentPolicy.FGO_DUBBING,
        isUserSelectable = true,
    ),
    DUB_NA(
        profileId = "fgo-dublagens-na",
        displayName = "FGO NA · PT-BR · KeiBr",
        packageName = NA.packageName,
        destinationRelativeDirectory = NA.destinationRelativeDirectory,
        contentPolicy = ProfileContentPolicy.FGO_DUBBING,
        isUserSelectable = true,
    ),
    BETTER_DUB_JP(
        profileId = "better-fgo-dublagens-jp",
        displayName = "BetterFGO JP · PT-BR · KeiBr",
        packageName = BETTER_JP.packageName,
        destinationRelativeDirectory = BETTER_JP.destinationRelativeDirectory,
        contentPolicy = ProfileContentPolicy.FGO_DUBBING,
        isUserSelectable = true,
    ),
    BETTER_DUB_NA(
        profileId = "better-fgo-dublagens-na",
        displayName = "BetterFGO NA · PT-BR · KeiBr",
        packageName = BETTER_NA.packageName,
        destinationRelativeDirectory = BETTER_NA.destinationRelativeDirectory,
        contentPolicy = ProfileContentPolicy.FGO_DUBBING,
        isUserSelectable = true,
    );

    val isDubbing: Boolean get() = contentPolicy == ProfileContentPolicy.FGO_DUBBING

    /** The game choice is shared. Each type of content owns its own package and receipt. */
    val translationProfile: GameProfile
        get() = when (this) {
            DUB_JP -> JP
            DUB_NA -> NA
            BETTER_DUB_JP -> BETTER_JP
            BETTER_DUB_NA -> BETTER_NA
            else -> this
        }

    val dubbingProfile: GameProfile?
        get() = when (translationProfile) {
            JP -> DUB_JP
            NA -> DUB_NA
            BETTER_JP -> BETTER_DUB_JP
            BETTER_NA -> BETTER_DUB_NA
            else -> null
        }

    val regionCode: String get() = translationProfile.bundleProfile.name

    val bundleProfile: GameProfile
        get() = when (this) {
            BETTER_JP -> JP
            BETTER_NA -> NA
            BETTER_DUB_JP -> DUB_JP
            BETTER_DUB_NA -> DUB_NA
            else -> this
        }

    val isBetterFgo: Boolean
        get() = translationProfile == BETTER_JP || translationProfile == BETTER_NA

    fun withBetterFgo(enabled: Boolean): GameProfile = when (bundleProfile) {
        JP -> if (enabled) BETTER_JP else JP
        NA -> if (enabled) BETTER_NA else NA
        DUB_JP -> if (enabled) BETTER_DUB_JP else DUB_JP
        DUB_NA -> if (enabled) BETTER_DUB_NA else DUB_NA
        else -> this
    }

    companion object {
        fun fromId(profileId: String): GameProfile? =
            entries.firstOrNull { it.profileId == profileId }
    }
}

enum class ProfileContentPolicy {
    FGO_TRANSLATION,
    FGO_DUBBING,
    BLUE_ARCHIVE_DATABASE;

    fun isAllowedFileName(name: String): Boolean = when (this) {
        FGO_DUBBING -> name in SABER_VOICE_FILES
        FGO_TRANSLATION ->
            name == FGO_SPECIAL_FILE || name in FGO_SERVANT_FILE_NAMES || FGO_BIN_NAME.matches(name)
        BLUE_ARCHIVE_DATABASE -> name == BLUE_ARCHIVE_DATABASE_NAME
    }

    fun isValidFileNameSet(names: Set<String>): Boolean = when (this) {
        FGO_DUBBING -> names == SABER_VOICE_FILES
        FGO_TRANSLATION -> {
            val servantNames = names.intersect(FGO_SERVANT_FILE_NAMES)
            FGO_SPECIAL_FILE in names && names.any { FGO_BIN_NAME.matches(it) } &&
                (servantNames.isEmpty() || servantNames == FGO_SERVANT_FILE_NAMES)
        }
        BLUE_ARCHIVE_DATABASE -> names == setOf(BLUE_ARCHIVE_DATABASE_NAME)
    }

    fun mayCreateMissingFile(name: String): Boolean =
        this == FGO_TRANSLATION && FGO_BIN_NAME.matches(name)

    fun destinationDirectoryFor(name: String): String = when (this) {
        FGO_DUBBING -> FGO_STORY_DESTINATION_DIRECTORY
        FGO_TRANSLATION -> if (name in FGO_SERVANT_FILE_NAMES) {
            FGO_SERVANT_DESTINATION_DIRECTORY
        } else {
            FGO_STORY_DESTINATION_DIRECTORY
        }
        BLUE_ARCHIVE_DATABASE -> BLUE_ARCHIVE_DESTINATION_DIRECTORY
    }

    fun hasCompleteServantData(names: Set<String>): Boolean =
        this == FGO_TRANSLATION && names.intersect(FGO_SERVANT_FILE_NAMES) == FGO_SERVANT_FILE_NAMES

    companion object {
        // Only the three approved voice banks are writable, including in the Shizuku process.
        val SABER_VOICE_FILES = setOf(
            "9b6a8bfdd1a7fcd318528748595bd238",
            "9ec9a9ee1fde4c27ef888db66e101c19",
            "e6736264b68f1c2c8ea50b01dd5568ec",
        )
        const val FGO_SPECIAL_FILE = "cfb1d36393fd67385e046b084b7cf7ed"
        const val FGO_SERVANT_CACHE_FILE = "77e36b481d2d287a785300f98879bfa9"
        const val FGO_SERVANT_LIST_FILE = "cfd0ddbb7e54f43c9ad8611729b968cf"
        const val FGO_SERVANT_VERSION_FILE = "066465e9854b2aabdb997dd36ba45c59"
        const val FGO_STORY_DESTINATION_DIRECTORY = "files/data/d713/"
        const val FGO_SERVANT_DESTINATION_DIRECTORY = "files/data/bfaa/"
        const val BLUE_ARCHIVE_DESTINATION_DIRECTORY =
            "files/PUB/Resource/Preload/TableBundles/"
        const val BLUE_ARCHIVE_DATABASE_NAME = "ExcelDB.db"
        val FGO_BIN_NAME = Regex("[A-Za-z0-9_-]{1,128}\\.bin")
        val FGO_SERVANT_FILE_NAMES = setOf(
            FGO_SERVANT_CACHE_FILE,
        )
    }
}

internal fun decodeTechnical(encoded: String): String =
    String(Base64.Default.decode(encoded), Charsets.UTF_8)
