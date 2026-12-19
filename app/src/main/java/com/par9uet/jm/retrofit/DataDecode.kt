package com.par9uet.jm.retrofit

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.Strictness
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.nio.charset.Charset
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

// TODO 改为 koin 注入，改为类，并实现 koinComponent
private val g: Gson = Gson().newBuilder().setStrictness(Strictness.LENIENT).create()

data class HtmlImageParseResult(
    val imageUrls: List<String>,
    val diagnostic: String,
)

/**
 * The CDN edge answers rejected chapter requests with HTTP 200 and a tiny WAF
 * page (for example `TPERROR:10049(403)`) instead of a real status code. Such a
 * body never contains the template, so recognise it explicitly and report the
 * real cause instead of a generic "page structure" failure.
 */
internal val WAF_BLOCK_MARKER = Regex(
    """(?i)TPERROR\s*:\s*\d+|\b10049\s*\(\s*403\s*\)|cf-chl|challenge-platform""",
)

internal fun isWafBlockedPage(html: String): Boolean = WAF_BLOCK_MARKER.containsMatchIn(html)

fun parseHtml(htmlStr: String): List<String> = parseHtmlDetailed(htmlStr).imageUrls

/**
 * Chapter templates are not a single format. The site has shipped several
 * layouts, and every one of them has to yield the full image list:
 *
 * 1. JS object literals with unquoted keys and single quotes (current CDN pages):
 *    `const result = { images: ['00001.webp'] };`
 *    `const config = { jmid: '123', imghost: 'https://cdn', cache: '' };`
 * 2. Strict JSON with quoted keys, in any key order, declared with
 *    `var` / `let` / `const` / `window.`.
 * 3. The older template that lists pages in `var page_arr = [...]` and carries
 *    the image host in a `data-original-domain="..."` attribute.
 * 4. Plain `<img>` elements (`data-original` / `data-src` / `src`).
 *
 * `cache` is an optional query suffix: the site serves it as an empty string
 * on most pages, so an empty or absent value is valid and must not fail.
 */
fun parseHtmlDetailed(htmlStr: String): HtmlImageParseResult {
    val resultObject = extractAssignedValue(htmlStr, "result")
    val configObject = extractAssignedValue(htmlStr, "config")
    val pageArray = extractAssignedValue(htmlStr, "page_arr")

    val resultImages = parseImageEntries(resultObject)
    val pageArrayImages = parseImageEntries(pageArray)
    val config = parseConfig(configObject)
    val attributeHost = Regex("""(?i)data-original-domain\s*=\s*(['"])(.*?)\1""")
        .find(htmlStr)
        ?.groupValues
        ?.getOrNull(2)
        ?.takeIf { it.isNotBlank() }
    // `jmid` is the photo id in the image path; `var aid` carries the same value
    // on pages whose config omits it.
    val jmId = config.jmId ?: Regex("""(?:var|let|const|window\.)\s*aid\s*=\s*['"]?(\d+)""")
        .find(htmlStr)
        ?.groupValues
        ?.getOrNull(1)
    val imgHost = normalizeImageHost(config.imgHost ?: attributeHost)
    val cache = config.cache.orEmpty()

    val structuredEntries = resultImages.ifEmpty { pageArrayImages }
    val structuredUrls = if (structuredEntries.isEmpty() || imgHost == null || jmId == null) {
        emptyList()
    } else {
        structuredEntries.mapNotNull { entry -> buildImageUrl(entry, imgHost, jmId, cache) }
    }
    if (structuredUrls.isNotEmpty()) {
        val source = if (resultImages.isNotEmpty()) "result" else "page_arr"
        return HtmlImageParseResult(
            imageUrls = structuredUrls,
            diagnostic = "imageSource=$source; parsedImages=${structuredUrls.size}; " +
                "cache=${if (cache.isBlank()) "empty" else "present"}; jmidSource=${config.jmId ?: "aid"}",
        )
    }

    val directImageUrls = extractChapterImageElements(htmlStr, imgHost ?: config.imgHost)
    if (directImageUrls.isNotEmpty()) {
        return HtmlImageParseResult(
            imageUrls = directImageUrls,
            diagnostic = "imageSource=img-elements; parsedImages=${directImageUrls.size}; " +
                "resultAssignment=${resultObject != null}; configAssignment=${configObject != null}",
        )
    }

    val title = Regex("""(?is)<title[^>]*>(.*?)</title>""")
        .find(htmlStr)
        ?.groupValues
        ?.getOrNull(1)
        ?.replace(Regex("""\s+"""), " ")
        ?.trim()
        ?.take(100)
        .orEmpty()
    val markers = listOf(
        "waf_block" to isWafBlockedPage(htmlStr),
        "cloudflare" to Regex("""(?i)cloudflare|cf-chl|challenge-platform""").containsMatchIn(htmlStr),
        "captcha" to Regex("""(?i)captcha|验证码|驗證碼""").containsMatchIn(htmlStr),
        "login" to Regex("""(?i)請先登入會員|请先登录|login""").containsMatchIn(htmlStr),
        "forbidden" to Regex("""(?i)access denied|forbidden|403""").containsMatchIn(htmlStr),
        "html_error" to Regex("""(?i)error 5\d\d|service unavailable|bad gateway""").containsMatchIn(htmlStr),
    ).filter { it.second }.joinToString(",") { it.first }.ifBlank { "none" }
    val missing = buildList {
        if (resultObject == null && pageArray == null) add("image_list_assignment")
        if (structuredEntries.isEmpty()) add("images")
        if (imgHost == null) add("imghost")
        if (jmId == null) add("jmid")
    }.joinToString(",")
    val diagnostic = buildString {
        append("htmlLength=${htmlStr.length}; title=${title.ifBlank { "<none>" }}; ")
        append("missing=$missing; markers=$markers")
    }
    Log.e("api", "解析漫画 HTML 图片失败：$diagnostic")
    return HtmlImageParseResult(emptyList(), diagnostic)
}

