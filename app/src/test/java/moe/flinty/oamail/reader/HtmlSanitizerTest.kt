package moe.flinty.oamail.reader

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlSanitizerTest {

    @Test
    fun activeAndRemoteResourcesCannotSurviveAsNetworkUrls() {
        val html = "<script>alert(1)</script><iframe src='https://x.example'></iframe>" +
            "<img src='https://x.example/pixel'><div style='background:url(https://x.example/bg)'>x</div>"
        val result = HtmlSanitizer().sanitize(html, emptySet())
        val document = Jsoup.parse(result.document)
        assertTrue(document.select("script,iframe,form,svg,object,embed,link,meta[http-equiv=refresh]").isEmpty())
        assertFalse(document.html().contains("url("))
        assertTrue(document.select("img").all { it.attr("src").startsWith("image/") })
        assertEquals(1, result.externalImages.size)
        assertFalse(result.document.contains("https://x.example"))
    }

    @Test
    fun stripsDangerousElementsAndAttributesAndInjectsExactCsp() {
        val malicious = """
            <html>
            <head>
                <meta http-equiv="Content-Security-Policy" content="default-src * 'unsafe-inline' 'unsafe-eval'">
                <meta http-equiv="refresh" content="0;url=https://evil.example/bounce">
                <base href="https://evil.example/">
                <link rel="stylesheet" href="https://evil.example/a.css">
                <style>@import url('https://evil.example/b.css'); body { background: url(https://evil.example/c.png); }</style>
            </head>
            <body onload="evil()" background="https://evil.example/bg.png">
                <p onclick="steal()" onmouseover="x()">Safe paragraph</p>
                <form action="https://evil.example/post"><input name="pw"><button formaction="https://evil.example/btn">Go</button></form>
                <svg onload="alert(1)"><image href="https://evil.example/svg.png"/></svg>
                <math><mtext>math</mtext></math>
                <canvas></canvas>
                <video src="https://evil.example/v.mp4"><source src="https://evil.example/s.mp4"></video>
                <audio src="https://evil.example/a.mp3"></audio>
                <object data="https://evil.example/o.swf"></object>
                <embed src="https://evil.example/e.swf">
                <template><script>evil()</script></template>
                <noscript><img src="https://evil.example/ns.png"></noscript>
                <a href="https://good.example/path" ping="https://evil.example/ping" download="x.exe" target="_blank">Good Link</a>
                <a href="javascript:alert(1)">JS Link</a>
                <a href="intent://evil/#Intent;end">Intent Link</a>
                <a href="file:///etc/passwd">File Link</a>
                <a href="content://provider/item">Content Link</a>
                <img src="https://cdn.example/pic.png" srcset="https://evil.example/2x.png 2x" onerror="boom()" alt="Pic">
            </body>
            </html>
        """.trimIndent()

        val result = HtmlSanitizer().sanitize(malicious, emptySet())
        val doc = Jsoup.parse(result.document)

        assertTrue(
            doc.select(
                "script,style,form,input,button,select,textarea,iframe,frame,frameset,object,embed,applet," +
                    "svg,math,canvas,video,audio,source,track,link,base,template,noscript,meta[http-equiv=refresh]",
            ).isEmpty(),
        )
        assertFalse(result.document.contains("evil.example"))
        assertFalse(result.document.contains("onclick"))
        assertFalse(result.document.contains("onerror"))
        assertFalse(result.document.contains("onload"))
        assertFalse(result.document.contains("srcset"))
        assertFalse(result.document.contains("ping"))
        assertFalse(result.document.contains("download"))
        assertFalse(result.document.contains("formaction"))
        assertFalse(result.document.contains("javascript:"))
        assertFalse(result.document.contains("intent:"))
        assertFalse(result.document.contains("file://"))
        assertFalse(result.document.contains("content://"))

        // Only safe HTTP/HTTPS link keeps href.
        val links = doc.select("a")
        assertEquals("https://good.example/path", links[0].attr("href"))
        assertEquals("", links[0].attr("target"))
        assertEquals("", links[1].attr("href"))
        assertEquals("JS Link", links[1].text())
        assertEquals("", links[2].attr("href"))
        assertEquals("", links[3].attr("href"))
        assertEquals("", links[4].attr("href"))

        // Exactly ONE CSP meta matching the mandatory policy.
        val cspMetas = doc.select("meta[http-equiv=Content-Security-Policy]")
        assertEquals(1, cspMetas.size)
        assertEquals(HtmlSanitizer.EXPECTED_CSP, cspMetas.single().attr("content"))

        // Viewport meta present.
        assertEquals(1, doc.select("meta[name=viewport]").size)

        // Single HTTPS image rewritten to relative image/<opaque> (no leading slash).
        val imgs = doc.select("img")
        assertEquals(1, imgs.size)
        val imgSrc = imgs.single().attr("src")
        assertTrue(imgSrc.startsWith("image/"))
        assertFalse(imgSrc.startsWith("/"))
        assertEquals("https://cdn.example/pic.png", result.externalImages[imgSrc]?.toString())
    }

    @Test
    fun rewritesMatchedCidsAndStripsHttpDataFileContentIntentAndUnknownCids() {
        val html = """
            <img src="cid:logo@example.test" alt="Logo">
            <img src="CID:logo%40example.test" alt="Logo2">
            <img src="cid:missing@example.test" alt="Missing">
            <img src="http://insecure.example/a.png" alt="Http">
            <img src="https://secure.example/b.png" alt="Https">
            <img src="https://user:pass@secure.example/creds.png" alt="Creds">
            <img src="data:image/png;base64,iVBORw0KGgo=" alt="Data">
            <img src="file:///data/local/secret.png" alt="File">
            <img src="content://moe.flinty.oamail/secret" alt="Content">
            <img src="intent://scan/#Intent;end" alt="Intent">
            <img src="javascript:alert(1)" alt="Js">
            <img src="//protocol-relative.example/c.png" alt="ProtoRel">
        """.trimIndent()

        val result = HtmlSanitizer().sanitize(html, setOf("logo@example.test"))
        val doc = Jsoup.parse(result.document)
        val imgs = doc.select("img")

        // Only 2 CID refs (same opaque path) + 1 HTTPS external image survive.
        assertEquals(3, imgs.size)
        val cidSrc1 = imgs[0].attr("src")
        val cidSrc2 = imgs[1].attr("src")
        assertTrue(cidSrc1.startsWith("cid/"))
        assertFalse(cidSrc1.startsWith("/"))
        assertEquals(cidSrc1, cidSrc2)
        assertEquals("logo@example.test", result.cidResources[cidSrc1])

        val extSrc = imgs[2].attr("src")
        assertTrue(extSrc.startsWith("image/"))
        assertEquals(1, result.externalImages.size)
        assertEquals("https://secure.example/b.png", result.externalImages[extSrc]?.toString())
        assertFalse(result.document.contains("insecure.example"))
        assertFalse(result.document.contains("data:image"))
        assertFalse(result.document.contains("creds.png"))
        assertFalse(result.document.contains("protocol-relative.example"))
    }

    @Test
    fun inlineStyleAllowlistAllowsSafePropertiesAndRejectsCssBypassTricks() {
        val html = """
            <p id="ok" style="color: #1a2b3c; background-color: white; font-weight: 700; font-style: italic; text-align: center; white-space: pre-wrap; border: 1px solid #cccccc">Allowed</p>
            <p id="escape" style="color: red; background-image: \75 rl(https://evil.example/x)">Escaped</p>
            <p id="comment" style="color: red; background: u/**/rl(https://evil.example/y)">Commented</p>
            <p id="varfn" style="color: var(--evil); font-family: 'RemoteFont'">VarFn</p>
            <p id="import" style="@import url(https://evil.example/z.css); color: blue">Import</p>
            <p id="oversize" style="border: 99999px solid red; position: fixed; top: 0">Oversize</p>
        """.trimIndent()

        val result = HtmlSanitizer().sanitize(html, emptySet())
        val doc = Jsoup.parse(result.document)
        val paragraphs = doc.select("p")
        assertEquals(6, paragraphs.size)

        val okStyle = paragraphs[0].attr("style")
        assertTrue(okStyle.contains("color: #1a2b3c"))
        assertTrue(okStyle.contains("background-color: white"))
        assertTrue(okStyle.contains("font-weight: 700"))
        assertTrue(okStyle.contains("font-style: italic"))
        assertTrue(okStyle.contains("text-align: center"))
        assertTrue(okStyle.contains("white-space: pre-wrap"))
        assertTrue(okStyle.contains("border: 1px solid #cccccc"))

        // Backslash, comments, functions, @import, disallowed props must all be dropped completely.
        assertEquals("", paragraphs[1].attr("style"))
        assertEquals("", paragraphs[2].attr("style"))
        assertEquals("", paragraphs[3].attr("style"))
        assertEquals("", paragraphs[4].attr("style"))
        assertEquals("", paragraphs[5].attr("style"))
        assertFalse(result.document.contains("evil.example"))
        assertFalse(result.document.contains("RemoteFont"))
        assertFalse(result.document.contains("position"))
    }

    @Test
    fun enforcesRawTagOpenerBoundInputAndOutputByteBoundsAndHandlesDeepNesting() {
        val sanitizer = HtmlSanitizer()

        // > MAX_RAW_TAG_OPENERS (100,000) raw '<' characters rejected BEFORE building DOM.
        assertEquals(100_000, HtmlSanitizer.MAX_RAW_TAG_OPENERS)
        val tagBomb = "<b>".repeat(HtmlSanitizer.MAX_RAW_TAG_OPENERS + 1)
        assertThrows(HtmlComplexityLimitException::class.java) {
            sanitizer.sanitize(tagBomb, emptySet())
        }

        // Exactly MAX_RAW_TAG_OPENERS raw '<' (50,000 <b></b> pairs = 100,000 '<') is allowed if within byte bound.
        val atLimit = "<b></b>".repeat(HtmlSanitizer.MAX_RAW_TAG_OPENERS / 2)
        assertEquals(HtmlSanitizer.MAX_RAW_TAG_OPENERS, atLimit.count { it == '<' })
        val atLimitResult = sanitizer.sanitize(atLimit, emptySet())
        assertTrue(atLimitResult.document.contains("<b></b>"))

        // > 4 MiB UTF-8 input rejected (no silent truncation).
        val oversizeInput = "a".repeat(HtmlSanitizer.MAX_HTML_BYTES + 1)
        assertThrows(HtmlComplexityLimitException::class.java) {
            sanitizer.sanitize(oversizeInput, emptySet())
        }

        // Output exceeding bound rejected (never silently truncated).
        val tightSanitizer = HtmlSanitizer(maxHtmlBytes = 512)
        val inputUnderLimit = "<p>" + "x".repeat(450) + "</p>"
        assertThrows(HtmlComplexityLimitException::class.java) {
            tightSanitizer.sanitize(inputUnderLimit, emptySet())
        }

        // Output node budget enforced independently of raw '<' cap.
        val nodeTightSanitizer = HtmlSanitizer(maxOutputNodes = 10)
        assertThrows(HtmlComplexityLimitException::class.java) {
            nodeTightSanitizer.sanitize("<p>a</p>".repeat(6), emptySet()) // 12 nodes > 10
        }

        // Deeply nested elements (2,000 levels) must not StackOverflowError.
        val deepHtml = "<div>".repeat(2_000) + "deep-leaf" + "</div>".repeat(2_000)
        val deepResult = sanitizer.sanitize(deepHtml, emptySet())
        assertTrue(deepResult.document.contains("deep-leaf"))
    }

    @Test
    fun handlesComplexTableStatementHtmlAbove25kTagsAndPrunesTableStructuralWhitespaceOnly() {
        val sanitizer = HtmlSanitizer()
        // Realistic bank-statement style HTML: ~26,000 raw '<' with indented table markup and inline spans.
        val row = """
            <tr>
                <td><font><span>12/15</span></font></td>
                <td><span>Merchant</span> <span>Name</span></td>
                <td><b>100.00</b></td>
            </tr>
        """.trimIndent()
        // Each row has 16 raw '<' (tr, 3*td, font, 3*span, b = 9 pairs -> 18 '<'); 1,500 rows -> ~27,000 '<'.
        val statementHtml = buildString {
            append("<html><body><table><tbody>\n")
            repeat(1_500) {
                append(row).append('\n')
            }
            append("</tbody></table></body></html>")
        }
        val rawLtCount = statementHtml.count { it == '<' }
        assertTrue("Expected > 25,000 raw '<' like real CMB statements, got $rawLtCount", rawLtCount > 25_000)

        val result = sanitizer.sanitize(statementHtml, emptySet())
        val doc = Jsoup.parse(result.document)
        assertEquals(1_500, doc.select("tr").size)
        // Inline whitespace between sibling spans inside <td> must be preserved.
        assertEquals("Merchant Name", doc.select("tr").first()!!.select("td")[1].text())
        // Pure indentation whitespace directly inside <tbody>/<tr> is pruned to keep DOM compact.
        assertFalse(result.document.contains("<tbody>\n"))
        assertFalse(result.document.contains("<tr>\n"))
    }
}
