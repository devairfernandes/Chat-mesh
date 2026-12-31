package com.chatmesh.features.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File

internal const val MEDIA_IMG_PREFIX = "__CM_IMG__:"
internal const val MEDIA_AUD_PREFIX = "__CM_AUD__:"
private const val MAX_IMAGE_DIM_PX = 640
private const val MAX_IMAGE_BYTES = 75_000

/**
 * Redimensiona e comprime uma imagem da galeria para caber cifrada no relay temporário
 * (~35–75 KB JPEG) sem pesar na VPS.
 */
internal fun encodeCompressedImage(context: Context, uri: Uri): String? {
    return runCatching {
        val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return@runCatching null
        val original = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
            ?: return@runCatching null

        val maxSide = maxOf(original.width, original.height)
        val scaled = if (maxSide > MAX_IMAGE_DIM_PX) {
            val scale = MAX_IMAGE_DIM_PX.toFloat() / maxSide.toFloat()
            Bitmap.createScaledBitmap(
                original,
                (original.width * scale).toInt().coerceAtLeast(1),
                (original.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            original
        }

        val out = ByteArrayOutputStream()
        var quality = 72
        do {
            out.reset()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            quality -= 12
        } while (out.size() > MAX_IMAGE_BYTES && quality >= 24)

        val encoded = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        if (scaled !== original) scaled.recycle()
        original.recycle()
        "$MEDIA_IMG_PREFIX$encoded"
    }.getOrNull()
}

internal fun decodeImageBitmap(body: String): Bitmap? {
    if (!body.startsWith(MEDIA_IMG_PREFIX)) return null
    return runCatching {
        val b64 = body.removePrefix(MEDIA_IMG_PREFIX)
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()
}

internal fun parseAudioMessage(body: String): Pair<Int, String>? {
    if (!body.startsWith(MEDIA_AUD_PREFIX)) return null
    val rest = body.removePrefix(MEDIA_AUD_PREFIX)
    val sep = rest.indexOf(':')
    if (sep <= 0) return null
    val durationSec = rest.substring(0, sep).toIntOrNull() ?: 0
    val base64 = rest.substring(sep + 1)
    return durationSec to base64
}

internal class VoiceNoteRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startedAtMillis: Long = 0L

    fun start(): Boolean {
        return runCatching {
            val file = File(context.cacheDir, "cm_voice_${System.currentTimeMillis()}.m4a")
            outputFile = file
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            rec.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(24_000)
                setAudioSamplingRate(16_000)
                setMaxDuration(15_000)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            recorder = rec
            startedAtMillis = System.currentTimeMillis()
            true
        }.getOrDefault(false)
    }

    fun stopAndEncode(): String? {
        val rec = recorder ?: return null
        val file = outputFile
        recorder = null
        outputFile = null
        val durationSec = ((System.currentTimeMillis() - startedAtMillis) / 1000L).toInt().coerceAtLeast(1)
        runCatching {
            rec.stop()
        }
        runCatching {
            rec.release()
        }
        if (file == null || !file.exists()) return null
        return try {
            val bytes = file.readBytes()
            if (bytes.isEmpty() || bytes.size > 110_000) return null
            val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
            "$MEDIA_AUD_PREFIX$durationSec:$encoded"
        } finally {
            file.delete()
        }
    }

    fun cancel() {
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        outputFile?.delete()
        outputFile = null
    }
}

internal fun playVoiceNote(
    context: Context,
    base64Audio: String,
    onDone: () -> Unit
): MediaPlayer? {
    return runCatching {
        val bytes = Base64.decode(base64Audio, Base64.DEFAULT)
        val tmp = File(context.cacheDir, "cm_play_${System.currentTimeMillis()}.m4a")
        tmp.writeBytes(bytes)
        MediaPlayer().apply {
            setDataSource(tmp.absolutePath)
            setOnCompletionListener {
                tmp.delete()
                it.release()
                onDone()
            }
            setOnErrorListener { mp, _, _ ->
                tmp.delete()
                mp.release()
                onDone()
                true
            }
            prepare()
            start()
        }
    }.getOrNull()
}
