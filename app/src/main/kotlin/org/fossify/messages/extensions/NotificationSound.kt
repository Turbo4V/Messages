package org.fossify.messages.extensions

import android.content.ContentValues
import android.content.Context
import android.media.RingtoneManager
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import org.fossify.commons.extensions.getFilenameFromUri
import org.fossify.messages.R
import org.fossify.messages.helpers.SOUND_SILENT

fun Context.getNotificationSoundName(): String {
    return when (val sound = config.notificationSound) {
        "" -> getString(R.string.sound_default)
        SOUND_SILENT -> getString(R.string.sound_none)
        else -> runCatching {
            RingtoneManager.getRingtone(this, sound.toUri()).getTitle(this)
        }.getOrDefault(sound)
    }
}

/**
 * Copies an audio file into the shared Notifications folder. The system plays
 * notification sounds, and it cannot read a file only this app was granted.
 */
@RequiresApi(29)
fun Context.importNotificationSound(source: Uri): Uri? {
    val values = ContentValues().apply {
        put(MediaStore.Audio.Media.DISPLAY_NAME, getFilenameFromUri(source))
        put(MediaStore.Audio.Media.MIME_TYPE, contentResolver.getType(source) ?: "audio/mpeg")
        put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_NOTIFICATIONS)
        put(MediaStore.Audio.Media.IS_NOTIFICATION, 1)
        put(MediaStore.Audio.Media.IS_PENDING, 1)
    }

    var target: Uri? = null
    return try {
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = contentResolver.insert(collection, values) ?: return null
        target = uri
        contentResolver.openInputStream(source)!!.use { input ->
            contentResolver.openOutputStream(uri)!!.use { output -> input.copyTo(output) }
        }

        val done = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
        contentResolver.update(uri, done, null, null)
        uri
    } catch (e: Exception) {
        e.printStackTrace()
        target?.let { contentResolver.delete(it, null, null) }
        null
    }
}
