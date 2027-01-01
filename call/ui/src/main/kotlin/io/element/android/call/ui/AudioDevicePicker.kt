/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import io.element.android.call.api.audio.CallAudioDevice
import io.element.android.call.api.audio.CallAudioDeviceType
import io.element.android.call.ui.preview.ElementCallPreview
import io.element.android.call.ui.preview.PreviewsDayNight
import io.element.android.call.ui.theme.ElementCallTheme
import kotlinx.collections.immutable.ImmutableList

/**
 * Everywhere the call could come out of, with the current route ticked.
 *
 * The WebView path cannot show this: there, Element Call owns the picker inside the page and Android
 * only enumerates devices for it and applies what it picks back. Owning both halves is what makes a
 * headset paired mid-call simply appear in this list.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioDevicePicker(
    devices: ImmutableList<CallAudioDevice>,
    selectedDevice: CallAudioDevice?,
    onSelect: (CallAudioDevice) -> Unit,
    onDismiss: () -> Unit,
    nativePlus: Boolean = false,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden),
        // The one surface here that Material would otherwise paint from the *host's* theme. Everything
        // drawn on it uses this component's palette, so a host with a light theme got the call's
        // near-white text on a white sheet. The sample never showed it: its MaterialTheme is dark.
        containerColor = ElementCallTheme.colors.bgSubtlePrimary,
        contentColor = ElementCallTheme.colors.textPrimary,
    ) {
        Column(modifier = Modifier.navigationBarsPadding().verticalScroll(rememberScrollState())) {
            Text(
                text = stringResource(R.string.element_call_audio_output_title),
                style = ElementCallTheme.typography.bodyLgMedium,
                color = ElementCallTheme.colors.textPrimary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
            // Routing priority changes with the call mode. Keep the menu in a stable order.
            val outputs = remember(devices, nativePlus) {
                if (!nativePlus) return@remember devices
                devices.sortedBy {
                    when (it.type) {
                        CallAudioDeviceType.SPEAKER -> 0
                        CallAudioDeviceType.EARPIECE -> 1
                        CallAudioDeviceType.BLUETOOTH -> 3
                        else -> 2
                    }
                }
            }
            outputs.forEach { device ->
                AudioDeviceRow(
                    device = device,
                    isSelected = device.id == selectedDevice?.id && device.type == selectedDevice.type,
                    nativePlus = nativePlus,
                    onClick = {
                        if (!nativePlus || device.id != selectedDevice?.id || device.type != selectedDevice.type) onSelect(device)
                        onDismiss()
                    },
                )
            }
        }
    }
}

@Composable
private fun AudioDeviceRow(
    device: CallAudioDevice,
    isSelected: Boolean,
    onClick: () -> Unit,
    nativePlus: Boolean = false,
) {
    val colors = ElementCallTheme.colors
    val active = nativePlus && isSelected
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (nativePlus) Modifier.padding(horizontal = 12.dp, vertical = 2.dp).clip(RoundedCornerShape(18.dp)) else Modifier)
            .then(if (active) Modifier.background(colors.iconAccent.copy(alpha = 0.13f)) else Modifier)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            imageVector = device.type.icon(nativePlus),
            contentDescription = null,
            tint = if (active) colors.iconAccent else colors.iconSecondary,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = device.label(nativePlus),
                style = if (active) ElementCallTheme.typography.bodyMdMedium else ElementCallTheme.typography.bodyMdRegular,
                color = if (active) colors.iconAccent else colors.textPrimary,
                maxLines = if (nativePlus) 2 else 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isSelected) {
            Icon(
                imageVector = ElementCallTheme.icons.selected,
                contentDescription = stringResource(if (nativePlus) R.string.element_call_output_active_android else R.string.element_call_a11y_selected),
                tint = ElementCallTheme.colors.iconAccent,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * What to call this device.
 *
 * Built here rather than in the audio layer so the type names can be translated. External hardware
 * gets its own name where it has one - "Bluetooth" alone is useless when two headsets are paired.
 */
