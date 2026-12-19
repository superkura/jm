package com.par9uet.jm.repository

import com.par9uet.jm.repository.impl.chapterTemplateFailureReason
import com.par9uet.jm.repository.impl.shouldRetryChapterPicList
import com.par9uet.jm.retrofit.model.NetWorkResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterTemplateFailurePolicyTest {
    private val wafDiagnostic = "htmlLength=135; title=<none>; missing=result_assignment,images," +
        "config_assignment,imghost,jmid,cache; markers=waf_block"
    private val wafPage = "<div style=\"margin-top:50px\">TPERROR:10049(403)</div>"

    @Test
    fun wafPageReportsTheBlockInsteadOfAParseFailure() {
        val reason = chapterTemplateFailureReason(wafPage, wafDiagnostic)
        assertTrue(reason.contains("安全防护拦截"))
        assertFalse(reason.contains("页面结构无法解析"))
    }

    @Test
    fun cloudflareMarkerWithoutTerrorCodeIsAlsoReportedAsBlocked() {
        val reason = chapterTemplateFailureReason(
            "<html>Checking your browser</html>",
            "htmlLength=1200; markers=cloudflare",
        )
        assertTrue(reason.contains("安全防护拦截"))
    }

    @Test
    fun unknownPageLayoutKeepsTheParseFailureMessage() {
        val reason = chapterTemplateFailureReason(
            "<html><body>maintenance</body></html>",
            "htmlLength=900; markers=none",
        )
        assertTrue(reason.contains("页面结构无法解析"))
    }

    @Test
    fun wafBlocksAndUnknownLayoutsAreNotRetriedAutomatically() {
        assertFalse(shouldRetryChapterPicList(NetWorkResult.Error("章节模板被网站安全防护拦截（WAF）：$wafDiagnostic")))
        assertFalse(shouldRetryChapterPicList(NetWorkResult.Error("章节图片页面结构无法解析：$wafDiagnostic")))
        assertFalse(shouldRetryChapterPicList(NetWorkResult.Error("x：markers=cloudflare")))
    }

    @Test
    fun transportAndServerFailuresAreStillRetried() {
        assertTrue(shouldRetryChapterPicList(NetWorkResult.Error("章节图片模板请求失败：timeout")))
        assertTrue(shouldRetryChapterPicList(NetWorkResult.Error("所有 API 地址均连接失败：SocketTimeoutException")))
        assertTrue(shouldRetryChapterPicList(NetWorkResult.Error("获取章节图片列表失败：未知错误")))
    }

    @Test
    fun httpRejectionsAreNotRetried() {
        assertFalse(shouldRetryChapterPicList(NetWorkResult.Error("请求失败 HTTP 403")))
        assertFalse(shouldRetryChapterPicList(NetWorkResult.Error("请求失败 HTTP 503")))
    }
}
