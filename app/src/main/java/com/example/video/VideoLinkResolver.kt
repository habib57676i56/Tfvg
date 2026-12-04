package com.example.video

import android.util.Log
import com.example.domain.ResolvedVideoSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

private const val TAG = "VideoLinkResolver"
private const val MAX_HTML_BYTES = 512 * 1024
private const val BROWSER_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

private val DIRECT_MEDIA_EXTENSIONS = listOf(
    ".mp4", ".m4v", ".webm", ".mov", ".m3u8", ".mpd", ".mkv", ".ts"
)

private val OG_VIDEO_PATTERNS = listOf(
    Regex("""<meta[^>]+property=["']og:video:secure_url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
    Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video:secure_url["']""", RegexOption.IGNORE_CASE),
    Regex("""<meta[^>]+property=["']og:video:url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
    Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video:url["']""", RegexOption.IGNORE_CASE),
    Regex("""<meta[^>]+property=["']og:video["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
    Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video["']""", RegexOption.IGNORE_CASE),
    Regex("""<meta[^>]+name=["']twitter:player:stream["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
)

private val HTML_VIDEO_TAG_PATTERN =
    Regex("""<(?:video|source)[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

private val JSON_LD_CONTENT_URL_PATTERN =
    Regex(""""contentUrl"\s*:\s*"([^"]+)"""")

private val EMBEDDED_STREAM_URL_PATTERN =
    Regex("""https?://[^\s"'<>\\]+?\.(?:mp4|m3u8|webm|mpd)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)

private val OG_TITLE_PATTERN =
    Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val HTML_TITLE_PATTERN =
    Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val OG_DESC_PATTERN =
    Regex("""<meta[^>]+property=["']og:description["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

class VideoLinkResolver {

    suspend fun resolve(rawInput: String): ResolvedVideoSource = withContext(Dispatchers.IO) {
        val normalizedUrl = normalizeUrl(rawInput)
            ?: return@withContext ResolvedVideoSource.Failed(
                "الرابط غير صالح. يرجى لصق رابط يبدأ بـ https:// أو رابط فيديو مباشر."
            )

        if (looksLikeDirectMediaUrl(normalizedUrl)) {
            return@withContext ResolvedVideoSource.PlayableStream(
                playableUrl = normalizedUrl,
                originalInputUrl = normalizedUrl,
                title = guessFilenameFromUrl(normalizedUrl)
            )
        }

        try {
            val connection = (URL(normalizedUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,video/*,*/*")
            }

            val finalUrl = connection.url.toString()
            val statusCode = connection.responseCode
            val contentType = connection.contentType.orEmpty().lowercase(Locale.ROOT)

            if (statusCode in 200..399 && isPlayableContentType(contentType)) {
                connection.disconnect()
                return@withContext ResolvedVideoSource.PlayableStream(
                    playableUrl = finalUrl,
                    originalInputUrl = normalizedUrl,
                    title = guessFilenameFromUrl(finalUrl),
                    mimeType = contentType
                )
            }

            val html = if (statusCode in 200..399 &&
                (contentType.contains("html") || contentType.contains("text") || contentType.isEmpty())
            ) {
                readLimitedText(connection)
            } else {
                ""
            }
            connection.disconnect()

            if (html.isNotBlank()) {
                val extractedTitle = extractMeta(html, OG_TITLE_PATTERN)
                    ?: extractMeta(html, HTML_TITLE_PATTERN)
                val extractedDesc = extractMeta(html, OG_DESC_PATTERN)

                val candidateStream = findPlayableStreamInHtml(html, finalUrl)
                if (candidateStream != null) {
                    return@withContext ResolvedVideoSource.PlayableStream(
                        playableUrl = candidateStream,
                        originalInputUrl = normalizedUrl,
                        title = extractedTitle ?: guessFilenameFromUrl(candidateStream)
                    )
                }

                // For YouTube or similar major platforms, enrich title via public oEmbed if missing
                val enrichedTitle = if (isYouTubeUrl(finalUrl) && extractedTitle.isNullOrBlank()) {
                    fetchYouTubeOEmbedTitle(finalUrl) ?: extractedTitle
                } else {
                    extractedTitle
                }

                return@withContext ResolvedVideoSource.WebPageFallback(
                    pageUrl = finalUrl,
                    title = enrichedTitle,
                    description = extractedDesc,
                    reasonMessage = "هذه الصفحة تعرض الفيديو عبر مشغل ويب محمي؛ يمكنك تشغيله هنا أو تحميل ملف الفيديو للترجمة والدبلجة المتزامنة الكاملة."
                )
            }

            return@withContext ResolvedVideoSource.WebPageFallback(
                pageUrl = normalizedUrl,
                title = fetchYouTubeOEmbedTitle(normalizedUrl),
                description = null,
                reasonMessage = "تم فتح الرابط في مشغل الويب المدمج. للمواقع المحمية التي تمنع البث المباشر، يمكنك استخدام خيار اختيار ملف الفيديو للترجمة والدبلجة الكاملة."
            )
        } catch (e: Exception) {
            Log.w(TAG, "Link resolution fell back to web mode for $normalizedUrl", e)
            // Still verify if it's a reachable webpage vs malformed network error
            return@withContext ResolvedVideoSource.WebPageFallback(
                pageUrl = normalizedUrl,
                title = null,
                description = null,
                reasonMessage = "تعذر استخراج بث مباشر من هذا الرابط (${e.localizedMessage ?: "حماية الموقع"})، تم فتحه في المشغل المدمج."
            )
        }
    }

    private fun normalizeUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains(" ")) return null
        val withScheme = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            trimmed.contains(".") -> "https://$trimmed"
            else -> return null
        }
        return try {
            val parsed = URL(withScheme)
            if (parsed.host.isNullOrBlank()) null else parsed.toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun looksLikeDirectMediaUrl(url: String): Boolean {
        val cleanPath = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return DIRECT_MEDIA_EXTENSIONS.any { cleanPath.endsWith(it) }
    }

    private fun isPlayableContentType(contentType: String): Boolean {
        return contentType.startsWith("video/") ||
            contentType.contains("mpegurl") ||
            contentType.contains("dash+xml") ||
            contentType.contains("application/mp4")
    }

    private fun findPlayableStreamInHtml(html: String, baseUrl: String): String? {
        val candidates = mutableListOf<String>()
        OG_VIDEO_PATTERNS.forEach { regex ->
            regex.find(html)?.groupValues?.getOrNull(1)?.let { candidates.add(it) }
        }
        HTML_VIDEO_TAG_PATTERN.findAll(html).forEach { match ->
            match.groupValues.getOrNull(1)?.let { candidates.add(it) }
        }
        JSON_LD_CONTENT_URL_PATTERN.findAll(html).forEach { match ->
            match.groupValues.getOrNull(1)?.let { candidates.add(it) }
        }
        EMBEDDED_STREAM_URL_PATTERN.findAll(html).forEach { match ->
            candidates.add(match.value)
        }

        for (rawCandidate in candidates) {
            val cleaned = rawCandidate
                .replace("\\u002F", "/")
                .replace("\\/", "/")
                .replace("&amp;", "&")
                .trim()
            if (cleaned.isEmpty()) continue
            val absolute = resolveRelativeUrl(baseUrl, cleaned) ?: continue
            if (looksLikeDirectMediaUrl(absolute)) {
                return absolute
            }
        }
        return null
    }

    private fun resolveRelativeUrl(baseUrl: String, candidate: String): String? {
        return try {
            URL(URL(baseUrl), candidate).toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun extractMeta(html: String, regex: Regex): String? {
        return regex.find(html)?.groupValues?.getOrNull(1)
            ?.replace("&amp;", "&")
            ?.replace("&quot;", "\"")
            ?.replace("&#39;", "'")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    private fun readLimitedText(connection: HttpURLConnection): String {
        val input = BufferedInputStream(connection.inputStream)
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (total < MAX_HTML_BYTES) {
            val read = input.read(buffer)
            if (read <= 0) break
            out.write(buffer, 0, read)
            total += read
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun isYouTubeUrl(url: String): Boolean {
        val host = try {
            URL(url).host.lowercase(Locale.ROOT)
        } catch (_: Exception) {
            ""
        }
        return host.contains("youtube.com") || host.contains("youtu.be")
    }

    private fun fetchYouTubeOEmbedTitle(videoUrl: String): String? {
        if (!isYouTubeUrl(videoUrl)) return null
        return try {
            val encoded = URLEncoder.encode(videoUrl, Charsets.UTF_8.name())
            val oembedUrl = "https://www.youtube.com/oembed?url=$encoded&format=json"
            val conn = (URL(oembedUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 5_000
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                JSONObject(body).optString("title").trim().takeIf { it.isNotBlank() }
            } else {
                conn.disconnect()
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun guessFilenameFromUrl(url: String): String? {
        val clean = url.substringBefore('?').substringBefore('#')
        val last = clean.substringAfterLast('/', "").trim()
        return last.takeIf { it.isNotBlank() }
    }
}
