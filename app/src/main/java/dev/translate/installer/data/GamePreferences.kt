package dev.translate.installer.data

import android.content.Context
import dev.translate.installer.domain.GameProfile
import dev.translate.installer.domain.KeiBr

/** Only the user's explicit destination choices are remembered, never permissions. */
class GamePreferences(context: Context) {
    private val preferences = context.getSharedPreferences("game_choices", Context.MODE_PRIVATE)

    fun selectedFor(game: GameProfile): GameProfile? =
        preferences.getString(key(game), null)?.let(GameProfile::fromId)?.takeIf {
            it.isUserSelectable &&
                (it.bundleProfile == GameProfile.BA) == (game.bundleProfile == GameProfile.BA)
        }

    fun remember(profile: GameProfile) {
        preferences.edit().putString(key(profile), profile.translationProfile.profileId).apply()
    }

    fun dubbingSelected(profile: GameProfile): Boolean =
        profile.isDubbing && preferences.getString(dubbingKey(profile), null) == KeiBr.COLLECTION

    fun chooseKeiBr(profile: GameProfile) {
        require(profile.isDubbing)
        preferences.edit().putString(dubbingKey(profile), KeiBr.COLLECTION).apply()
    }

    fun installedAsset(profile: GameProfile, receiptVersion: String?): String? {
        if (
            receiptVersion == null ||
                preferences.getString("${profile.profileId}.installed_version", null) !=
                    receiptVersion
        )
            return null
        return preferences.getString("${profile.profileId}.installed_identity", null)
            ?: preferences.getLong("${profile.profileId}.installed_asset", 0)
                .takeIf { it > 0 }
                ?.let { "github:$it" }
    }

    fun rememberInstalled(profile: GameProfile, version: String, assetIdentity: String) {
        preferences
            .edit()
            .putString("${profile.profileId}.installed_version", version)
            .putString("${profile.profileId}.installed_identity", assetIdentity)
            .remove("${profile.profileId}.installed_asset")
            .apply()
    }

    fun forgetInstalled(profile: GameProfile) {
        preferences
            .edit()
            .apply { if (profile.isDubbing) remove(dubbingKey(profile)) }
            .remove("${profile.profileId}.installed_version")
            .remove("${profile.profileId}.installed_asset")
            .remove("${profile.profileId}.installed_identity")
            .apply()
    }

    private fun key(profile: GameProfile) =
        if (profile.bundleProfile == GameProfile.BA) "blue_archive" else "fgo"
}

internal fun dubbingKey(profile: GameProfile): String {
    require(profile.isDubbing)
    return "${profile.profileId}.collection"
}
