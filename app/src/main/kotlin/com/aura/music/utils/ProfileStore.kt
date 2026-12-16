/**
 * Per-profile data scoping for Aura Music on Android TV.
 *
 * Each profile gets its own DataStore (settings + Spotify login tokens) and its own Room database
 * (library, history, playlists, play counts). The active profile id is persisted in the *global*
 * settings DataStore so the app knows which profile to open before any profile store exists.
 *
 * Hilt provides singletons only once, so the Hilt MusicDatabase cannot simply be re-injected per
 * profile. This store caches per-profile instances keyed by profile id instead; app code that needs
 * user data resolves the active profile's instances here.
 */
package com.aura.music.utils

import android.content.Context
import android.webkit.CookieManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.aura.music.constants.SpotifyAccessTokenKey
import com.aura.music.constants.SpotifyAnonymousHomeKey
import com.aura.music.constants.SpotifySpDcKey
import com.aura.music.constants.SpotifySpKeyKey
import com.aura.music.constants.SpotifyTokenExpiryKey
import com.aura.music.constants.SpotifyUserIdKey
import com.aura.music.constants.SpotifyUsernameKey
import com.aura.music.db.InternalDatabase
import com.aura.music.db.MusicDatabase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** A user-selectable profile. [id] is the directory/store key; [displayName] is shown in the UI. */
data class Profile(
    val id: String,
    val displayName: String,
    /** Preset avatar key, see [ProfileAvatars]. Null = default person glyph. */
    val avatarId: String? = null,
)

/**
 * Preset profile pictures: DiceBear faces (notionists + adventurer styles, CC0/CC-BY),
 * bundled as PNGs. Rendered clipped to a disc; [background] is the disc color behind the face.
 */
object ProfileAvatars {
    data class Preset(
        val id: String,
        @androidx.annotation.DrawableRes val imageRes: Int,
        val background: Long,
    )

    val presets: List<Preset> = listOf(
        Preset("alex", com.aura.music.R.drawable.aura_avatar_alex, 0xFFD0BCFF),
        Preset("maria", com.aura.music.R.drawable.aura_avatar_maria, 0xFFFFB1C8),
        Preset("john", com.aura.music.R.drawable.aura_avatar_john, 0xFFA8D8FF),
        Preset("sofia", com.aura.music.R.drawable.aura_avatar_sofia, 0xFFB8E6C8),
        Preset("kenji", com.aura.music.R.drawable.aura_avatar_kenji, 0xFFFFD9A8),
        Preset("priya", com.aura.music.R.drawable.aura_avatar_priya, 0xFFFFE58A),
        Preset("liam", com.aura.music.R.drawable.aura_avatar_liam, 0xFFFFB59E),
        Preset("emma", com.aura.music.R.drawable.aura_avatar_emma, 0xFFFFE3B3),
        Preset("noah", com.aura.music.R.drawable.aura_avatar_noah, 0xFFB9C4FF),
        Preset("ava", com.aura.music.R.drawable.aura_avatar_ava, 0xFFC5F0D8),
        Preset("mia", com.aura.music.R.drawable.aura_avatar_mia, 0xFFF3C6FF),
        Preset("lucas", com.aura.music.R.drawable.aura_avatar_lucas, 0xFFA8E6E0),
    )

    fun preset(id: String?): Preset? = presets.firstOrNull { it.id == id }
}

