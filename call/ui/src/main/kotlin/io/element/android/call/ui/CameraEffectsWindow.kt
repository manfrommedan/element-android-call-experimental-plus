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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.element.android.call.api.ElementCallConnection
import io.element.android.call.api.ElementCallController
import io.element.android.call.api.rtc.MatrixRtcCameraBackground
import io.element.android.call.api.rtc.MatrixRtcCameraEffect
import io.element.android.call.api.rtc.MatrixRtcCameraEffectStatus
import io.element.android.call.api.rtc.MatrixRtcCameraEffects
import io.element.android.call.ui.theme.ElementCallTheme
import io.element.android.call.ui.video.CallVideoRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CameraEffectsWindow(
    controller: ElementCallController,
    isFloating: Boolean,
    content: @Composable () -> Unit,
) {
    val preview by remember(controller) {
        controller.state.map { call ->
            val connection = call?.connection
            val canPreview = connection == ElementCallConnection.Connected ||
                connection is ElementCallConnection.Lobby && !connection.isLoading
            call?.takeIf { canPreview && it.isMaximized && it.isCameraEnabled && it.isCameraPermissionGranted }?.isFrontCamera
        }.distinctUntilChanged()
    }.collectAsState(initial = null)
    val effects = controller.cameraEffects
    val scope = rememberCoroutineScope()
    var pendingPhoto by remember { mutableStateOf<PendingBackgroundPhoto?>(null) }
    var showPicker by remember(effects) { mutableStateOf(false) }
    var gallery by remember(effects) { mutableStateOf(emptyList<MatrixRtcCameraBackground>()) }
    var isBusy by remember(effects) { mutableStateOf(false) }
    var error by remember(effects) { mutableStateOf<Int?>(null) }
    LaunchedEffect(isFloating) {
        if (isFloating) showPicker = false
    }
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
                showPicker = true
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
        val isFrontCamera = preview
        if (isFrontCamera != null && !isFloating && effects != null) {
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
                val previewHeight = if (LocalConfiguration.current.screenHeightDp >= 540) 150.dp else 88.dp
                ModalBottomSheet(
                    onDismissRequest = { showPicker = false },
                    sheetState = rememberBottomSheetState(
                        initialValue = SheetValue.Hidden,
                        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
                    ),
                    containerColor = ElementCallTheme.colors.bgSubtlePrimary,
                    contentColor = ElementCallTheme.colors.textPrimary,
                ) {
                    Column(
                        Modifier.fillMaxWidth().navigationBarsPadding().heightIn(max = 540.dp).padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(R.string.element_call_camera_effects_android),
                                modifier = Modifier.weight(1f),
                                style = ElementCallTheme.typography.bodyLgMedium,
                            )
                            IconButton(onClick = { showPicker = false }) {
                                Icon(ElementCallTheme.icons.close, stringResource(R.string.element_call_action_close))
                            }
                        }
                        Box(
                            modifier = Modifier.fillMaxWidth().height(previewHeight).clip(RoundedCornerShape(12.dp))
                                .background(ElementCallTheme.colors.bgCanvas),
                            contentAlignment = Alignment.Center,
                        ) {
                            when (state.status) {
                                MatrixRtcCameraEffectStatus.APPLYING -> Text(stringResource(R.string.element_call_camera_effect_applying_android))
                                MatrixRtcCameraEffectStatus.UNAVAILABLE -> Text(stringResource(R.string.element_call_camera_effect_unavailable_android))
                                MatrixRtcCameraEffectStatus.OFF, MatrixRtcCameraEffectStatus.ACTIVE -> CallVideoRenderer(
                                    frames = controller.ownCameraFrames,
                                    isMirrored = isFrontCamera,
                                    modifier = Modifier.fillMaxSize(),
                                    fit = 1f,
                                )
                            }
                        }
                        Column(
                            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (state.status == MatrixRtcCameraEffectStatus.UNAVAILABLE) {
                                Text(stringResource(R.string.element_call_camera_effect_paused_android))
                            }
                            error?.let { Text(stringResource(it)) }
                            CameraEffectChoices(effects, state.effect, enabled = !isBusy) {
                                error = null
                                effects.select(it)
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
                                SavedCameraBackgrounds(gallery, state.savedPhotoId, enabled = !isBusy) { background, remove ->
                                    isBusy = true
                                    error = null
                                    scope.launch {
                                        try {
                                            val succeeded = if (remove) {
                                                effects.removeSavedPhoto(background.id)
                                            } else {
                                                effects.selectSavedPhoto(background.id)
                                            }
                                            if (!succeeded) error = R.string.element_call_camera_effect_gallery_action_failed_android
                                            gallery = effects.savedPhotos()
                                        } finally {
                                            isBusy = false
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraEffectChoices(
    effects: MatrixRtcCameraEffects,
    selected: MatrixRtcCameraEffect,
    enabled: Boolean,
    onSelect: (MatrixRtcCameraEffect) -> Unit,
) {
    val assets = LocalContext.current.assets
    LazyRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(effects.choices, key = { it.name }) { effect ->
            val assetPath = effects.previewAssetPath(effect)
            val thumbnail by produceState<ImageBitmap?>(null, assetPath, assets) {
                if (assetPath != null) {
                    value = withContext(Dispatchers.IO) {
                        val options = BitmapFactory.Options().apply { inSampleSize = 4 }
                        try {
                            assets.open(assetPath).use { BitmapFactory.decodeStream(it, null, options)?.asImageBitmap() }
                        } catch (_: IOException) {
                            null
                        }
                    }
                }
            }
            BackgroundOption(
                label = stringResource(effect.label()),
                thumbnail = thumbnail,
                isSelected = effect == selected,
                enabled = enabled,
                onSelect = { onSelect(effect) },
                placeholder = {
                    if (effect == MatrixRtcCameraEffect.NONE) {
                        Icon(ElementCallTheme.icons.close, contentDescription = null, modifier = Modifier.size(20.dp))
                    } else if (effect == MatrixRtcCameraEffect.BLUR) {
                        val tint = ElementCallTheme.colors.textSecondary.copy(alpha = 0.6f)
                        Canvas(Modifier.size(42.dp)) {
                            drawCircle(Brush.radialGradient(listOf(tint, Color.Transparent)))
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun SavedCameraBackgrounds(
    photos: List<MatrixRtcCameraBackground>,
    selectedPhotoId: String?,
    enabled: Boolean,
    onAction: (MatrixRtcCameraBackground, remove: Boolean) -> Unit,
) {
    LazyRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(photos, key = { _, photo -> photo.id }) { index, photo ->
            val thumbnail by produceState<ImageBitmap?>(null, photo.previewPath) {
                value = withContext(Dispatchers.IO) {
                    val options = BitmapFactory.Options().apply { inSampleSize = 4 }
                    BitmapFactory.decodeFile(photo.previewPath, options)?.asImageBitmap()
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val label = stringResource(R.string.element_call_camera_effect_gallery_photo_android, index + 1)
                BackgroundOption(label, thumbnail, photo.id == selectedPhotoId, enabled, onSelect = { onAction(photo, false) })
                TextButton(enabled = enabled, onClick = { onAction(photo, true) }) {
                    Text(stringResource(R.string.element_call_camera_effect_gallery_remove_android, index + 1))
                }
            }
        }
    }
}

@Composable
private fun BackgroundOption(
    label: String,
    thumbnail: ImageBitmap?,
    isSelected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    placeholder: @Composable () -> Unit = {},
) {
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier = Modifier.width(88.dp).clip(shape).selectable(selected = isSelected, enabled = enabled, role = Role.RadioButton, onClick = onSelect),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().height(54.dp).clip(shape)
                .background(ElementCallTheme.colors.bgCanvas)
                .border(1.dp, ElementCallTheme.colors.borderThumbnail, shape),
            contentAlignment = Alignment.Center,
        ) {
            if (thumbnail != null) {
                Image(thumbnail, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                placeholder()
            }
            if (isSelected) {
                Icon(
                    imageVector = ElementCallTheme.icons.selected,
                    contentDescription = null,
                    modifier = Modifier.align(Alignment.TopEnd).padding(5.dp)
                        .background(ElementCallTheme.colors.bgCanvas, RoundedCornerShape(20.dp)).padding(4.dp).size(16.dp),
                )
            }
        }
        Text(label, textAlign = TextAlign.Center, style = ElementCallTheme.typography.bodyXsRegular)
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
