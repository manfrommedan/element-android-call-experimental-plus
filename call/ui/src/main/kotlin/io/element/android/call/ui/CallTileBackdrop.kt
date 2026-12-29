/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalInspectionMode
import io.element.android.call.ui.theme.ElementCallTheme
import io.element.android.call.ui.theme.avatarBackground

/** Null keeps the standard tile. A muted or interrupted camera still gets its colour, never stale speech. */
internal fun CallTileData.backdropLevel(nativePlus: Boolean, level: Float?): Float? = when {
    !nativePlus || isScreenShare || ring == CallRing.NOT_SENT -> null
    isMuted || isMediaInterrupted || !hasDetail || ring != null || lobbyCamera != null -> 0f
    else -> level?.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0f
}

@Composable
internal fun CallTileBackdrop(userId: String?, level: Float, waiting: Boolean) {
    val colors = ElementCallTheme.colors
    val tint = userId?.let(::avatarBackground) ?: colors.iconAccent
    val intensity = if (waiting && !LocalInspectionMode.current && !rememberReduceMotion()) {
        rememberInfiniteTransition(label = "Waiting").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2_400), RepeatMode.Reverse),
            label = "Call glow",
        )
    } else {
        animateFloatAsState(level, tween(240), label = "Participant voice")
    }
    Spacer(
        Modifier.fillMaxSize().drawWithCache {
            if (size.minDimension <= 0f) return@drawWithCache onDrawBehind {}
            val halo = Brush.radialGradient(
                colors = listOf(tint, tint.copy(alpha = 0f)),
                center = Offset(size.width * 0.38f, size.height * 0.36f),
                radius = size.maxDimension * 0.78f,
            )
            onDrawBehind {
                drawRect(colors.bgSubtlePrimary)
                drawRect(halo, alpha = 0.52f + 0.34f * intensity.value)
            }
        }
    )
}
