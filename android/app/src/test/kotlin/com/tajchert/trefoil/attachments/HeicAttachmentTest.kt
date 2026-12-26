package com.tajchert.trefoil.attachments

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import com.tajchert.trefoil.share.heicAwareMime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A provider that knows the file name but only calls its bytes generic. */
class GenericTypeProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri) = "application/octet-stream"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply { addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) uri.lastPathSegment else 10L }) }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HeicAttachmentTest {
    @Test fun onlyAGenericOrMissingTypeIsReadFromTheName() {
        for (type in listOf(null, "", "application/octet-stream", "Binary/Octet-Stream; x=y")) {
            assertEquals("image/heic", heicAwareMime(type) { "IMG_1.HEIC" })
            assertEquals("image/heic", heicAwareMime(type) { "a.heif" })
        }
        assertEquals("application/octet-stream", heicAwareMime("application/octet-stream") { "a.heic.bin" })
        assertEquals("application/pdf", heicAwareMime("application/pdf") { "a.heic" })
    }

    @Test fun aSharedHeicWithAGenericTypeIsKeptAsAnImage() = runBlocking {
        Robolectric.buildContentProvider(GenericTypeProvider::class.java).create("generic.provider")
        val heic = Uri.parse("content://generic.provider/IMG_1.heic")
        val other = Uri.parse("content://generic.provider/data.bin")
        val picks = AndroidAttachmentReader(RuntimeEnvironment.getApplication()).picks(listOf(heic, other), photos = true, imagesOnly = true)
        assertEquals(listOf("IMG_1.heic"), picks.map { it.name })
        assertTrue(picks.single().isImage)
    }
}