@Composable
internal fun CallAudioDevice.label(nativePlus: Boolean): String {
    if (nativePlus && type == CallAudioDeviceType.EARPIECE) return stringResource(R.string.element_call_output_earpiece_android)
    val typeName = stringResource(type.labelRes())
    return if (type.isBuiltIn || productName.isNullOrBlank()) typeName else productName!!
}

private fun CallAudioDeviceType.labelRes(): Int = when (this) {
    CallAudioDeviceType.BLUETOOTH -> R.string.element_call_audio_device_bluetooth
    CallAudioDeviceType.USB_HEADSET,
    CallAudioDeviceType.USB_DEVICE,
    CallAudioDeviceType.USB_ACCESSORY -> R.string.element_call_audio_device_usb
    CallAudioDeviceType.WIRED_HEADSET,
    CallAudioDeviceType.WIRED_HEADPHONES -> R.string.element_call_audio_device_headphones
    CallAudioDeviceType.EARPIECE -> R.string.element_call_audio_device_earpiece
    CallAudioDeviceType.SPEAKER -> R.string.element_call_audio_device_speaker
}

/**
 * Native+ uses the same handset in the picker and controls. A crossed-out speaker reads as mute.
 * Wired and USB headsets share the headphones icon and are told apart by their label.
 */
@Composable
internal fun CallAudioDeviceType.icon(nativePlus: Boolean = false) = when (this) {
    CallAudioDeviceType.BLUETOOTH -> ElementCallTheme.icons.bluetooth
    CallAudioDeviceType.USB_HEADSET,
    CallAudioDeviceType.USB_DEVICE,
    CallAudioDeviceType.USB_ACCESSORY,
    CallAudioDeviceType.WIRED_HEADSET,
    CallAudioDeviceType.WIRED_HEADPHONES -> ElementCallTheme.icons.headphones
    CallAudioDeviceType.EARPIECE -> if (nativePlus) ElementCallTheme.icons.voiceCall else ElementCallTheme.icons.earpiece
    CallAudioDeviceType.SPEAKER -> ElementCallTheme.icons.speaker
}

// The sheet itself cannot be previewed - a ModalBottomSheet needs a real window - so the rows it is
// made of are previewed instead, which is where all the per-device rendering actually lives.
@PreviewsDayNight
@Composable
internal fun AudioDeviceRowPreview(@PreviewParameter(CallAudioDevicePreviewParam::class) device: CallAudioDevice) = ElementCallPreview {
    AudioDeviceRow(device = device, isSelected = device.type == CallAudioDeviceType.BLUETOOTH, onClick = {})
}

@PreviewsDayNight
@Composable
internal fun ActiveAudioDeviceRowPreview(@PreviewParameter(CallAudioDevicePreviewParam::class) device: CallAudioDevice) = ElementCallPreview {
    AudioDeviceRow(device = device, isSelected = true, nativePlus = true, onClick = {})
}

open class CallAudioDevicePreviewParam : PreviewParameterProvider<CallAudioDevice> {
    override val values: Sequence<CallAudioDevice>
        get() = sequenceOf(
            CallAudioDevice(id = 1, type = CallAudioDeviceType.EARPIECE, productName = null),
            CallAudioDevice(id = 2, type = CallAudioDeviceType.SPEAKER, productName = null),
            // Named hardware: the type alone is useless when two headsets are paired.
            CallAudioDevice(id = 3, type = CallAudioDeviceType.BLUETOOTH, productName = "WH-1000XM4"),
            CallAudioDevice(id = 4, type = CallAudioDeviceType.WIRED_HEADSET, productName = "Wired headset"),
        )
}

/** The phone's other speaker when the earpiece and the speaker are the only choices, or null when the picker is needed. */
internal fun List<CallAudioDevice>.builtInToggleTarget(selected: CallAudioDevice?): CallAudioDevice? =
    takeIf { size == 2 && all { it.type.isBuiltIn } }?.firstOrNull { it != selected }
