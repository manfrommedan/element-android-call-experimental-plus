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
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.element.android.call.ui.theme.ElementCallTheme
import io.element.android.call.ui.theme.avatarBackground

/** Null keeps the standard tile. A muted or interrupted camera still gets its colour, never stale speech. */
internal fun CallTileData.backdropLevel(nativePlus: Boolean, level: Float?): Float? = when {
    !nativePlus || isScreenShare || ring == CallRing.NOT_SENT -> null
    isMuted || isMediaInterrupted || !hasDetail || ring != null || lobbyCamera != null -> 0f
    else -> level?.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0f
}

@Composable
internal fun CallTileBackdrop(userId: String?, waiting: Boolean, speaking: Boolean? = null) {
    val colors = ElementCallTheme.colors
    val tint = userId?.let(::avatarBackground) ?: colors.iconAccent
    val motion = (waiting || speaking != null) && !LocalInspectionMode.current && !rememberReduceMotion()
    val intensity = if (waiting && motion) {
        rememberInfiniteTransition(label = "Waiting").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2_400), RepeatMode.Reverse),
            label = "Call glow",
        )
    } else if (motion) {
        // Follow speaker changes, not each microphone sample.
        animateFloatAsState(if (speaking == true) 0.6f else 0f, tween(320), label = "Speaker glow")
    } else {
        null
    }
    Spacer(
        Modifier.fillMaxSize().drawWithCache {
            if (size.minDimension <= 0f) return@drawWithCache onDrawBehind {}
            val halo = Brush.radialGradient(
                colors = listOf(tint, tint.copy(alpha = 0f)),
                center = Offset(size.width * 0.38f, size.height * 0.36f),
                radius = size.maxDimension * 0.78f,
            )
            val reflection = Brush.radialGradient(
                colors = listOf(colors.iconAccent, colors.iconAccent.copy(alpha = 0f)),
                center = Offset(size.width * 0.88f, size.height * 0.82f),
                radius = size.maxDimension * 0.68f,
            )
            onDrawBehind {
                drawRect(colors.bgSubtlePrimary)
                drawRect(halo, alpha = 0.52f + 0.34f * (intensity?.value ?: 0f))
                drawRect(reflection, alpha = 0.16f)
            }
        }
    )
}

/** The meter already reports decibels. Ignore changes smaller than one visible step. */
internal fun Float.voiceIntensity(): Float = (this * 16).toInt() / 16f

/** The meter occupies the microphone's slot even at rest, so speech never shifts the name. */
@Composable
internal fun VoiceMeter(level: Float, modifier: Modifier = Modifier) {
    val attack = animateFloatAsState(level, tween(90), label = "Speech peak")
    val tail = animateFloatAsState(level, tween(260), label = "Speech tail")
    val colors = ElementCallTheme.colors
    Spacer(
        modifier.size(14.dp).drawWithCache {
            val ink = Brush.verticalGradient(listOf(colors.onOverlay, colors.iconAccent))
            val step = size.width / 4f
            val stroke = step * 0.62f
            onDrawBehind {
                val peak = attack.value
                val sustain = tail.value
                for (i in 0..2) {
                    val amplitude = when (i) {
                        0 -> sustain * 0.65f
                        1 -> peak
                        else -> peak * 0.35f + sustain * 0.45f
                    }
                    val x = step * (i + 1)
                    val half = size.height * (0.045f + 0.36f * amplitude)
                    drawLine(ink, Offset(x, center.y - half), Offset(x, center.y + half), stroke, StrokeCap.Round)
                }
            }
        }
    )
}

@Composable
internal fun TileVoiceHalo(avatarSize: Dp, level: Float, expanded: Boolean = false) {
    val envelope = animateFloatAsState(level, tween(180), label = "Avatar voice")
    val brush = ElementCallTheme.colors.borderActiveSpeaker
    val accent = ElementCallTheme.colors.sharingAccent
    Spacer(
        Modifier.size(avatarSize * if (expanded) 2.2f else 1.4f).drawWithCache {
            val radius = avatarSize.toPx() / 2f
            val aura = if (expanded) {
                Brush.radialGradient(
                    0.4f to accent,
                    0.68f to accent.copy(alpha = 0.42f),
                    1f to accent.copy(alpha = 0f),
                    radius = radius * 2.2f,
                )
            } else {
                null
            }
            onDrawBehind {
                val energy = envelope.value
                if (aura != null) drawRect(aura, alpha = 0.22f + energy * 0.52f)
                if (energy > 0f) {
                    scale(1f + 0.08f * energy, 1f) {
                        drawCircle(brush, radius * (1.05f + 0.2f * energy), alpha = 0.3f * energy)
                    }
                    drawCircle(brush, radius * (1.02f + 0.09f * energy), alpha = 0.7f * energy)
                }
            }
        }
    )
}
