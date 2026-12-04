package com.example.network

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

private const val TAG = "WebFreeTranslator"
private const val USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

data class WebTranslationOutput(
    val translatedText: String,
    val detectedSourceCode: String? = null
)

class WebFreeTranslator {

    suspend fun translate(
        text: String,
        sourceCode: String,
        targetCode: String
    ): WebTranslationOutput = withContext(Dispatchers.IO) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return@withContext WebTranslationOutput("")
        }

        val sl = mapToGoogleCode(sourceCode)
        val tl = mapToGoogleCode(targetCode)

        // Split long texts into <= 2200-char chunks to stay well within URL query limits
        val chunks = splitIntoChunks(trimmed, maxLen = 2200)
        val resultBuilder = StringBuilder()
        var detectedLang: String? = null

        for ((index, chunk) in chunks.withIndex()) {
            val encodedText = URLEncoder.encode(chunk, Charsets.UTF_8.name())
            val endpoint =
                "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t&q=$encodedText"

            val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }

            try {
                val status = connection.responseCode
                if (status !in 200..299) {
                    throw IllegalStateException("فشلت الترجمة المباشرة عبر الإنترنت (رمز $status)")
                }
                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).readText()
                val root = JSONArray(body)
                val sentences = root.optJSONArray(0)
                if (sentences != null) {
                    for (i in 0 until sentences.length()) {
                        val seg = sentences.optJSONArray(i) ?: continue
                        val part = seg.optString(0)
                        if (part.isNotEmpty() && part != "null") {
                            resultBuilder.append(part)
                        }
                    }
                }
                if (detectedLang == null) {
                    val detected = root.optString(2).trim()
                    if (detected.isNotEmpty() && detected != "null") {
                        detectedLang = detected
                    }
                }
                if (index < chunks.lastIndex) {
                    resultBuilder.append("\n")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Direct web translation error", e)
                throw e
            } finally {
                connection.disconnect()
            }
        }

        WebTranslationOutput(
            translatedText = resultBuilder.toString().trim(),
            detectedSourceCode = detectedLang
        )
    }

    suspend fun translateLinesBatch(
        lines: List<String>,
        sourceCode: String,
        targetCode: String
    ): List<String> {
        if (lines.isEmpty()) return emptyList()

        // Group lines into batches under 1800 chars separated by a unique marker
        val results = MutableList(lines.size) { "" }
        val separator = "\n[[_SEG_]]\n"

        var startIdx = 0
        while (startIdx < lines.size) {
            val batchIndices = mutableListOf<Int>()
            val batchBuilder = StringBuilder()

            var idx = startIdx
            while (idx < lines.size) {
                val candidate = lines[idx].replace("\n", " ").trim()
                val addedLen = candidate.length + separator.length
                if (batchIndices.isNotEmpty() && batchBuilder.length + addedLen > 1800) {
                    break
                }
                if (batchIndices.isNotEmpty()) {
                    batchBuilder.append(separator)
                }
                batchBuilder.append(candidate)
                batchIndices.add(idx)
                idx++
            }

            val translatedBatch = translate(
                text = batchBuilder.toString(),
                sourceCode = sourceCode,
                targetCode = targetCode
            ).translatedText

            val splitParts = translatedBatch.split(Regex("""\s*\[\[\s*_SEG_\s*\]\]\s*"""))
            if (splitParts.size == batchIndices.size) {
                batchIndices.forEachIndexed { offset, origIndex ->
                    results[origIndex] = splitParts[offset].trim()
                }
            } else {
                // Safe per-line fallback if delimiter was altered
                for (origIndex in batchIndices) {
                    results[origIndex] = try {
                        translate(lines[origIndex], sourceCode, targetCode).translatedText
                    } catch (_: Exception) {
                        lines[origIndex]
                    }
                }
            }

            startIdx = idx
        }

        return results
    }

    private fun mapToGoogleCode(code: String): String = when (code.lowercase()) {
        "zh" -> "zh-CN"
        else -> code
    }

    private fun splitIntoChunks(text: String, maxLen: Int): List<String> {
        if (text.length <= maxLen) return listOf(text)
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            var end = (start + maxLen).coerceAtMost(text.length)
            if (end < text.length) {
                val lastBreak = text.lastIndexOfAny(charArrayOf('\n', '.', '؟', '!', ' '), end)
                if (lastBreak > start + maxLen / 2) {
                    end = lastBreak + 1
                }
            }
            chunks.add(text.substring(start, end).trim())
            start = end
        }
        return chunks.filter { it.isNotEmpty() }
    }
}
