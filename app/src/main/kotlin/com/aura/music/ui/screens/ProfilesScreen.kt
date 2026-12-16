/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.aura.music.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.aura.music.R
import com.aura.music.di.ProfileStoreEntryPoint
import com.aura.music.ui.aura.AuraMock
import com.aura.music.ui.aura.AuraPillButton
import com.aura.music.ui.aura.AuraText
import com.aura.music.ui.aura.apx
import com.aura.music.ui.aura.auraFocused
import com.aura.music.ui.aura.ProfileAvatar
import com.aura.music.ui.aura.requestFocusSafely
import com.aura.music.ui.component.AuraTextField
import com.aura.music.utils.Profile
import com.aura.music.utils.ProfileAvatars
import com.aura.music.utils.SpotifyTokenManager
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@Composable
fun ProfilesScreen(navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val profileStore = remember(context) {
        EntryPointAccessors
            .fromApplication(context.applicationContext, ProfileStoreEntryPoint::class.java)
            .profileStore()
    }

    val activeProfileId by profileStore.activeProfileId.collectAsStateWithLifecycle()
    var profiles by remember { mutableStateOf<List<Profile>>(emptyList()) }
    var profileToDelete by remember { mutableStateOf<Profile?>(null) }
    var profileToRename by remember { mutableStateOf<Profile?>(null) }
    var profileToCustomize by remember { mutableStateOf<Profile?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(activeProfileId) {
        profiles = withContext(Dispatchers.IO) { profileStore.profiles() }
    }

    fun switchTo(profile: Profile) {
        scope.launch(Dispatchers.IO) {
            profileStore.switchProfile(profile.id)
            SpotifyTokenManager.reinit(profileStore.activeDataStore())
            SpotifyTokenManager.ensureAuthenticated()
            withContext(Dispatchers.Main) {
                navController.navigate("home") {
                    popUpTo("home") { inclusive = false }
                    launchSingleTop = true
                }
            }
        }
    }

    fun addProfile() {
        val id = "profile_" + UUID.randomUUID().toString().take(8)
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val number = profiles.size + 1
                profileStore.createProfile(
                    id,
                    context.getString(R.string.profile_default) + " $number",
                )
            }
            result.fold(
                onSuccess = {
                    SpotifyTokenManager.reinit(profileStore.activeDataStore())
                    SpotifyTokenManager.ensureAuthenticated()
                    withContext(Dispatchers.Main) {
                        profiles = profileStore.profiles()
                        navController.navigate("home") {
                            popUpTo("home") { inclusive = false }
                            launchSingleTop = true
                        }
                    }
                },
                onFailure = {
                    withContext(Dispatchers.Main) {
                        errorMessage = context.getString(R.string.profile_create_failed)
                    }
                },
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 48.apx(), vertical = 32.apx()),
        verticalArrangement = Arrangement.spacedBy(18.apx()),
    ) {
        AuraText(stringResource(R.string.profiles), px = 56, weight = FontWeight.Bold)
        AuraText(stringResource(R.string.profile_switch), px = 28, color = AuraMock.Muted)
        Spacer(Modifier.height(10.apx()))

        profiles.forEach { profile ->
            val isActive = profile.id == activeProfileId
            ProfileRow(
                profile = profile,
                isActive = isActive,
                onSelect = { if (!isActive) switchTo(profile) },
                onRename = { profileToRename = profile },
                onCustomize = { profileToCustomize = profile },
                onDelete = if (isActive) null else ({ profileToDelete = profile }),
            )
        }

        errorMessage?.let { message ->
            AuraText(message, px = 24, color = AuraMock.Primary)
        }

        Spacer(Modifier.height(8.apx()))
        AuraPillButton(
            label = stringResource(R.string.profile_create),
            icon = R.drawable.aura_ic_plus,
            filled = true,
            onClick = ::addProfile,
        )
    }

    profileToRename?.let { profile ->
        RenameProfileDialog(
            profile = profile,
            onDismiss = { profileToRename = null },
            onConfirm = { newName ->
                scope.launch(Dispatchers.IO) {
                    profileStore.renameProfile(profile.id, newName)
                    withContext(Dispatchers.Main) {
                        profiles = profileStore.profiles()
                        profileToRename = null
                    }
                }
            },
        )
    }

    profileToCustomize?.let { profile ->
        CustomizeProfileDialog(
            profile = profile,
            onDismiss = { profileToCustomize = null },
            onAvatarSelected = { avatarId ->
                scope.launch(Dispatchers.IO) {
                    profileStore.setAvatar(profile.id, avatarId)
                    withContext(Dispatchers.Main) {
                        profiles = profileStore.profiles()
                        profileToCustomize = null
                    }
                }
            },
        )
    }

    profileToDelete?.let { profile ->
        AlertDialog(
            onDismissRequest = { profileToDelete = null },
            containerColor = AuraMock.Panel,
            title = {
                AuraText(stringResource(R.string.profile_delete), px = 36, weight = FontWeight.Bold)
            },
            text = {
                AuraText(
                    value = stringResource(R.string.profile_delete_confirm) + "\n\n" + profile.displayName,
                    px = 26,
                    color = AuraMock.Muted,
                    maxLines = 4,
                )
            },
            confirmButton = {
                AuraPillButton(
                    label = stringResource(R.string.profile_delete),
                    icon = R.drawable.aura_ic_trash_2,
                    filled = true,
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            runCatching { profileStore.deleteProfile(profile.id) }
                                .onSuccess {
                                    profiles = profileStore.profiles()
                                }
                                .onFailure { throwable ->
                                    withContext(Dispatchers.Main) {
                                        errorMessage = throwable.message
                                    }
                                }
                            withContext(Dispatchers.Main) { profileToDelete = null }
                        }
                    },
                )
            },
            dismissButton = {
                AuraPillButton(
                    label = stringResource(R.string.profile_delete_cancel),
                    onClick = { profileToDelete = null },
                )
            },
        )
    }
}

