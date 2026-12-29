/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.element.android.call.api.ElementCallConnection
import io.element.android.call.api.ElementCallController
import io.element.android.call.api.rtc.MatrixRtcCameraBackground
import io.element.android.call.api.rtc.MatrixRtcCameraEffect
import io.element.android.call.api.rtc.MatrixRtcCameraEffectStatus
import io.element.android.call.api.rtc.MatrixRtcCameraEffects
import io.element.android.call.ui.theme.ElementCallTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CameraEffectsWindow(
    controller: ElementCallController,
    isFloating: Boolean,
    content: @Composable () -> Unit,
) {
    val visible by remember(controller) {
        controller.state.map { call ->
            val connection = call?.connection
            val canPreview = connection == ElementCallConnection.Connected ||
                connection is ElementCallConnection.Lobby && !connection.isLoading
            call != null && canPreview && call.isMaximized && call.isCameraEnabled && call.isCameraPermissionGranted
        }.distinctUntilChanged()
    }.collectAsState(initial = false)
    val effects = controller.cameraEffects
    val scope = rememberCoroutineScope()
    var pendingPhoto by remember { mutableStateOf<PendingBackgroundPhoto?>(null) }
    var showPicker by remember(effects) { mutableStateOf(false) }
    var gallery by remember(effects) { mutableStateOf(emptyList<MatrixRtcCameraBackground>()) }
    var isBusy by remember(effects) { mutableStateOf(false) }
    var error by remember(effects) { mutableStateOf<Int?>(null) }
    LaunchedEffect(effects, showPicker, isBusy) {
        if (showPicker && !isBusy && effects != null) gallery = effects.savedPhotos()
    }
    val photoPicker = rememberLauncherForActivityResult(CallBackgroundPhotoPicker) { uri ->
        val request = pendingPhoto
        pendingPhoto = null
        if (request != null && request.effects === controller.cameraEffects) {
            if (request.save) {
                showPicker = true
                if (uri != null) {
                    isBusy = true
                    scope.launch {
                        try {
                            if (!request.effects.savePhoto(uri.toString())) error = R.string.element_call_camera_effect_gallery_save_failed_android
                            gallery = request.effects.savedPhotos()
                        } finally {
                            isBusy = false
                        }
                    }
                }
            } else if (uri != null) {
                request.effects.selectPhoto(uri.toString())
            }
        }
    }
    fun pickPhoto(save: Boolean) {
        if (effects == null || pendingPhoto != null) return
        pendingPhoto = PendingBackgroundPhoto(effects, save)
        error = null
        try {
            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            showPicker = false
        } catch (_: ActivityNotFoundException) {
            pendingPhoto = null
            error = R.string.element_call_camera_effect_photo_picker_unavailable_android
        }
    }
    Box(Modifier.fillMaxSize()) {
        content()
        if (visible && !isFloating && effects != null) {
            val state by effects.state.collectAsState()
            val label = when (state.status) {
                MatrixRtcCameraEffectStatus.UNAVAILABLE -> R.string.element_call_camera_effect_unavailable_android
                MatrixRtcCameraEffectStatus.APPLYING -> R.string.element_call_camera_effect_applying_android
                MatrixRtcCameraEffectStatus.ACTIVE -> state.effect.label()
                MatrixRtcCameraEffectStatus.OFF -> R.string.element_call_camera_effects_android
            }
            FilledTonalButton(
                modifier = Modifier.align(Alignment.CenterStart).safeDrawingPadding().padding(start = 8.dp),
                onClick = { showPicker = true },
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = ElementCallTheme.colors.bgSubtlePrimary,
                    contentColor = ElementCallTheme.colors.textPrimary,
                ),
            ) {
                Text(stringResource(label))
            }
            if (showPicker) {
                AlertDialog(
                    onDismissRequest = { showPicker = false },
                    title = { Text(stringResource(R.string.element_call_camera_effects_android)) },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            if (state.status == MatrixRtcCameraEffectStatus.UNAVAILABLE) {
                                Text(stringResource(R.string.element_call_camera_effect_paused_android))
                            }
                            error?.let { Text(stringResource(it)) }
                            effects.choices.forEach { effect ->
                                TextButton(onClick = {
                                    effects.select(effect)
                                    showPicker = false
                                }) { Text(stringResource(effect.label())) }
                            }
                            TextButton(enabled = !isBusy, onClick = { pickPhoto(save = false) }) {
                                Text(stringResource(R.string.element_call_camera_effect_choose_photo_android))
                            }
                            val galleryIsFull = gallery.size >= effects.savedPhotoLimit
                            TextButton(enabled = !isBusy && !galleryIsFull, onClick = { pickPhoto(save = true) }) {
                                Text(stringResource(R.string.element_call_camera_effect_gallery_add_android))
                            }
                            if (galleryIsFull) {
                                Text(stringResource(R.string.element_call_camera_effect_gallery_full_android, effects.savedPhotoLimit))
                            }
                            if (gallery.isNotEmpty()) {
                                Text(stringResource(R.string.element_call_camera_effect_gallery_title_android))
                                SavedCameraBackgrounds(gallery, enabled = !isBusy) { background, remove ->
                                    isBusy = true
                                    error = null
                                    scope.launch {
                                        try {
                                            val succeeded = if (remove) {
                                                effects.removeSavedPhoto(background.id)
                                            } else {
                                                effects.selectSavedPhoto(background.id)
                                            }
                                            if (succeeded && !remove) showPicker = false
                                            if (!succeeded) error = R.string.element_call_camera_effect_gallery_action_failed_android
                                            gallery = effects.savedPhotos()
                                        } finally {
                                            isBusy = false
                                        }
                                    }
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showPicker = false }) {
                            Text(stringResource(R.string.element_call_action_close))
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SavedCameraBackgrounds(
    photos: List<MatrixRtcCameraBackground>,
    enabled: Boolean,
    onAction: (MatrixRtcCameraBackground, remove: Boolean) -> Unit,
) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(photos, key = { _, photo -> photo.id }) { index, photo ->
            val thumbnail by produceState<ImageBitmap?>(null, photo.previewPath) {
                value = withContext(Dispatchers.IO) {
                    val options = BitmapFactory.Options().apply { inSampleSize = 4 }
                    BitmapFactory.decodeFile(photo.previewPath, options)?.asImageBitmap()
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val label = stringResource(R.string.element_call_camera_effect_gallery_photo_android, index + 1)
                TextButton(enabled = enabled, onClick = { onAction(photo, false) }) {
                    val image = thumbnail
                    if (image == null) {
                        Text(label)
                    } else {
                        Image(image, label, Modifier.size(72.dp), contentScale = ContentScale.Crop)
                    }
                }
                TextButton(enabled = enabled, onClick = { onAction(photo, true) }) {
                    Text(stringResource(R.string.element_call_camera_effect_gallery_remove_android, index + 1))
                }
            }
        }
    }
}

private data class PendingBackgroundPhoto(val effects: MatrixRtcCameraEffects, val save: Boolean)

private object CallBackgroundPhotoPicker : ActivityResultContracts.PickVisualMedia() {
    override fun createIntent(context: Context, input: PickVisualMediaRequest): Intent =
        super.createIntent(context, input).addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)
}

private fun MatrixRtcCameraEffect.label(): Int = when (this) {
    MatrixRtcCameraEffect.NONE -> R.string.element_call_camera_effect_none_android
    MatrixRtcCameraEffect.BLUR -> R.string.element_call_camera_effect_blur_android
    MatrixRtcCameraEffect.ARC -> R.string.element_call_camera_effect_arc_android
    MatrixRtcCameraEffect.GLOW -> R.string.element_call_camera_effect_glow_android
    MatrixRtcCameraEffect.PHOTO -> R.string.element_call_camera_effect_photo_android
}
