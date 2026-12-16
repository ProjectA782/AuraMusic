/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.aura.music.ui.aura

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import com.aura.music.R
import com.aura.music.utils.ProfileAvatars

/** A profile's preset picture: a DiceBear face clipped to a disc, or the person glyph when unset. */
@Composable
fun ProfileAvatar(
    avatarId: String?,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val preset = ProfileAvatars.preset(avatarId)
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(if (preset != null) Color(preset.background) else AuraMock.Primary),
        contentAlignment = Alignment.Center,
    ) {
        if (preset != null) {
            Image(
                painter = painterResource(preset.imageRes),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(size),
            )
        } else {
            Icon(
                painter = painterResource(R.drawable.aura_ic_user),
                contentDescription = null,
                tint = AuraMock.OnPrimary,
                modifier = Modifier.size(size * 0.52f),
            )
        }
    }
}