@Composable
private fun ProfileRow(
    profile: Profile,
    isActive: Boolean,
    onSelect: () -> Unit,
    onRename: () -> Unit,
    onCustomize: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    // The row itself must NOT be focusable: a focusable parent swallows directional focus, so
    // the rename/picture/delete buttons inside it could never be reached with the remote.
    // Switch segment and each icon are sibling focus stops instead.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(AuraMock.Panel)
            .padding(horizontal = 28.apx(), vertical = 20.apx()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .auraFocused()
                .clickable(onClick = onSelect),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProfileAvatar(avatarId = profile.avatarId, size = 72.apx())
            Spacer(Modifier.width(24.apx()))
            Column(modifier = Modifier.weight(1f)) {
                AuraText(profile.displayName, px = 32, weight = FontWeight.Medium)
                if (isActive) {
                    AuraText(stringResource(R.string.profile_active), px = 24, color = AuraMock.Muted)
                }
            }
        }
        ProfileIconButton(R.drawable.aura_ic_pencil, stringResource(R.string.profile_rename), onRename)
        ProfileIconButton(R.drawable.aura_ic_image, stringResource(R.string.profile_avatar), onCustomize)
        if (onDelete != null) {
            ProfileIconButton(R.drawable.aura_ic_trash_2, stringResource(R.string.profile_delete), onDelete)
        }
    }
}

@Composable
private fun ProfileIconButton(iconRes: Int, description: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(72.apx())
            .clip(CircleShape)
            .auraFocused()
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = description,
            tint = AuraMock.Muted,
            modifier = Modifier.size(36.apx()),
        )
    }
}

private const val RenameFocusChecks = 30
private const val RenameFocusIntervalMs = 200L

@Composable
private fun RenameProfileDialog(
    profile: Profile,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    // Held as TextFieldValue, not String: recomposing `TextFieldValue(value)` from the string on
    // every keystroke resets the selection to the end, and the caret fight is what made the
    // dialog's focus (and with it the soft keyboard) bounce instead of staying put.
    var name by remember(profile.id) {
        mutableStateOf(TextFieldValue(profile.displayName, TextRange(profile.displayName.length)))
    }
    val fieldFocus = remember { FocusRequester() }
    LaunchedEffect(profile.id) {
        // The dialog window is not measured yet on the first pass, so retry until the field lands.
        var tries = 0
        while (tries < RenameFocusChecks && !fieldFocus.requestFocusSafely()) {
            delay(RenameFocusIntervalMs)
            tries++
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AuraMock.Panel,
        title = {
            AuraText(stringResource(R.string.profile_rename), px = 36, weight = FontWeight.Bold)
        },
        text = {
            AuraTextField(
                value = name,
                onValueChange = { name = it },
                label = { AuraText(stringResource(R.string.profile_name), px = 24, color = AuraMock.Muted) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    if (name.text.isNotBlank()) onConfirm(name.text.trim())
                }),
                fieldFocus = fieldFocus,
            )
        },
        confirmButton = {
            AuraPillButton(
                label = stringResource(R.string.profile_save),
                filled = true,
                onClick = {
                    if (name.text.isNotBlank()) onConfirm(name.text.trim())
                },
            )
        },
        dismissButton = {
            AuraPillButton(
                label = stringResource(R.string.profile_delete_cancel),
                onClick = onDismiss,
            )
        },
    )
}

@Composable
private fun CustomizeProfileDialog(
    profile: Profile,
    onDismiss: () -> Unit,
    onAvatarSelected: (String?) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AuraMock.Panel,
        title = {
            AuraText(stringResource(R.string.profile_avatar), px = 36, weight = FontWeight.Bold)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.apx())) {
                AuraText(profile.displayName, px = 28, color = AuraMock.Muted)
                Row(horizontalArrangement = Arrangement.spacedBy(14.apx())) {
                    ProfileAvatars.presets.take(6).forEach { preset ->
                        Box(
                            modifier = Modifier
                                .auraFocused()
                                .clickable { onAvatarSelected(preset.id) },
                        ) {
                            ProfileAvatar(avatarId = preset.id, size = 72.apx())
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(14.apx())) {
                    ProfileAvatars.presets.drop(6).forEach { preset ->
                        Box(
                            modifier = Modifier
                                .auraFocused()
                                .clickable { onAvatarSelected(preset.id) },
                        ) {
                            ProfileAvatar(avatarId = preset.id, size = 72.apx())
                        }
                    }
                }
            }
        },
        confirmButton = {
            AuraPillButton(
                label = stringResource(R.string.profile_delete_cancel),
                onClick = onDismiss,
            )
        },
        dismissButton = {},
    )
}
