/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.api.rtc

import kotlinx.coroutines.flow.StateFlow

enum class MatrixRtcCameraEffect {
    NONE,
    BLUR,
    ARC,
    GLOW,
    PHOTO,
}

enum class MatrixRtcCameraEffectStatus {
    OFF,
    APPLYING,
    ACTIVE,
    UNAVAILABLE,
}

data class MatrixRtcCameraEffectState(
    val effect: MatrixRtcCameraEffect,
    val status: MatrixRtcCameraEffectStatus,
    val savedPhotoId: String?,
)

/** An app-private copy. The path is for rendering a thumbnail, not for sharing. */
data class MatrixRtcCameraBackground(val id: String, val previewPath: String)

/** Effects for this call's outgoing camera and self view. Screen sharing is not affected. */
interface MatrixRtcCameraEffects {
    val choices: List<MatrixRtcCameraEffect>
    val state: StateFlow<MatrixRtcCameraEffectState>
    val savedPhotoLimit: Int

    fun select(effect: MatrixRtcCameraEffect)

    /** The bundled image used by this background, if it has one. */
    fun previewAssetPath(effect: MatrixRtcCameraEffect): String?

    /** A content URI the caller explicitly picked for this call. */
    fun selectPhoto(uri: String)

    suspend fun savedPhotos(): List<MatrixRtcCameraBackground>

    /** Save a private copy and select that exact copy for the current camera. */
    suspend fun savePhoto(uri: String): Boolean
    suspend fun selectSavedPhoto(id: String): Boolean
    suspend fun removeSavedPhoto(id: String): Boolean
}