private data class ChapterConfig(val imgHost: String?, val jmId: String?, val cache: String?)

private fun parseConfig(configObject: String?): ChapterConfig {
    if (configObject == null) return ChapterConfig(null, null, null)
    val objectText = configObject.trim()
    val fromJson = runCatching {
        val o = g.fromJson(objectText, JsonObject::class.java)
        fun read(vararg names: String): String? = names.firstNotNullOfOrNull { name ->
            o?.get(name)?.takeIf { it.isJsonPrimitive }?.asString
        }
        ChapterConfig(
            imgHost = read("imghost", "imgHost", "imageHost"),
            jmId = read("jmid", "jmId"),
            // An empty string is a valid value: most pages carry no cache suffix.
            cache = read("cache"),
        )
    }.getOrNull()
    if (fromJson != null) return fromJson
    // Gson could not read the literal; fall back to a tolerant key lookup.
    fun field(vararg names: String): String? = names.firstNotNullOfOrNull { name ->
        Regex("""(?i)\b""" + Regex.escape(name) + """\s*:\s*(?:(['"])(.*?)\1|([^,}\s]+))""")
            .find(objectText)
            ?.let { match -> match.groupValues[2].ifEmpty { match.groupValues[3] } }
    }
    return ChapterConfig(
        imgHost = field("imghost", "imgHost", "imageHost"),
        jmId = field("jmid", "jmId"),
        cache = field("cache"),
    )
}

/** Image entries of a `result` object or a `page_arr` array, in page order. */
private fun parseImageEntries(assigned: String?): List<String> {
    if (assigned == null) return emptyList()
    val text = assigned.trim()
    val entries = runCatching {
        val element = g.fromJson(text, com.google.gson.JsonElement::class.java)
        val array = when {
            element == null -> null
            element.isJsonArray -> element.asJsonArray
            element.isJsonObject -> listOf("images", "list", "photos")
                .firstNotNullOfOrNull { key -> element.asJsonObject.get(key)?.takeIf { it.isJsonArray }?.asJsonArray }
            else -> null
        }
        array?.mapNotNull { item ->
            if (item.isJsonPrimitive) item.asString.trim().takeIf(String::isNotBlank) else null
        }
    }.getOrNull()
    if (!entries.isNullOrEmpty()) return entries
    // Tolerant fallback for literals Gson rejects (for example trailing commas).
    val body = text.substringAfter('[', "").substringBeforeLast(']', "")
    return Regex("""(['"])(.*?)\1""").findAll(body)
        .map { it.groupValues[2].trim() }
        .filter { it.isNotBlank() }
        .toList()
}

/**
 * Returns the balanced `{...}` or `[...]` literal assigned to [name], accepting
 * `var` / `let` / `const` / `window.` declarations and quoted strings inside.
 */
private fun extractAssignedValue(html: String, name: String): String? {
    val declaration = Regex("""(?:^|[;{}\s])(?:(?:const|let|var)\s+|window\s*\.\s*)?""" + Regex.escape(name) + """\s*=\s*""")
        .find(html) ?: return null
    var start = declaration.range.last + 1
    while (start < html.length && html[start].isWhitespace()) start++
    if (start >= html.length) return null
    val close = when (html[start]) {
        '{' -> '}'
        '[' -> ']'
        else -> return null
    }
    var depth = 0
    var quote: Char? = null
    var escaped = false
    for (index in start until html.length) {
        val char = html[index]
        if (quote != null) {
            when {
                escaped -> escaped = false
                char == '\\' -> escaped = true
                char == quote -> quote = null
            }
            continue
        }
        when (char) {
            '\'', '"', '`' -> quote = char
            html[start] -> depth++
            close -> {
                depth--
                if (depth == 0) return html.substring(start, index + 1)
            }
        }
    }
    return null
}

private fun normalizeImageHost(host: String?): String? {
    val trimmed = host?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
    return when {
        trimmed.startsWith("//") -> "https:$trimmed"
        trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed
        else -> "https://$trimmed"
    }
}

