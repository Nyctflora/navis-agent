package dev.navis.agent.voice

import android.content.ContentResolver
import android.content.ContentValues
import android.media.MediaDataSource
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class ClipSource(private val wav: ByteArray) : MediaDataSource() {
    override fun getSize() = wav.size.toLong()
    override fun close() = Unit
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (position !in 0 until wav.size.toLong()) return -1
        val start = position.toInt()
        val n = minOf(size, wav.size - start)
        wav.copyInto(buffer, offset, start, start + n)
        return n
    }
}

internal fun exportClip(resolver: ContentResolver, wav: ByteArray) {
    val audio = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(Date())
    val metadata = ContentValues().apply {
        put(MediaStore.Audio.Media.DISPLAY_NAME, "Navis-$stamp.wav")
        put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/Navis")
        put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
        put(MediaStore.Audio.Media.IS_PENDING, 1)
    }
    val id = checkNotNull(resolver.insert(audio, metadata))
    try {
        checkNotNull(resolver.openOutputStream(id)).use { it.write(wav) }
        metadata.clear()
        metadata.put(MediaStore.Audio.Media.IS_PENDING, 0)
        check(resolver.update(id, metadata, null, null) == 1)
    } catch (e: Exception) {
        resolver.delete(id, null, null)
        throw e
    }
}
