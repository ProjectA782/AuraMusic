package com.aura.music.utils

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.aura.music.constants.SpotifyAccessTokenKey
import com.aura.music.constants.SpotifyAnonymousHomeKey
import com.aura.music.constants.SpotifySpDcKey
import com.aura.music.constants.SpotifySpKeyKey
import com.aura.music.constants.SpotifyTokenExpiryKey
import com.aura.spotify.Spotify
import com.aura.spotify.SpotifyAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Centralized Spotify token management. All token refresh operations go through
 * this singleton to prevent race conditions from multiple callers refreshing
 * simultaneously, which can cause redundant API calls and inconsistent state.
 */
object SpotifyTokenManager {
    private lateinit var dataStore: DataStore<Preferences>
    private val refreshMutex = Mutex()

    private val _needsReLogin = MutableStateFlow(false)
    val needsReLogin: StateFlow<Boolean> = _needsReLogin.asStateFlow()

    fun init(dataStore: DataStore<Preferences>) {
        this.dataStore = dataStore
    }

    /** Point token management at another profile's store and clear the previous profile's in-memory token. */
    fun reinit(dataStore: DataStore<Preferences>) {
        this.dataStore = dataStore
        Spotify.accessToken = null
        _needsReLogin.value = false
    }

    /**
     * Ensures a valid Spotify access token is available. If the current token
     * is expired, acquires the shared mutex and refreshes it via sp_dc cookie.
     * Only one refresh can happen at a time across the entire app.
     *
     * @return true if a valid token is set on [Spotify.accessToken], false otherwise
     */
    suspend fun ensureAuthenticated(): Boolean {
        val settings = dataStore.data.first()
        val accessToken = settings[SpotifyAccessTokenKey] ?: ""
        val expiry = settings[SpotifyTokenExpiryKey] ?: 0L

        if (accessToken.isEmpty()) {
            Timber.d("SpotifyTokenManager: no token stored, provisioning anonymous")
            return provisionAnonymousToken()
        }

        if (System.currentTimeMillis() < expiry) {
            Spotify.accessToken = accessToken
            return true
        }

        // Shield the mutex acquire AND the refresh from caller cancellation: a caller in a
        // forgotten Compose scope can cancel mid-refresh, leaving the token unrefreshed and
        // every personalised shelf missing until the next cold start.
        return try {
            withContext(NonCancellable) {
                refreshMutex.withLock {
                    // Re-read after acquiring lock — another caller may have already refreshed
                    val freshSettings = dataStore.data.first()
                    val freshToken = freshSettings[SpotifyAccessTokenKey] ?: ""
                    val freshExpiry = freshSettings[SpotifyTokenExpiryKey] ?: 0L

                    if (freshToken.isNotEmpty() && System.currentTimeMillis() < freshExpiry) {
                        Spotify.accessToken = freshToken
                        Timber.d("SpotifyTokenManager: token already refreshed by another caller")
                        return@withLock true
                    }

                    val spDc = freshSettings[SpotifySpDcKey] ?: ""
                    val spKey = freshSettings[SpotifySpKeyKey] ?: ""
                    if (spDc.isEmpty()) {
                        Timber.w("SpotifyTokenManager: no sp_dc cookie available, provisioning anonymous")
                        return@withLock provisionAnonymousTokenUnlocked()
                    }

                    Timber.d("SpotifyTokenManager: token expired, refreshing via cookie...")

                    SpotifyAuth.fetchAccessToken(spDc, spKey).fold(
                        onSuccess = { token ->
                            Spotify.accessToken = token.accessToken
                            dataStore.edit { prefs ->
                                prefs[SpotifyAccessTokenKey] = token.accessToken
                                prefs[SpotifyTokenExpiryKey] = token.accessTokenExpirationTimestampMs
                            }
                            _needsReLogin.value = false
                            Timber.d("SpotifyTokenManager: token refreshed successfully")
                            true
                        },
                        onFailure = { e ->
                            if (e is CancellationException) {
                                Timber.d("SpotifyTokenManager: refresh cancelled by caller")
                                return@fold false
                            }
                            Timber.e(e, "SpotifyTokenManager: refresh FAILED")

                            val isCookieExpired = e.message?.contains("anonymous") == true ||
                                e.message?.contains("expired") == true
                            if (isCookieExpired) {
                                Timber.w("SpotifyTokenManager: cookie expired, clearing session")
                                dataStore.edit { prefs ->
                                    prefs.remove(SpotifyAccessTokenKey)
                                    prefs.remove(SpotifySpDcKey)
                                    prefs.remove(SpotifySpKeyKey)
                                    prefs.remove(SpotifyTokenExpiryKey)
                                }
                                Spotify.accessToken = null
                                _needsReLogin.value = true
                            }

                            false
                        },
                    )
                }
            }
        } catch (e: CancellationException) {
            Timber.d("SpotifyTokenManager: ensureAuthenticated cancelled")
            Spotify.accessToken?.isNotEmpty() == true
        }
    }

    /**
     * Provisions a no-login anonymous web-player token so Spotify home content
     * (trending/popular/charts sections) works without an account.
     */
    private suspend fun provisionAnonymousToken(): Boolean = try {
        withContext(NonCancellable) { refreshMutex.withLock { provisionAnonymousTokenUnlocked() } }
    } catch (e: CancellationException) {
        Timber.d("SpotifyTokenManager: anonymous provisioning cancelled")
        Spotify.accessToken?.isNotEmpty() == true
    }

    /** Body of [provisionAnonymousToken] for callers that already hold [refreshMutex]. */
    private suspend fun provisionAnonymousTokenUnlocked(): Boolean {
        val settings = dataStore.data.first()
        val token = settings[SpotifyAccessTokenKey] ?: ""
        val expiry = settings[SpotifyTokenExpiryKey] ?: 0L
        if (token.isNotEmpty() && System.currentTimeMillis() < expiry) {
            Spotify.accessToken = token
            return true
        }

        return SpotifyAuth.fetchAnonymousAccessToken().fold(
            onSuccess = {
                Spotify.accessToken = it.accessToken
                dataStore.edit { prefs ->
                    prefs[SpotifyAccessTokenKey] = it.accessToken
                    prefs[SpotifyTokenExpiryKey] = it.accessTokenExpirationTimestampMs
                    prefs[SpotifyAnonymousHomeKey] = true
                }
                Timber.d("SpotifyTokenManager: anonymous token provisioned")
                true
            },
            onFailure = { e ->
                if (e is CancellationException) {
                    Timber.d("SpotifyTokenManager: anonymous provisioning cancelled mid-call")
                    return@fold Spotify.accessToken?.isNotEmpty() == true
                }
                Timber.e(e, "SpotifyTokenManager: anonymous token provisioning FAILED")
                Spotify.accessToken = null
                false
            },
        )
    }

    fun clearReLoginFlag() {
        _needsReLogin.value = false
    }
}
