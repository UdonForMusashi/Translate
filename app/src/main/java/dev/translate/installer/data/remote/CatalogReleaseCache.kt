package dev.translate.installer.data.remote

import android.content.Context
import dev.translate.installer.domain.GameProfile

/** A short display cache. The installer always checks the source again before writing. */
class CatalogReleaseCache(context: Context) {
    private val preferences = context.getSharedPreferences("catalog_releases", Context.MODE_PRIVATE)

    fun read(profile: GameProfile, now: Long = System.currentTimeMillis()): ReleaseAsset? {
        val key = profile.bundleProfile.profileId
        val age = now - preferences.getLong("$key.time", 0)
        if (age !in 0..600_000) return null
        val id = preferences.getLong("$key.id", 0)
        val size = preferences.getLong("$key.size", 0)
        val name = preferences.getString("$key.name", null) ?: return null
        val tag = preferences.getString("$key.tag", null) ?: return null
        val hash = preferences.getString("$key.sha256", null)
        if (size <= 0) return null
        return if (profile.bundleProfile == GameProfile.BA) {
            ReleaseAsset(id, name, size, tag).takeIf { id > 0 }
        } else {
            ReleaseAsset(null, name, size, tag, hash).takeIf { hash != null && SHA256.matches(hash) }
        }
    }

    fun save(profile: GameProfile, asset: ReleaseAsset) {
        val key = profile.bundleProfile.profileId
        preferences
            .edit()
            .putLong("$key.time", System.currentTimeMillis())
            .putLong("$key.id", asset.id ?: 0L)
            .putLong("$key.size", asset.size)
            .putString("$key.name", asset.name)
            .putString("$key.tag", asset.tagName)
            .putString("$key.sha256", asset.sha256)
            .apply()
    }
}
