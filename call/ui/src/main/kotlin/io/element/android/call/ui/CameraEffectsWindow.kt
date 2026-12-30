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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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

internal val LocalOpenCameraEffects = compositionLocalOf<(() -> Unit)?> { null }
internal val LocalMirrorSelfView = compositionLocalOf { true }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CameraEffectsWindow(
    controller: ElementCallController,
    isFloating: Boolean,
    content: @Composable () -> Unit,
) {
    val effects = controller.cameraEffects
    if (effects == null) {
        content()
        return
    }
    val state by effects.state.collectAsState()
    val mirrorSelfView = state.effect == MatrixRtcCameraEffect.NONE || state.effect == MatrixRtcCameraEffect.BLUR
    val preview by remember(controller) {
        controller.state.map { call ->
            val connection = call?.connection
            val canPreview = connection == ElementCallConnection.Connected ||
                connection is ElementCallConnection.Lobby && !connection.isLoading
            call?.takeIf { canPreview && it.isMaximized && it.isCameraEnabled && it.isCameraPermissionGranted }?.isFrontCamera
        }.distinctUntilChanged()
    }.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    val attemptId = controller.state.value?.attemptId
    var savePickedPhoto by rememberSaveable(attemptId) { mutableStateOf<Boolean?>(null) }
    var showPicker by remember(effects) { mutableStateOf(false) }
    var gallery by remember(effects) { mutableStateOf(emptyList<MatrixRtcCameraBackground>()) }
    var isBusy by remember(effects) { mutableStateOf(false) }
    var error by remember(effects) { mutableStateOf<Int?>(null) }
    val canOpen = preview == true && !isFloating
    LaunchedEffect(canOpen) {
        if (!canOpen) showPicker = false
    }
    // A fast file operation can start and finish between two compositions.
    // Invalidate in-flight reads even when Compose never observes isBusy = true.
    var galleryRevision by remember(effects) { mutableStateOf(0) }
    LaunchedEffect(effects, showPicker, galleryRevision) {
        val revision = galleryRevision
        if (showPicker) {
            val photos = effects.savedPhotos()
            if (revision == galleryRevision) gallery = photos
        }
    }
    val photoPicker = rememberLauncherForActivityResult(CallBackgroundPhotoPicker) { uri ->
        val save = savePickedPhoto
        savePickedPhoto = null
        if (save != null && attemptId == controller.state.value?.attemptId && effects === controller.cameraEffects) {
            showPicker = !isFloating
            if (save) {
                if (uri != null) {
                    isBusy = true
                    scope.launch {
                        try {
                            if (effects.savePhoto(uri.toString())) {
                                galleryRevision++
                            } else {
                                error = R.string.element_call_camera_effect_gallery_save_failed_android
                            }
                        } finally {
                            isBusy = false
                        }
                    }
                }
            } else if (uri != null) {
                effects.selectPhoto(uri.toString())
            }
        }
    }
    fun pickPhoto(save: Boolean) {
        if (savePickedPhoto != null) return
        savePickedPhoto = save
        error = null
        try {
            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            showPicker = false
        } catch (_: ActivityNotFoundException) {
            savePickedPhoto = null
            error = R.string.element_call_camera_effect_photo_picker_unavailable_android
        }
    }
    Box(Modifier.fillMaxSize()) {
        val openPicker: (() -> Unit)? = if (canOpen) ({ showPicker = true }) else null
        CompositionLocalProvider(LocalOpenCameraEffects provides openPicker, LocalMirrorSelfView provides mirrorSelfView, content = content)
        if (canOpen) {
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
                                    isMirrored = mirrorSelfView,
                                    modifier = Modifier.fillMaxSize(),
                                    fit = 1f,
                                )
                            }
                        }
                        val galleryIsFull = gallery.size >= effects.savedPhotoLimit
                        var editing by remember { mutableStateOf(false) }
                        var pendingRemoval by remember { mutableStateOf<MatrixRtcCameraBackground?>(null) }
                        fun applyPhoto(background: MatrixRtcCameraBackground, remove: Boolean) {
                            if (isBusy) return
                            isBusy = true
                            error = null
                            scope.launch {
                                try {
                                    val succeeded = if (remove) effects.removeSavedPhoto(background.id) else effects.selectSavedPhoto(background.id)
                                    if (remove) {
                                        galleryRevision++
                                        if (gallery.size == 1) editing = false
                                    }
                                    if (!succeeded) error = R.string.element_call_camera_effect_gallery_action_failed_android
                                } finally {
                                    isBusy = false
                                }
                            }
                        }
                        pendingRemoval?.let { photo ->
                            AlertDialog(
                                onDismissRequest = { pendingRemoval = null },
                                title = { Text(stringResource(R.string.element_call_gallery_remove_title_android)) },
                                text = {
                                    val message = if (photo.id == state.savedPhotoId) {
                                        R.string.element_call_gallery_remove_active_android
                                    } else {
                                        R.string.element_call_gallery_remove_description_android
                                    }
                                    Text(stringResource(message))
                                },
                                confirmButton = {
                                    TextButton(onClick = {
                                        pendingRemoval = null
                                        applyPhoto(photo, remove = true)
                                    }) {
                                        Text(stringResource(R.string.element_call_gallery_remove_android), color = ElementCallTheme.colors.textCritical)
                                    }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingRemoval = null }) { Text(stringResource(R.string.element_call_action_cancel)) }
                                },
                                containerColor = ElementCallTheme.colors.bgSubtlePrimary,
                                titleContentColor = ElementCallTheme.colors.textPrimary,
                                textContentColor = ElementCallTheme.colors.textSecondary,
                            )
                        }
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(92.dp),
                            modifier = Modifier.weight(1f, fill = false).padding(bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (state.status == MatrixRtcCameraEffectStatus.UNAVAILABLE) {
                                item(span = { GridItemSpan(maxLineSpan) }) { Text(stringResource(R.string.element_call_camera_effect_paused_android)) }
                            }
                            error?.let { message ->
                                item(span = { GridItemSpan(maxLineSpan) }) { Text(stringResource(message), color = ElementCallTheme.colors.textCritical) }
                            }
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                CameraEffectChoices(effects, state.effect, enabled = !isBusy && !editing) {
                                    error = null
                                    effects.select(it)
                                }
                            }
                            if (!editing) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            enabled = !isBusy && !galleryIsFull,
                                            onClick = { pickPhoto(save = true) },
                                            modifier = Modifier.weight(1f),
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = ElementCallTheme.colors.bgActionPrimaryRest,
                                                contentColor = ElementCallTheme.colors.iconOnSolidPrimary,
                                            ),
                                        ) {
                                            Text(stringResource(R.string.element_call_camera_effect_gallery_add_android), textAlign = TextAlign.Center)
                                        }
                                        TextButton(enabled = !isBusy, onClick = { pickPhoto(save = false) }, modifier = Modifier.weight(1f)) {
                                            Text(stringResource(R.string.element_call_camera_effect_choose_photo_android), textAlign = TextAlign.Center)
                                        }
                                    }
                                }
                            }
                            if (galleryIsFull && !editing) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Text(stringResource(R.string.element_call_camera_effect_gallery_full_android, effects.savedPhotoLimit))
                                }
                            }
                            if (gallery.isNotEmpty()) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = stringResource(R.string.element_call_camera_effect_gallery_title_android),
                                            modifier = Modifier.weight(1f),
                                            style = ElementCallTheme.typography.bodyMdMedium,
                                        )
                                        Text("${gallery.size}/${effects.savedPhotoLimit}", style = ElementCallTheme.typography.bodySmRegular)
                                        TextButton(enabled = !isBusy, onClick = { editing = !editing }) {
                                            Text(
                                                stringResource(
                                                    if (editing) R.string.element_call_gallery_done_android else R.string.element_call_gallery_edit_android
                                                )
                                            )
                                        }
                                    }
                                }
                                itemsIndexed(gallery, key = { _, photo -> photo.id }) { index, photo ->
                                    SavedBackground(photo, index, state.savedPhotoId == photo.id, editing, !isBusy) {
                                        if (editing) pendingRemoval = photo else applyPhoto(photo, remove = false)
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
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        effects.choices.forEach { effect ->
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
                modifier = Modifier.weight(1f),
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
private fun SavedBackground(
    photo: MatrixRtcCameraBackground,
    index: Int,
    selected: Boolean,
    editing: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val thumbnail by produceState<ImageBitmap?>(null, photo.previewPath) {
        value = withContext(Dispatchers.IO) {
            val options = BitmapFactory.Options().apply { inSampleSize = 4 }
            BitmapFactory.decodeFile(photo.previewPath, options)?.asImageBitmap()
        }
    }
    val label = stringResource(
        if (editing) R.string.element_call_camera_effect_gallery_remove_android else R.string.element_call_camera_effect_gallery_photo_android,
        index + 1,
    )
    BackgroundOption(label, thumbnail, selected, enabled, onClick, showLabel = false, editing = editing)
}

@Composable
private fun BackgroundOption(
    label: String,
    thumbnail: ImageBitmap?,
    isSelected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    showLabel: Boolean = true,
    editing: Boolean = false,
    placeholder: @Composable () -> Unit = {},
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier.clip(shape)
            .then(if (showLabel) Modifier else Modifier.semantics { contentDescription = label })
            .selectable(selected = isSelected, enabled = enabled, role = if (editing) Role.Button else Role.RadioButton, onClick = onSelect),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().height(if (showLabel) 58.dp else 82.dp).clip(shape)
                .background(ElementCallTheme.colors.bgCanvas)
                .border(if (isSelected) 2.dp else 1.dp, if (isSelected) ElementCallTheme.colors.iconAccent else ElementCallTheme.colors.borderThumbnail, shape),
            contentAlignment = Alignment.Center,
        ) {
            if (thumbnail != null) {
                Image(thumbnail, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                placeholder()
            }
            if (editing || isSelected) {
                Icon(
                    imageVector = if (editing) ElementCallTheme.icons.close else ElementCallTheme.icons.selected,
                    contentDescription = null,
                    tint = if (editing) ElementCallTheme.colors.iconCritical else ElementCallTheme.colors.iconAccent,
                    modifier = Modifier.align(Alignment.TopEnd).padding(5.dp)
                        .background(ElementCallTheme.colors.bgCanvas, RoundedCornerShape(20.dp)).padding(4.dp).size(16.dp),
                )
            }
        }
        if (showLabel) Text(label, textAlign = TextAlign.Center, style = ElementCallTheme.typography.bodyXsRegular)
    }
}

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
