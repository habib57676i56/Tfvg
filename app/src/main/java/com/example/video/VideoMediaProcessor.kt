package com.example.video

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.example.domain.VideoSubtitleCue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID

private const val TAG = "VideoMediaProcessor"
private const val MAX_INLINE_MEDIA_BYTES = 16 * 1024 * 1024 // 16 MB safety margin under 20 MB Gemini limit
private const val MAX_REMOTE_DOWNLOAD_BYTES = 24 * 1024 * 1024

data class ExtractedMediaChunk(
    val bytes: ByteArray,
    val mimeType: String,
    val startOffsetMs: Long = 0L
)

class VideoMediaProcessor(private val context: Context) {

    suspend fun extractEmbeddedSubtitlesIfPresent(videoUri: Uri): List<VideoSubtitleCue> =
        withContext(Dispatchers.IO) {
            val extractor = MediaExtractor()
            try {
                if (videoUri.scheme == "file" && videoUri.path != null) {
                    extractor.setDataSource(videoUri.path!!)
                } else {
                    extractor.setDataSource(context, videoUri, null)
                }

                var subTrackIndex = -1
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty().lowercase(Locale.ROOT)
                    if (mime.contains("subrip") || mime.contains("vtt") || mime.startsWith("text/")) {
                        subTrackIndex = i
                        break
                    }
                }
                if (subTrackIndex < 0) return@withContext emptyList()

                extractor.selectTrack(subTrackIndex)
                val buffer = ByteBuffer.allocate(64 * 1024)
                val cues = mutableListOf<VideoSubtitleCue>()
                var nextId = 1

                while (true) {
                    val sampleSize = extractor.readSampleData(buffer, 0)
                    if (sampleSize <= 0) break
                    val sampleBytes = ByteArray(sampleSize)
                    buffer.get(sampleBytes, 0, sampleSize)
                    buffer.clear()

                    val rawText = String(sampleBytes, Charsets.UTF_8)
                        .replace(Regex("<[^>]+>"), "")
                        .replace("\n", " ")
                        .trim()
                    val startMs = (extractor.sampleTime / 1000L).coerceAtLeast(0L)
                    if (rawText.isNotBlank()) {
                        cues.add(
                            VideoSubtitleCue(
                                id = nextId++,
                                startMs = startMs,
                                endMs = startMs + 2800L,
                                originalText = rawText,
                                translatedText = rawText
                            )
                        )
                    }
                    extractor.advance()
                }
                cues
            } catch (_: Exception) {
                emptyList()
            } finally {
                try {
                    extractor.release()
                } catch (_: Exception) {
                }
            }
        }

    suspend fun extractAudioChunksForTranslation(
        videoUri: Uri,
        onStatus: (String) -> Unit
    ): List<ExtractedMediaChunk> = withContext(Dispatchers.IO) {
        val isHttp = videoUri.scheme.equals("http", ignoreCase = true) ||
            videoUri.scheme.equals("https", ignoreCase = true)

        // If remote URL, first try direct MediaExtractor, or cache a progressive download if needed
        val workingUri = if (isHttp) {
            onStatus("جاري فحص الصوت من رابط الفيديو...")
            val downloaded = tryDownloadRemoteVideoToCache(videoUri.toString())
            if (downloaded != null) Uri.fromFile(downloaded) else videoUri
        } else {
            videoUri
        }

        val extractor = MediaExtractor()
        try {
            if (workingUri.scheme == "file" && workingUri.path != null) {
                extractor.setDataSource(workingUri.path!!)
            } else {
                extractor.setDataSource(context, workingUri, null)
            }

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                    break
                }
            }

            if (audioTrackIndex == -1 || audioFormat == null) {
                // Silent video: if under 16 MB, send the video itself so Gemini reads on-screen text
                val videoBytes = readUriBytesIfSmall(workingUri, MAX_INLINE_MEDIA_BYTES)
                if (videoBytes != null) {
                    return@withContext listOf(
                        ExtractedMediaChunk(bytes = videoBytes, mimeType = "video/mp4", startOffsetMs = 0L)
                    )
                }
                throw IllegalStateException("الفيديو لا يحتوي على مسار صوتي وحجمه أكبر من الحد المسموح للتحليل المباشر.")
            }

            val audioMime = audioFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            val canMuxM4a = audioMime == MediaFormat.MIMETYPE_AUDIO_AAC

            if (canMuxM4a) {
                onStatus("جاري استخراج المسار الصوتي بدقة...")
                val chunks = muxAudioIntoChunks(extractor, audioTrackIndex, audioFormat)
                if (chunks.isNotEmpty()) {
                    return@withContext chunks
                }
            }

            // Fallback for non-AAC audio (e.g. Opus/WebM/MP3) when video is <= 16 MB
            val directBytes = readUriBytesIfSmall(workingUri, MAX_INLINE_MEDIA_BYTES)
            if (directBytes != null) {
                val mime = if (workingUri.toString().contains(".webm", ignoreCase = true)) {
                    "video/webm"
                } else {
                    "video/mp4"
                }
                return@withContext listOf(
                    ExtractedMediaChunk(bytes = directBytes, mimeType = mime, startOffsetMs = 0L)
                )
            }

            throw IllegalStateException(
                "صيغة الصوت ($audioMime) في هذا الفيديو الكبير غير مدعومة للاستخراج المباشر. جرب ملف MP4 بصيغة AAC."
            )
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun muxAudioIntoChunks(
        extractor: MediaExtractor,
        audioTrackIndex: Int,
        audioFormat: MediaFormat
    ): List<ExtractedMediaChunk> {
        extractor.selectTrack(audioTrackIndex)
        val buffer = ByteBuffer.allocate(256 * 1024)
        val bufferInfo = MediaCodec.BufferInfo()

        val resultChunks = mutableListOf<ExtractedMediaChunk>()
        var chunkIndex = 0
        var chunkStartMs = 0L
        var firstSampleTimeUs = -1L
        var estimatedChunkBytes = 0L

        var currentFile = File(context.cacheDir, "audio_chunk_${System.currentTimeMillis()}_0.m4a")
        var muxer = MediaMuxer(currentFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerTrack = muxer.addTrack(audioFormat)
        muxer.start()
        var samplesInChunk = 0

        try {
            while (true) {
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val sampleTimeUs = extractor.sampleTime
                if (firstSampleTimeUs < 0L) {
                    firstSampleTimeUs = sampleTimeUs
                    chunkStartMs = sampleTimeUs / 1000L
                }

                // Split chunk before hitting 12 MB so each inline payload stays well below 20 MB
                if (estimatedChunkBytes + sampleSize > 12 * 1024 * 1024 && samplesInChunk > 0) {
                    muxer.stop()
                    muxer.release()
                    resultChunks.add(
                        ExtractedMediaChunk(
                            bytes = currentFile.readBytes(),
                            mimeType = "audio/mp4",
                            startOffsetMs = chunkStartMs
                        )
                    )
                    currentFile.delete()

                    chunkIndex++
                    chunkStartMs = sampleTimeUs / 1000L
                    estimatedChunkBytes = 0L
                    samplesInChunk = 0
                    currentFile = File(context.cacheDir, "audio_chunk_${System.currentTimeMillis()}_$chunkIndex.m4a")
                    muxer = MediaMuxer(currentFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    muxerTrack = muxer.addTrack(audioFormat)
                    muxer.start()
                }

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = (sampleTimeUs - chunkStartMs * 1000L).coerceAtLeast(0L)
                bufferInfo.flags = extractor.sampleFlags

                muxer.writeSampleData(muxerTrack, buffer, bufferInfo)
                estimatedChunkBytes += sampleSize
                samplesInChunk++

                if (!extractor.advance()) break
            }

            if (samplesInChunk > 0) {
                muxer.stop()
                muxer.release()
                resultChunks.add(
                    ExtractedMediaChunk(
                        bytes = currentFile.readBytes(),
                        mimeType = "audio/mp4",
                        startOffsetMs = chunkStartMs
                    )
                )
            } else {
                muxer.release()
            }
        } finally {
            currentFile.delete()
        }

        return resultChunks
    }

    private fun tryDownloadRemoteVideoToCache(urlString: String): File? {
        return try {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Android)")
            }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return null
            }
            val contentLength = conn.contentLengthLong
            if (contentLength > MAX_REMOTE_DOWNLOAD_BYTES) {
                conn.disconnect()
                return null
            }
            val outFile = File(context.cacheDir, "remote_video_${System.currentTimeMillis()}.mp4")
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        total += r
                        if (total > MAX_REMOTE_DOWNLOAD_BYTES) {
                            output.close()
                            outFile.delete()
                            conn.disconnect()
                            return null
                        }
                        output.write(buf, 0, r)
                    }
                }
            }
            conn.disconnect()
            outFile
        } catch (e: Exception) {
            Log.w(TAG, "Remote pre-download skipped; falling back to direct extractor", e)
            null
        }
    }

    private fun readUriBytesIfSmall(uri: Uri, maxBytes: Int): ByteArray? {
        return try {
            val size = queryUriSize(uri)
            if (size != null && size > maxBytes) return null
            context.contentResolver.openInputStream(uri)?.use { input ->
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) return null
                    baos.write(buf, 0, read)
                }
                baos.toByteArray()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read uri bytes directly", e)
            null
        }
    }

    private fun queryUriSize(uri: Uri): Long? {
        if (uri.scheme == "file" && uri.path != null) {
            return File(uri.path!!).length()
        }
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun exportSrtToDownloads(
        cues: List<VideoSubtitleCue>,
        baseFileName: String
    ): Pair<String, Uri?> = withContext(Dispatchers.IO) {
        val srtContent = buildSrtContent(cues)
        val safeName = baseFileName.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "translated_video" }
        val fileName = "${safeName}_subtitles.srt"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/x-subrip")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/InstantTranslate")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("تعذر إنشاء ملف الترجمة في التنزيلات")
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(srtContent.toByteArray(Charsets.UTF_8))
            }
            return@withContext fileName to uri
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val outFile = File(dir, fileName)
            outFile.writeText(srtContent, Charsets.UTF_8)
            return@withContext fileName to Uri.fromFile(outFile)
        }
    }

    fun buildSrtContent(cues: List<VideoSubtitleCue>): String {
        return buildString {
            cues.forEachIndexed { index, cue ->
                appendLine(index + 1)
                append(formatSrtTimestamp(cue.startMs))
                append(" --> ")
                appendLine(formatSrtTimestamp(cue.endMs.coerceAtLeast(cue.startMs + 500L)))
                appendLine(cue.translatedText)
                appendLine()
            }
        }
    }

    private fun formatSrtTimestamp(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val hours = clamped / 3_600_000L
        val minutes = (clamped % 3_600_000L) / 60_000L
        val seconds = (clamped % 60_000L) / 1_000L
        val millis = clamped % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
    }

    @OptIn(UnstableApi::class)
    suspend fun exportDubbedSubtitledMp4(
        videoUri: Uri,
        cues: List<VideoSubtitleCue>,
        targetBcp47: String,
        isTargetRtl: Boolean,
        includeDubbedVoice: Boolean,
        includeBurnedSubtitles: Boolean,
        totalDurationMs: Long,
        onProgress: (stepMessage: String, percent: Int) -> Unit
    ): Pair<String, Uri?> {
        val tempDir = File(context.cacheDir, "export_${System.currentTimeMillis()}").apply { mkdirs() }
        val dubbedWavFile = if (includeDubbedVoice && cues.isNotEmpty()) {
            onProgress("جاري توليد الصوت المدبلج بالذكاء الصوتي...", 12)
            synthesizeMasterDubbedWav(
                cues = cues,
                targetBcp47 = targetBcp47,
                totalDurationMs = totalDurationMs,
                workDir = tempDir,
                onProgress = { pct ->
                    onProgress("جاري تجهيز الدبلجة الصوتية ($pct%)...", 12 + (pct * 38) / 100)
                }
            )
        } else {
            null
        }

        val outputTempMp4 = File(tempDir, "dubbed_output.mp4")

        try {
            onProgress("جاري دمج الترجمة والدبلجة في ملف MP4...", 52)
            runMedia3Transformer(
                videoUri = videoUri,
                dubbedWavFile = dubbedWavFile,
                cues = if (includeBurnedSubtitles) cues else emptyList(),
                isTargetRtl = isTargetRtl,
                outputMp4File = outputTempMp4,
                onProgress = { pct ->
                    onProgress("جاري تصدير الفيديو ($pct%)...", 52 + (pct * 45) / 100)
                }
            )

            onProgress("جاري حفظ الفيديو في معرض الأفلام...", 98)
            val savedName = "InstantTranslate_${System.currentTimeMillis()}.mp4"
            val savedUri = saveMp4ToMovies(outputTempMp4, savedName)
            return savedName to savedUri
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private suspend fun synthesizeMasterDubbedWav(
        cues: List<VideoSubtitleCue>,
        targetBcp47: String,
        totalDurationMs: Long,
        workDir: File,
        onProgress: (Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val readyDeferred = CompletableDeferred<Boolean>()
        val utteranceMap = mutableMapOf<String, CompletableDeferred<Boolean>>()

        lateinit var tts: TextToSpeech
        withContext(Dispatchers.Main) {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val locale = Locale.forLanguageTag(targetBcp47)
                    val res = tts.setLanguage(locale)
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts.setLanguage(Locale(locale.language))
                    }
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            utteranceMap[utteranceId]?.complete(true)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            utteranceMap[utteranceId]?.complete(false)
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            utteranceMap[utteranceId]?.complete(false)
                        }
                    })
                    readyDeferred.complete(true)
                } else {
                    readyDeferred.complete(false)
                }
            }
        }

        val initialized = withTimeout(10_000L) { readyDeferred.await() }
        if (!initialized) {
            withContext(Dispatchers.Main) { tts.shutdown() }
            throw IllegalStateException("تعذر تهيئة محرك النطق لتوليد الدبلجة الصوتية.")
        }

        data class SynthesizedClip(val startMs: Long, val wavFile: File)
        val clips = mutableListOf<SynthesizedClip>()

        try {
            cues.forEachIndexed { idx, cue ->
                if (cue.translatedText.isNotBlank()) {
                    val clipFile = File(workDir, "cue_$idx.wav")
                    val uid = UUID.randomUUID().toString()
                    val done = CompletableDeferred<Boolean>()
                    utteranceMap[uid] = done

                    val synthStatus = tts.synthesizeToFile(cue.translatedText, null, clipFile, uid)
                    if (synthStatus == TextToSpeech.SUCCESS) {
                        val ok = try {
                            withTimeout(15_000L) { done.await() }
                        } catch (_: Exception) {
                            false
                        }
                        if (ok && clipFile.exists() && clipFile.length() > 44) {
                            clips.add(SynthesizedClip(cue.startMs, clipFile))
                        }
                    }
                    utteranceMap.remove(uid)
                }
                onProgress(((idx + 1) * 100) / cues.size.coerceAtLeast(1))
            }

            if (clips.isEmpty()) {
                throw IllegalStateException("حزمة الصوت للغة المختارة غير متوفرة على هذا الجهاز لتصدير الدبلجة.")
            }

            val masterWav = File(workDir, "master_dubbed.wav")
            stitchWavClipsIntoMaster(
                clips = clips.map { it.startMs to it.wavFile },
                totalDurationMs = maxOf(totalDurationMs, (cues.lastOrNull()?.endMs ?: 0L) + 1000L),
                outputFile = masterWav
            )
            return@withContext masterWav
        } finally {
            withContext(Dispatchers.Main) {
                tts.stop()
                tts.shutdown()
            }
        }
    }

    private fun stitchWavClipsIntoMaster(
        clips: List<Pair<Long, File>>,
        totalDurationMs: Long,
        outputFile: File
    ) {
        val sampleRate = 22050
        val channels = 1
        val bitsPerSample = 16
        val bytesPerSecond = sampleRate * channels * (bitsPerSample / 8)
        val totalSamples = ((totalDurationMs.coerceAtLeast(1000L) * sampleRate) / 1000L).toInt()
        val mixBuffer = ShortArray(totalSamples)

        for ((startMs, file) in clips) {
            val parsed = readWavAsMono22kPcm(file, sampleRate) ?: continue
            val startSample = ((startMs.coerceAtLeast(0L) * sampleRate) / 1000L).toInt()
            for (i in parsed.indices) {
                val targetIdx = startSample + i
                if (targetIdx >= mixBuffer.size) break
                val mixed = (mixBuffer[targetIdx].toInt() + parsed[i].toInt())
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                mixBuffer[targetIdx] = mixed.toShort()
            }
        }

        val pcmDataSize = mixBuffer.size * 2
        FileOutputStream(outputFile).use { fos ->
            fos.write(createWavHeader(pcmDataSize, sampleRate, channels, bitsPerSample, bytesPerSecond))
            val byteBuf = ByteBuffer.allocate(pcmDataSize).order(ByteOrder.LITTLE_ENDIAN)
            mixBuffer.forEach { byteBuf.putShort(it) }
            fos.write(byteBuf.array())
        }
    }

    private fun readWavAsMono22kPcm(file: File, targetRate: Int): ShortArray? {
        return try {
            val bytes = FileInputStream(file).use { it.readBytes() }
            if (bytes.size < 44) return null
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val channels = bb.getShort(22).toInt().coerceAtLeast(1)
            val srcRate = bb.getInt(24).coerceAtLeast(8000)

            // Find "data" chunk dynamically
            var offset = 12
            var dataStart = 44
            var dataSize = bytes.size - 44
            while (offset + 8 <= bytes.size) {
                val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
                val chunkSize = bb.getInt(offset + 4)
                if (chunkId == "data") {
                    dataStart = offset + 8
                    dataSize = chunkSize.coerceAtMost(bytes.size - dataStart).coerceAtLeast(0)
                    break
                }
                offset += 8 + chunkSize
            }

            val sampleCount = dataSize / (2 * channels)
            if (sampleCount <= 0) return null
            val mono = ShortArray(sampleCount)
            for (i in 0 until sampleCount) {
                val sampleIdx = dataStart + i * 2 * channels
                if (sampleIdx + 1 < bytes.size) {
                    mono[i] = bb.getShort(sampleIdx)
                }
            }

            if (srcRate == targetRate) return mono

            val resampledSize = ((sampleCount.toLong() * targetRate) / srcRate).toInt().coerceAtLeast(1)
            val resampled = ShortArray(resampledSize)
            for (i in 0 until resampledSize) {
                val srcPos = ((i.toLong() * srcRate) / targetRate).toInt().coerceIn(0, sampleCount - 1)
                resampled[i] = mono[srcPos]
            }
            resampled
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading synthesized WAV clip", e)
            null
        }
    }

    private fun createWavHeader(
        pcmDataSize: Int,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        byteRate: Int
    ): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcmDataSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort((channels * (bitsPerSample / 8)).toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmDataSize)
        return header.array()
    }

    @OptIn(UnstableApi::class)
    private suspend fun runMedia3Transformer(
        videoUri: Uri,
        dubbedWavFile: File?,
        cues: List<VideoSubtitleCue>,
        isTargetRtl: Boolean,
        outputMp4File: File,
        onProgress: (Int) -> Unit
    ) {
        val completion = CompletableDeferred<Result<Unit>>()

        withContext(Dispatchers.Main) {
            val videoEffects = mutableListOf<Effect>()
            if (cues.isNotEmpty()) {
                val subtitleOverlay = DynamicSubtitleOverlay(cues, isTargetRtl)
                videoEffects.add(OverlayEffect(listOf(subtitleOverlay)))
            }

            val audioProcessors = mutableListOf<androidx.media3.common.audio.AudioProcessor>()
            if (dubbedWavFile != null) {
                // Keep original video audio soft (20% volume) underneath dubbed speech
                val duckingProcessor = ChannelMixingAudioProcessor().apply {
                    putChannelMixingMatrix(ChannelMixingMatrix(2, 2, floatArrayOf(0.20f, 0f, 0f, 0.20f)))
                    putChannelMixingMatrix(ChannelMixingMatrix(1, 1, floatArrayOf(0.20f)))
                }
                audioProcessors.add(duckingProcessor)
            }

            val videoEdited = EditedMediaItem.Builder(MediaItem.fromUri(videoUri))
                .setEffects(Effects(audioProcessors, videoEffects))
                .build()

            val videoSequence = EditedMediaItemSequence.withAudioAndVideoFrom(listOf(videoEdited))

            val composition = if (dubbedWavFile != null) {
                val dubbedEdited = EditedMediaItem.Builder(
                    MediaItem.fromUri(Uri.fromFile(dubbedWavFile))
                ).build()
                val dubbedSequence = EditedMediaItemSequence.withAudioFrom(listOf(dubbedEdited))
                Composition.Builder(videoSequence, dubbedSequence).build()
            } else {
                Composition.Builder(videoSequence).build()
            }

            val transformer = Transformer.Builder(context)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (!completion.isCompleted) {
                            completion.complete(Result.success(Unit))
                        }
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        if (!completion.isCompleted) {
                            completion.complete(Result.failure(exportException))
                        }
                    }
                })
                .build()

            val progressJob = launch {
                val holder = ProgressHolder()
                while (!completion.isCompleted) {
                    if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(holder.progress)
                    }
                    delay(250L)
                }
            }

            transformer.start(composition, outputMp4File.absolutePath)
            val result = completion.await()
            progressJob.cancel()
            result.getOrThrow()
        }
    }

    @OptIn(UnstableApi::class)
    private class DynamicSubtitleOverlay(
        private val cues: List<VideoSubtitleCue>,
        private val isRtl: Boolean
    ) : BitmapOverlay() {
        private var overlayWidth = 1280
        private var overlayHeight = 220
        private var cachedCueId: Int = -999
        private var cachedBitmap: Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)

        private val overlaySettings = StaticOverlaySettings.Builder()
            .setOverlayFrameAnchor(0f, -1f)
            .setBackgroundFrameAnchor(0f, -0.84f)
            .build()

        override fun configure(videoSize: Size) {
            overlayWidth = (videoSize.width * 0.90f).toInt().coerceIn(480, 1920)
            overlayHeight = (videoSize.height * 0.24f).toInt().coerceIn(130, 420)
            cachedCueId = -999
        }

        override fun getOverlaySettings(presentationTimeUs: Long): StaticOverlaySettings {
            return overlaySettings
        }

        override fun getBitmap(presentationTimeUs: Long): Bitmap {
            val timeMs = presentationTimeUs / 1000L
            val activeCue = cues.firstOrNull { timeMs in it.startMs..it.endMs }
            val cueId = activeCue?.id ?: -1

            if (cueId == cachedCueId) {
                return cachedBitmap
            }
            cachedCueId = cueId

            val bmp = Bitmap.createBitmap(overlayWidth, overlayHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            if (activeCue == null || activeCue.translatedText.isBlank()) {
                cachedBitmap = bmp
                return bmp
            }

            val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = (overlayHeight * 0.22f).coerceIn(24f, 52f)
                isFakeBoldText = true
            }

            val paddingH = 28
            val paddingV = 16
            val layout = StaticLayout.Builder
                .obtain(
                    activeCue.translatedText,
                    0,
                    activeCue.translatedText.length,
                    textPaint,
                    (overlayWidth - paddingH * 2).coerceAtLeast(100)
                )
                .setAlignment(if (isRtl) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(3)
                .build()

            val bgHeight = (layout.height + paddingV * 2).coerceAtMost(overlayHeight)
            val top = ((overlayHeight - bgHeight) / 2f).coerceAtLeast(0f)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(185, 8, 18, 32)
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
                color = Color.argb(110, 56, 217, 192)
            }

            val rect = RectF(4f, top, overlayWidth - 4f, top + bgHeight)
            canvas.drawRoundRect(rect, 22f, 22f, bgPaint)
            canvas.drawRoundRect(rect, 22f, 22f, borderPaint)

            canvas.save()
            canvas.translate(paddingH.toFloat(), top + paddingV)
            layout.draw(canvas)
            canvas.restore()

            cachedBitmap = bmp
            return bmp
        }
    }

    private suspend fun saveMp4ToMovies(sourceFile: File, displayName: String): Uri? =
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/InstantTranslate")
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("تعذر حفظ ملف الفيديو في المعرض")
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { input -> input.copyTo(out) }
                }
                uri
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
                val dest = File(dir, displayName)
                sourceFile.copyTo(dest, overwrite = true)
                Uri.fromFile(dest)
            }
        }
}