private fun buildImageUrl(entry: String, imgHost: String, jmId: String, cache: String): String? {
    val name = entry.trim()
    if (name.isBlank()) return null
    val candidate = when {
        name.startsWith("https://", ignoreCase = true) ||
            name.startsWith("http://", ignoreCase = true) -> name
        name.startsWith("//") -> "https:$name"
        name.startsWith("/") -> "$imgHost$name"
        // page_arr on older templates lists page numbers instead of file names.
        name.all(Char::isDigit) -> "$imgHost/media/photos/$jmId/${name.padStart(5, '0')}.webp$cache"
        else -> "$imgHost/media/photos/$jmId/$name$cache"
    }
    return candidate.takeIf { it.toHttpUrlOrNull() != null }
}

private fun extractChapterImageElements(html: String, imageHost: String?): List<String> {
    val imageTagRegex = Regex("""(?is)<img\b[^>]*>""")
    val attributeRegex = Regex("""(?i)\b(data-original|data-src|src)\s*=\s*(?:(['"])(.*?)\2|([^\s>]+))""")
    val pageImageMarker = Regex("""(?i)(?:\bid\s*=\s*['"]album_photo_\d+['"]|\bdata-page\s*=\s*['"]?\d+)""")
    val imageTags = imageTagRegex.findAll(html).map { it.value }.toList()
    val hasPageMarkers = imageTags.any { pageImageMarker.containsMatchIn(it) }
    val urls = LinkedHashSet<String>()
    val normalizedImageHost = imageHost
        ?.trim()
        ?.takeIf { it.isNotBlank() }
        ?.let { host ->
            when {
                host.startsWith("//") -> "https:${host.trimEnd('/')}"
                host.startsWith("https://", ignoreCase = true) ||
                    host.startsWith("http://", ignoreCase = true) -> host.trimEnd('/')
                else -> "https://${host.trimEnd('/')}"
            }
        }

    imageTags.forEach { imageTag ->
        if (hasPageMarkers && !pageImageMarker.containsMatchIn(imageTag)) return@forEach
        val attributes = attributeRegex.findAll(imageTag).toList()
        val rawUrl = attributes
            .sortedBy { match ->
                when (match.groupValues[1].lowercase()) {
                    "data-original" -> 0
                    "data-src" -> 1
                    else -> 2
                }
            }
            .firstOrNull()
            ?.groupValues
            ?.let { groups -> groups.getOrNull(3)?.ifBlank { groups.getOrNull(4).orEmpty() } }
            ?.replace("&amp;", "&")
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?: return@forEach

        val candidate = when {
            rawUrl.startsWith("//") -> "https:$rawUrl"
            rawUrl.startsWith("https://", ignoreCase = true) ||
                rawUrl.startsWith("http://", ignoreCase = true) -> rawUrl
            rawUrl.startsWith("/") && normalizedImageHost != null ->
                "$normalizedImageHost$rawUrl"
            !rawUrl.startsWith("/") && normalizedImageHost != null ->
                "$normalizedImageHost/media/photos/$rawUrl"
            else -> return@forEach
        }
        val parsed = candidate.toHttpUrlOrNull() ?: return@forEach
        if (parsed.encodedPath.contains("/media/photos/")) {
            urls += candidate
        }
    }
    return urls.toList()
}

fun parseRange(htmlStr: String): Pair<Int, Int> {
    var left = 0
    var right = 0
    val r1 = Regex("""(?:var|let|const|window\.)\s*aid\s*=\s*['"]?(\d+)""")
    val rs1 = r1.find(htmlStr)
    if (rs1 != null) {
        try {
            val str = rs1.groupValues[1]
            left = str.toInt()
        } catch (e: Exception) {
            Log.d("parse", "Error parse range, result object: ${e.stackTraceToString()}")
        }
    }

    val r2 = Regex("""(?:var|let|const|window\.)\s*scramble_id\s*=\s*['"]?(\d+)""")
    val rs2 = r2.find(htmlStr)
    if (rs2 != null) {
        try {
            val str = rs2.groupValues[1]
            right = str.toInt()
        } catch (e: Exception) {
            Log.d("parse", "Error parse range, result object: ${e.stackTraceToString()}")
        }
    }
    return left to right
}

fun parseSpeed(htmlStr: String): String {
    val speedRegex = Regex("""(?:var|let|const|window\.)\s*speed\s*=\s*(?:(['"])(.*?)\1|([^;\s]+))""")
    return speedRegex.find(htmlStr)?.let { match ->
        match.groupValues[2].ifEmpty { match.groupValues[3] }
    }.orEmpty()
}

fun decryptData(str: String): String {
    val decryptKey = ApiContext.getDataDecryptKey()
    val secretKey = SecretKeySpec(decryptKey.toByteArray(Charset.forName("UTF-8")), "AES")

    // 配置 Cipher
    val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
    cipher.init(Cipher.DECRYPT_MODE, secretKey)

    // 解密数据
    val encryptedBytes = android.util.Base64.decode(str, android.util.Base64.DEFAULT)
    val decryptedBytes = cipher.doFinal(encryptedBytes)

    return String(decryptedBytes, Charset.forName("UTF-8"))
}
