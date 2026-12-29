/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CameraBackgroundGalleryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `a saved copy is available from a new gallery instance and can be removed`() {
        val directory = temporaryFolder.newFolder()
        val saved = CameraBackgroundGallery(directory).addPhoto()
        val reopened = CameraBackgroundGallery(directory)

        assertThat(reopened.photos().map { it.id }).containsExactly(saved.nameWithoutExtension)
        assertThat(reopened.find(saved.nameWithoutExtension)).isEqualTo(saved)
        assertThat(reopened.remove(saved.nameWithoutExtension)).isEqualTo(saved)
        assertThat(reopened.photos()).isEmpty()
    }

    @Test
    fun `a failed encoding does not leave a partial image in the gallery`() {
        val directory = temporaryFolder.newFolder()
        val gallery = CameraBackgroundGallery(directory)

        val saved = gallery.save {
            it.write(1)
            false
        }

        assertThat(saved).isNull()
        assertThat(gallery.photos()).isEmpty()
        assertThat(directory.list().orEmpty().toList()).isEmpty()
    }

    @Test
    fun `an invalid id cannot read or remove files outside the gallery`() {
        val gallery = CameraBackgroundGallery(temporaryFolder.newFolder())
        val external = temporaryFolder.newFile("outside.jpg")
        val suppliedId = "../${external.nameWithoutExtension}"

        assertThat(gallery.find(suppliedId)).isNull()
        assertThat(gallery.remove(suppliedId)).isNull()
        assertThat(external.exists()).isTrue()
    }

    @Test
    fun `a full gallery keeps its existing photos and does not encode another`() {
        val gallery = CameraBackgroundGallery(temporaryFolder.newFolder())
        repeat(CameraBackgroundGallery.MAX_PHOTOS) { gallery.addPhoto() }
        val existing = gallery.photos()

        assertThat(gallery.save { error("Gallery is already full") }).isNull()
        assertThat(gallery.photos()).containsExactlyElementsIn(existing)
    }

    private fun CameraBackgroundGallery.addPhoto(): File = checkNotNull(
        save {
            it.write(1)
            true
        }
    )
}
