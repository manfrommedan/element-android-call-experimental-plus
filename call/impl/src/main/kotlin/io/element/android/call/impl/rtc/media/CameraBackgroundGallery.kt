/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import io.element.android.call.api.rtc.MatrixRtcCameraBackground
import java.io.File
import java.io.OutputStream
import java.util.UUID

internal class CameraBackgroundGallery(private val directory: File) {
    fun photos(): List<MatrixRtcCameraBackground> = synchronized(lock) {
        files().map { MatrixRtcCameraBackground(it.nameWithoutExtension, it.absolutePath) }
    }

    fun find(id: String): File? = synchronized(lock) { fileFor(id)?.takeIf(File::isFile) }

    fun remove(id: String): File? = synchronized(lock) { fileFor(id)?.takeIf(File::delete) }

    fun save(encode: (OutputStream) -> Boolean): File? = synchronized(lock) {
        if (files().size >= MAX_PHOTOS || !directory.mkdirs() && !directory.isDirectory) return@synchronized null
        directory.listFiles { file -> file.name.endsWith(".tmp") }?.forEach { it.delete() }
        val target = checkNotNull(fileFor(UUID.randomUUID().toString()))
        val temp = File.createTempFile("photo-", ".tmp", directory)
        try {
            if (!temp.outputStream().use(encode) || temp.length() == 0L) return@synchronized null
            // Same-directory rename keeps readers from observing a partially encoded photo.
            target.takeIf { temp.renameTo(it) }
        } finally {
            temp.delete()
        }
    }

    private fun files(): List<File> = directory.listFiles()?.asSequence()
        ?.filter { it.isFile && it.extension == "jpg" && ID.matches(it.nameWithoutExtension) }
        ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenBy { it.name })
        ?.toList()
        .orEmpty()

    private fun fileFor(id: String): File? = if (ID.matches(id)) File(directory, "$id.jpg") else null

    companion object {
        const val MAX_PHOTOS = 12
        private val ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val lock = Any()
    }
}
