package com.par9uet.jm.retrofit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterTemplateWafDetectionTest {
    /** Body served by www.cdnhjk.net with HTTP 200 when the edge rejects a token. */
    private val shortWafPage = (
        "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n" +
            "        <div style=\"margin-top:50px\">TPERROR:10049(403)</div>\n    "
        )

    /** Variant served by www.cdngwc.net that also embeds the Cloudflare beacon. */
    private val beaconWafPage =
        "<div style=\"margin-top:50px\">TPERROR:10049(403)</div>" +
            "<script src=\"https://static.cloudflareinsights.com/beacon.min.js\"></script>"

    private val realTemplate = """
        <script>
          const result = {"images":["00001.webp","00002.webp"]};
          const config = {"jmid":"1487787","imghost":"https://cdn.example","cache":""};
          var aid = '1487787'; var scramble_id = 220980;
        </script>
    """.trimIndent()

    @Test
    fun wafBlockPagesAreDetectedEvenWithoutCloudflareMarkers() {
        assertTrue(isWafBlockedPage(shortWafPage))
        assertTrue(isWafBlockedPage(beaconWafPage))
        assertFalse(shortWafPage.contains("cloudflare", ignoreCase = true))
    }

    @Test
    fun realChapterTemplateIsNotTreatedAsBlocked() {
        assertFalse(isWafBlockedPage(realTemplate))
    }

    @Test
    fun chapterTemplateWithMissingScriptsIsNotTreatedAsWaf() {
        val brokenPage = "<html><head><title>Just a moment...</title></head><body></body></html>"
        assertFalse(isWafBlockedPage(brokenPage))
    }
}
