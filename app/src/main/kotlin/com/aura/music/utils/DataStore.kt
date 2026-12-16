/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.aura.music.utils

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.aura.music.extensions.toEnum
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.properties.ReadOnlyProperty
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

@Volatile private var dataStoreInstance: DataStore<Preferences>? = null
private val dataStoreLock = Any()
private val profileDataStoreDelegates = ConcurrentHashMap<String, ReadOnlyProperty<Context, DataStore<Preferences>>>()

fun Context.dataStoreForProfile(id: String): DataStore<Preferences> {
    File(filesDir, "profiles/$id").mkdirs()
    val delegate = profileDataStoreDelegates.getOrPut(id) {
        preferencesDataStore(name = "profile_${id}_settings")
    }
    return delegate.getValue(this, ::dataStore)
}

/** The active profile's DataStore, resolved through Hilt's ProfileStore. */
fun Context.activeProfileDataStore(): DataStore<Preferences> =
    dagger.hilt.android.EntryPointAccessors.fromApplication(
        applicationContext,
        com.aura.music.di.ProfileStoreEntryPoint::class.java,
    ).profileStore().activeDataStore()

/**
 * Like [rememberPreference] but backed by the active profile's DataStore. Used for per-profile
 * state (Spotify login tokens/identity): the login flow writes there, so readers must too.
 */
@Composable
fun <T> rememberProfilePreference(
    key: Preferences.Key<T>,
    defaultValue: T,
): MutableState<T> {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val profileStore = remember(context) {
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            context.applicationContext,
            com.aura.music.di.ProfileStoreEntryPoint::class.java,
        ).profileStore()
    }
    val activeProfileId by profileStore.activeProfileId.collectAsStateWithLifecycle()
    // The store has to follow the active profile. Resolving it once left every reader here —
    // the login state included — collecting the store of the profile the screen was first
    // composed under, so after a switch the screen showed the previous profile's login until
    // the process restarted, and a login wrote tokens nobody was watching.
    val dataStore = remember(context, activeProfileId) {
        activeProfileId?.let { profileStore.dataStoreFor(it) }
            ?: context.activeProfileDataStore()
    }

    val state =
        remember(dataStore) {
            dataStore.data
                .map { it[key] ?: defaultValue }
                .distinctUntilChanged()
        }.collectAsStateWithLifecycle(defaultValue)

    return remember(dataStore) {
        object : MutableState<T> {
            override var value: T
                get() = state.value
                set(value) {
                    coroutineScope.launch {
                        dataStore.edit { it[key] = value }
                    }
                }

            override fun component1() = value

            override fun component2(): (T) -> Unit = { value = it }
        }
    }
}

val Context.dataStore: DataStore<Preferences>
    get() {
        dataStoreInstance?.let { return it }
        synchronized(dataStoreLock) {
            dataStoreInstance?.let { return it }
            // Ensure the datastore parent directory exists before DataStore init.
            // On Samsung One UI 8.5+/Android 16 the directory can be missing after
            // deep sleep, causing IOException in FileStorageConnection.writeScope()
            // that crashes the process and triggers a soft reboot.
            File(filesDir, "datastore").mkdirs()
            return preferencesDataStore(name = "settings")
                .getValue(this, ::dataStore)
                .also { dataStoreInstance = it }
        }
    }

/**
 * Safe DataStore write that ensures the parent directory exists before every edit.
 * Catches and reports IOException instead of crashing the coroutine scope.
 * Returns true if the write succeeded, false if it failed.
 */
suspend fun Context.safeDataStoreEdit(
    transform: suspend (MutablePreferences) -> Unit,
): Boolean {
    return try {
        File(filesDir, "datastore").mkdirs()
        dataStore.edit(transform)
        true
    } catch (e: IOException) {
        Timber.e(e, "DataStore edit failed")
        reportException(e)
        false
    }
}

/**
 * In-memory mirror of the Preferences DataStore.
 *
 * Why: the legacy `get(key)` operator was implemented as `runBlocking(IO) { data.first() }`
 * and is called ~500 times across the app, many of them from Composable init paths and
 * Service lifecycle methods on the main thread. Each call subscribes to the flow, awaits
 * first emission, unsubscribes — a few ms per call, but cumulative (and the very first
 * call blocks on disk I/O for 200ms-2s).
 *
 * After [installSnapshotCollector] runs, every subsequent read is a Map lookup. Reads
 * that happen before the collector has emitted still fall back to the original blocking
 * path, so behavior is unchanged for early-boot reads.
 */
@Volatile
private var prefsSnapshot: Preferences? = null

fun installPreferencesSnapshotCollector(
    scope: CoroutineScope,
    dataStore: DataStore<Preferences>,
) {
    scope.launch(Dispatchers.IO) {
        dataStore.data.collect { prefsSnapshot = it }
    }
}

operator fun <T> DataStore<Preferences>.get(key: Preferences.Key<T>): T? {
    // The snapshot mirrors only the global store. A per-profile store must never read it,
    // or profile-scoped keys (Spotify session) silently resolve to the global store's values.
    if (this === dataStoreInstance) {
        prefsSnapshot?.let { return it[key] }
    }
    return runBlocking(Dispatchers.IO) {
        data.first()[key]
    }
}

fun <T> DataStore<Preferences>.get(
    key: Preferences.Key<T>,
    defaultValue: T,
): T {
    if (this === dataStoreInstance) {
        prefsSnapshot?.let { return it[key] ?: defaultValue }
    }
    return runBlocking(Dispatchers.IO) {
        data.first()[key] ?: defaultValue
    }
}

fun <T> preference(
    context: Context,
    key: Preferences.Key<T>,
    defaultValue: T,
) = ReadOnlyProperty<Any?, T> { _, _ -> context.dataStore[key] ?: defaultValue }

inline fun <reified T : Enum<T>> enumPreference(
    context: Context,
    key: Preferences.Key<String>,
    defaultValue: T,
) = ReadOnlyProperty<Any?, T> { _, _ -> context.dataStore[key].toEnum(defaultValue) }

@Composable
fun <T> rememberPreference(
    key: Preferences.Key<T>,
    defaultValue: T,
): MutableState<T> {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val state =
        remember {
            context.dataStore.data
                .map { it[key] ?: defaultValue }
                .distinctUntilChanged()
        }.collectAsStateWithLifecycle(defaultValue)

    return remember {
        object : MutableState<T> {
            override var value: T
                get() = state.value
                set(value) {
                    coroutineScope.launch {
                        context.safeDataStoreEdit {
                            it[key] = value
                        }
                    }
                }

            override fun component1() = value

            override fun component2(): (T) -> Unit = { value = it }
        }
    }
}

@Composable
inline fun <reified T : Enum<T>> rememberEnumPreference(
    key: Preferences.Key<String>,
    defaultValue: T,
): MutableState<T> {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val state =
        remember {
            context.dataStore.data
                .map { it[key].toEnum(defaultValue = defaultValue) }
                .distinctUntilChanged()
        }.collectAsStateWithLifecycle(defaultValue)

    return remember {
        object : MutableState<T> {
            override var value: T
                get() = state.value
                set(value) {
                    coroutineScope.launch {
                        context.safeDataStoreEdit {
                            it[key] = value.name
                        }
                    }
                }

            override fun component1() = value

            override fun component2(): (T) -> Unit = { value = it }
        }
    }
}