@Singleton
class ProfileStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val _activeProfileId = MutableStateFlow<String?>(null)

    /** The currently active profile id. Null only before [init] has run. */
    val activeProfileId: StateFlow<String?> = _activeProfileId.asStateFlow()

    private val dataStores = ConcurrentHashMap<String, DataStore<Preferences>>()
    private val databases = ConcurrentHashMap<String, MusicDatabase>()

    /** Every profile id with a directory under filesDir/profiles. */
    val profileIds: List<String>
        get() = File(context.filesDir, "profiles")
            .listFiles()
            ?.filter { it.isDirectory }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    /** Profiles with display names, falling back to the id when no name has been stored. */
    suspend fun profiles(): List<Profile> {
        val names = context.dataStore.data.first()
        return profileIds.map { id ->
            Profile(
                id = id,
                displayName = names[profileDisplayNameKey(id)]?.takeIf { it.isNotBlank() } ?: id,
                avatarId = names[profileAvatarKey(id)]?.takeIf { it.isNotBlank() },
            )
        }
    }

    /** Display name for one profile; falls back to its id. */
    suspend fun displayNameFor(id: String): String =
        context.dataStore.data.first()[profileDisplayNameKey(id)]?.takeIf { it.isNotBlank() } ?: id

    /**
     * Loads the profile persisted in the global settings DataStore. On first run, current users get
     * the existing global settings DataStore semantics as the default active profile id; existing app
     * databases still use the legacy database until the profile data-access migration is switched on.
     */
    suspend fun init() {
        val global = context.dataStore.data.first()
        val id = global[ActiveProfileIdKey] ?: DefaultProfileId
        ensureProfileDir(id)
        if (id == DefaultProfileId) adoptLegacySpotifySession(id, global)
        _activeProfileId.value = id
        Timber.d("ProfileStore: active profile = $id")
    }

    /**
     * 1.0.8 kept the Spotify session in the global settings store; 1.0.9 moved it into the
     * default profile's store. Without this adoption an upgrade lands on an empty profile store
     * and the listener appears logged out even though the cookies are still on disk.
     *
     * Runs for the default profile only — it is the one profile that existed before profiles did,
     * so a newer profile must never inherit the old account. Once the session is in the profile
     * store the legacy keys are purged, so a later logout (which clears the profile keys) can
     * never resurrect the old session through this path.
     */
    private suspend fun adoptLegacySpotifySession(profileId: String, legacy: Preferences) {
        fun hasSession(prefs: Preferences): Boolean =
            !prefs[SpotifySpDcKey].isNullOrBlank() || !prefs[SpotifyAccessTokenKey].isNullOrBlank()

        if (!hasSession(legacy)) return
        val profileStore = dataStoreFor(profileId)
        val copied = runCatching {
            if (!hasSession(profileStore.data.first())) {
                profileStore.edit { prefs ->
                    legacy[SpotifyAccessTokenKey]?.let { prefs[SpotifyAccessTokenKey] = it }
                    legacy[SpotifyTokenExpiryKey]?.let { prefs[SpotifyTokenExpiryKey] = it }
                    legacy[SpotifySpDcKey]?.let { prefs[SpotifySpDcKey] = it }
                    legacy[SpotifySpKeyKey]?.let { prefs[SpotifySpKeyKey] = it }
                    legacy[SpotifyUsernameKey]?.let { prefs[SpotifyUsernameKey] = it }
                    legacy[SpotifyUserIdKey]?.let { prefs[SpotifyUserIdKey] = it }
                    legacy[SpotifyAnonymousHomeKey]?.let { prefs[SpotifyAnonymousHomeKey] = it }
                }
                Timber.d("ProfileStore: adopted legacy Spotify session into profile $profileId")
            }
            true
        }.getOrElse { throwable ->
            Timber.w(throwable, "ProfileStore: legacy Spotify adopt failed — keeping legacy keys")
            false
        }
        if (!copied) return
        context.safeDataStoreEdit { settings ->
            settings.remove(SpotifyAccessTokenKey)
            settings.remove(SpotifyTokenExpiryKey)
            settings.remove(SpotifySpDcKey)
            settings.remove(SpotifySpKeyKey)
            settings.remove(SpotifyUsernameKey)
            settings.remove(SpotifyUserIdKey)
            settings.remove(SpotifyAnonymousHomeKey)
        }
    }

    /** Switch the active profile and persist that choice in the global settings DataStore. */
    suspend fun switchProfile(id: String) {
        ensureProfileDir(id)
        _activeProfileId.value = id
        context.safeDataStoreEdit { settings ->
            settings[ActiveProfileIdKey] = id
        }
        clearSpotifySessionCookies()
        Timber.d("ProfileStore: switched to profile = $id")
    }

    /**
     * The WebView cookie jar is process-global, so the previous profile's Spotify session
     * (`sp_dc`/`sp_key`) would otherwise still be sitting in it: the next login page then skips
     * the form, redirects straight to open.spotify.com, and the token fetch fires against the
     * wrong account — "obtaining access token" with no chance to type credentials. Expire only
     * those two cookies. Everything else (notably Spotify's `sp_t`/`dt` device identity, which
     * its login risk check expects to already be present) stays untouched.
     */
    private fun clearSpotifySessionCookies() {
        val cookieManager = CookieManager.getInstance()
        for (host in SPOTIFY_COOKIE_HOSTS) {
            cookieManager.setCookie(
                host,
                "sp_dc=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Domain=.spotify.com; Path=/",
            )
            cookieManager.setCookie(
                host,
                "sp_key=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Domain=.spotify.com; Path=/",
            )
            cookieManager.setCookie(
                host,
                "sp_dc=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/",
            )
            cookieManager.setCookie(
                host,
                "sp_key=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/",
            )
        }
        cookieManager.flush()
    }

    /** Create a new profile [id] with [displayName] and switch to it. */
    suspend fun createProfile(id: String, displayName: String) {
        ensureProfileDir(id)
        context.safeDataStoreEdit { settings ->
            settings[profileDisplayNameKey(id)] = displayName
        }
        switchProfile(id)
        Timber.d("ProfileStore: created profile = $id")
    }

    /** Rename [id] to [displayName]. Blank names are ignored. */
    suspend fun renameProfile(id: String, displayName: String) {
        val name = displayName.trim()
        if (name.isEmpty()) return
        context.safeDataStoreEdit { settings ->
            settings[profileDisplayNameKey(id)] = name
        }
        Timber.d("ProfileStore: renamed profile = $id -> $name")
    }

    /** Set the preset avatar for [id]. Null clears back to the default glyph. */
    suspend fun setAvatar(id: String, avatarId: String?) {
        context.safeDataStoreEdit { settings ->
            if (avatarId.isNullOrBlank()) {
                settings.remove(profileAvatarKey(id))
            } else {
                settings[profileAvatarKey(id)] = avatarId
            }
        }
        Timber.d("ProfileStore: avatar for $id = $avatarId")
    }

    /** Delete [id]'s profile directory, datastore, and database. Cannot delete the active profile. */
    suspend fun deleteProfile(id: String) {
        require(_activeProfileId.value != id) { "Cannot delete the active profile" }
        databases.remove(id)?.close()
        dataStores.remove(id)
        context.safeDataStoreEdit { settings ->
            settings.remove(profileDisplayNameKey(id))
            settings.remove(profileAvatarKey(id))
        }

        val dir = File(context.filesDir, "profiles/$id")
        if (dir.exists()) {
            deleteRecursively(dir)
        }
        Timber.d("ProfileStore: deleted profile = $id")
    }

    /** DataStore for [id], created on first use through the shared per-profile delegate. */
    fun dataStoreFor(id: String): DataStore<Preferences> {
        ensureProfileDir(id)
        return dataStores.getOrPut(id) { context.dataStoreForProfile(id) }
    }

    /** Room database for [id], created on first use. Room forbids path separators in dbName,
     *  so the profile id is flattened into the filename instead of a subdirectory. */
    fun databaseFor(id: String): MusicDatabase {
        ensureProfileDir(id)
        return databases.getOrPut(id) {
            // The default profile IS the pre-profiles app: 1.0.8 kept every library song, like,
            // playlist entry and play in the legacy song.db. Opening that same file here carries
            // all of it across the upgrade with no copy, and it is also the taste pool For you
            // and Reshuffle draw from on the upgraded install. Newer profiles get their own files.
            val dbName = if (id == DefaultProfileId) {
                InternalDatabase.DB_NAME
            } else {
                "profile_${id}_${InternalDatabase.DB_NAME}"
            }
            InternalDatabase.newInstance(context, dbName)
        }
    }

    /** DataStore for the currently active profile. */
    fun activeDataStore(): DataStore<Preferences> = dataStoreFor(activeProfileIdValue())

    /** Room database for the currently active profile. */
    fun activeDatabase(): MusicDatabase = databaseFor(activeProfileIdValue())

    private fun activeProfileIdValue(): String = _activeProfileId.value ?: DefaultProfileId

    private fun ensureProfileDir(id: String) {
        File(context.filesDir, "profiles/$id").mkdirs()
    }

    private fun deleteRecursively(dir: File) {
        dir.listFiles()?.forEach {
            if (it.isDirectory) deleteRecursively(it) else it.delete()
        }
        dir.delete()
    }

    private companion object {
        /** Stored in the global settings DataStore: which profile id is active right now. */
        val ActiveProfileIdKey = stringPreferencesKey("activeProfileId")

        /** The first profile created for current users. */
        const val DefaultProfileId = "default"

        private val SPOTIFY_COOKIE_HOSTS = listOf(
            "https://open.spotify.com",
            "https://accounts.spotify.com",
        )

        private fun profileDisplayNameKey(id: String) = stringPreferencesKey("profile_${id}_displayName")

        private fun profileAvatarKey(id: String) = stringPreferencesKey("profile_${id}_avatar")
    }
}
