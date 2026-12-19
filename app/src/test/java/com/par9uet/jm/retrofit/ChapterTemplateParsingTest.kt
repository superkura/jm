package com.par9uet.jm.retrofit

import com.par9uet.jm.retrofit.interceptor.isUsableChapterTemplatePayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every chapter template layout the site has shipped must yield the full image
 * list. `cache` is an optional suffix and is empty on most live pages, so an
 * empty or absent value must never be reported as a parse failure.
 */
class ChapterTemplateParsingTest {

    @Test
    fun jsLiteralWithUnquotedKeysAndEmptyCache() {
        // Shape served by the live CDN pages.
        val html = """
            <html><head><link rel="stylesheet" href="/templates/frontend/airav/owlcarousel/assets/owl.carousel.min.css"></head>
            <script>
              const result = { images: ['00001.webp','00002.webp','00003.webp'] };
              const config = { jmid: '1497398', imghost: 'https://cdn-msp12.jmdanjonproxy.xyz', cache: '' };
              var aid = 1497398; var scramble_id = 220980; var speed = '';
            </script>
            </html>
        """.trimIndent()

        val parsed = parseHtmlDetailed(html)

        assertEquals(
            listOf(
                "https://cdn-msp12.jmdanjonproxy.xyz/media/photos/1497398/00001.webp",
                "https://cdn-msp12.jmdanjonproxy.xyz/media/photos/1497398/00002.webp",
                "https://cdn-msp12.jmdanjonproxy.xyz/media/photos/1497398/00003.webp",
            ),
            parsed.imageUrls,
        )
        assertTrue(parsed.diagnostic.contains("imageSource=result"))
        assertFalse(parsed.diagnostic.contains("missing="))
        assertEquals(1497398 to 220980, parseRange(html))
        assertEquals("", parseSpeed(html))
    }

    @Test
    fun strictJsonInAnyKeyOrderWithCacheSuffix() {
        val html = """
            <script>
              var result = {"images":["00001.webp","00002.webp"]};
              var config = {"imghost":"https://img.example","jmid":"123","cache":"?v=1700000000"};
              var aid = 123; var scramble_id = 220980; var speed = "0";
            </script>
        """.trimIndent()

        assertEquals(
            listOf(
                "https://img.example/media/photos/123/00001.webp?v=1700000000",
                "https://img.example/media/photos/123/00002.webp?v=1700000000",
            ),
            parseHtmlDetailed(html).imageUrls,
        )
        assertEquals("0", parseSpeed(html))
    }

    @Test
    fun cacheKeyMayBeAbsentEntirely() {
        val html = """
            <script>
              let result = { images: ['00001.webp'] };
              let config = { jmid: '123', imghost: 'https://img.example' };
            </script>
        """.trimIndent()

        assertEquals(
            listOf("https://img.example/media/photos/123/00001.webp"),
            parseHtmlDetailed(html).imageUrls,
        )
    }

    @Test
    fun jmidFallsBackToAidAndHostMayLackScheme() {
        val html = """
            <script>
              window.result = {"images":["00001.webp"]};
              window.config = {"imghost":"//img.example/","cache":""};
              window.aid = 1497398;
            </script>
        """.trimIndent()

        assertEquals(
            listOf("https://img.example/media/photos/1497398/00001.webp"),
            parseHtmlDetailed(html).imageUrls,
        )
    }

    @Test
    fun imageEntriesMayAlreadyBeAbsoluteUrls() {
        val html = """
            <script>
              const result = { images: ['https://tencent.jmdanjonproxy.xyz/media/photos/123/00001.webp', '00002.webp'] };
              const config = { jmid: '123', imghost: 'https://img.example', cache: '' };
            </script>
        """.trimIndent()

        assertEquals(
            listOf(
                "https://tencent.jmdanjonproxy.xyz/media/photos/123/00001.webp",
                "https://img.example/media/photos/123/00002.webp",
            ),
            parseHtmlDetailed(html).imageUrls,
        )
    }

    @Test
    fun pageArrWithDataOriginalDomainAttribute() {
        val html = """
            <html><body>
              <div data-original-domain="https://cdn-old.example">
                <img data-original="00001.webp" id="album_photo_1">
              </div>
              <script>
                var page_arr = ['00001.webp','00002.webp','00003.webp'];
                var scramble_id = 220980;
                var aid = 1497398;
              </script>
            </body></html>
        """.trimIndent()

        val parsed = parseHtmlDetailed(html)

        assertEquals(
            listOf(
                "https://cdn-old.example/media/photos/1497398/00001.webp",
                "https://cdn-old.example/media/photos/1497398/00002.webp",
                "https://cdn-old.example/media/photos/1497398/00003.webp",
            ),
            parsed.imageUrls,
        )
        assertTrue(parsed.diagnostic.contains("imageSource=page_arr"))
        assertTrue(isUsableChapterTemplatePayload(200, html))
    }

    @Test
    fun pageArrOfPageNumbersUsesPaddedFileNames() {
        val html = """
            <div data-original-domain="https://cdn-old.example"></div>
            <script>var page_arr = [1,2,10]; var aid = 777;</script>
        """.trimIndent()

        assertEquals(
            listOf(
                "https://cdn-old.example/media/photos/777/00001.webp",
                "https://cdn-old.example/media/photos/777/00002.webp",
                "https://cdn-old.example/media/photos/777/00010.webp",
            ),
            parseHtmlDetailed(html).imageUrls,
        )
    }

    @Test
    fun imgElementsRemainAFallbackWhenNoScriptListExists() {
        val html = """
            <html><body>
              <img id="album_photo_1" data-original="https://cdn.example/media/photos/123/00001.webp">
              <img id="album_photo_2" src="https://cdn.example/media/photos/123/00002.webp">
              <img src="https://ads.example/banner.png">
            </body></html>
        """.trimIndent()

        val parsed = parseHtmlDetailed(html)

        assertEquals(
            listOf(
                "https://cdn.example/media/photos/123/00001.webp",
                "https://cdn.example/media/photos/123/00002.webp",
            ),
            parsed.imageUrls,
        )
        assertTrue(parsed.diagnostic.contains("imageSource=img-elements"))
    }

    @Test
    fun nestedObjectsAndStringsDoNotBreakExtraction() {
        val html = """
            <script>
              const result = { images: ['00001.webp','00002.webp'], meta: { note: '} not the end' } };
              const config = { jmid: '123', imghost: 'https://img.example', cache: '' };
            </script>
        """.trimIndent()

        assertEquals(
            listOf(
                "https://img.example/media/photos/123/00001.webp",
                "https://img.example/media/photos/123/00002.webp",
            ),
            parseHtmlDetailed(html).imageUrls,
        )
    }

    @Test
    fun wafPageReportsBlockAndNoImages() {
        val html = "<meta name=\"viewport\" content=\"width=device-width\">" +
            "<div style=\"margin-top:50px\">TPERROR:10049(403)</div>"

        val parsed = parseHtmlDetailed(html)

        assertTrue(parsed.imageUrls.isEmpty())
        assertTrue(parsed.diagnostic.contains("markers=waf_block"))
        assertFalse(isUsableChapterTemplatePayload(200, html))
    }
}
