/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.element.android.call.ui.preview.ElementCallPreview
import io.element.android.call.ui.preview.PreviewsDayNight
import io.element.android.call.ui.theme.ElementCallTheme
import kotlinx.coroutines.delay

@Composable
internal fun CallEndedScreen(duration: String, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(duration) {
        delay(accessibility?.calculateRecommendedTimeoutMillis(2_000L, containsText = true, containsControls = true) ?: 2_000L)
        onClose()
    }
    Column(
        modifier = modifier.fillMaxSize().background(ElementCallTheme.colors.bgCanvas).safeDrawingPadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.element_call_call_ended), style = ElementCallTheme.typography.headingMdBold, color = ElementCallTheme.colors.textPrimary)
        Text(duration, style = ElementCallTheme.typography.bodyLgMedium, color = ElementCallTheme.colors.textSecondary)
        TextButton(onClick = onClose) {
            Text(stringResource(R.string.element_call_action_close), color = ElementCallTheme.colors.textPrimary)
        }
    }
}

@PreviewsDayNight
@Composable
internal fun CallEndedScreenPreview() = ElementCallPreview {
    CallEndedScreen(duration = "04:32", onClose = {})
}
