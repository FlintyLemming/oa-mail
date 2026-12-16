package moe.flinty.oamail.reader

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale
import moe.flinty.oamail.cache.MIB
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Tag

/**
 * Thrown when untrusted HTML exceeds pre-DOM tag complexity or 4 MiB input/output byte budgets.
 * Never echoes untrusted HTML content in its message.
 */
class HtmlComplexityLimitException : RuntimeException("HTML complexity or size limit exceeded")

data class SanitizedHtml(
    val document: String,
    val externalImages: Map<String, HttpUrl>,
    val cidResources: Map<String, String> = emptyMap(),
    val blockedHttpImageCount: Int = 0,
)

class HtmlSanitizer(
    private val maxHtmlBytes: Int = MAX_HTML_BYTES,
    private val maxRawTagOpeners: Int = MAX_RAW_TAG_OPENERS,
    private val maxOutputNodes: Int = MAX_OUTPUT_NODES,
    private val random: SecureRandom = SecureRandom(),
) {
    init {
        require(maxHtmlBytes > 0) { "maxHtmlBytes must be positive" }
        require(maxRawTagOpeners >= 0) { "maxRawTagOpeners must be non-negative" }
        require(maxOutputNodes >= 0) { "maxOutputNodes must be non-negative" }
    }

    fun sanitize(html: String, cidIds: Set<String>): SanitizedHtml {
        // 1. Pre-DOM input byte size and raw '<' complexity bounds BEFORE constructing any DOM.
        enforcePreDomBounds(html)

        val normalizedCids = LinkedHashMap<String, String>(cidIds.size)
        for (rawCid in cidIds) {
            val normalized = normalizeContentId(rawCid) ?: continue
            normalizedCids[normalized] = normalized
        }

        val parsed = Jsoup.parse(html, "")
        val cleanDoc = Document.createShell("")
        cleanDoc.outputSettings()
            .prettyPrint(false)
            .charset(StandardCharsets.UTF_8)
            .syntax(Document.OutputSettings.Syntax.html)

        val head = cleanDoc.head()
        head.appendElement("meta").attr("charset", "utf-8")
        head.appendElement("meta")
            .attr("name", "viewport")
            .attr("content", "width=device-width, initial-scale=1.0")
        head.appendElement("meta")
            .attr("http-equiv", "Content-Security-Policy")
            .attr("content", EXPECTED_CSP)

        val externalImagePathsByUrl = LinkedHashMap<String, String>()
        val externalImages = LinkedHashMap<String, HttpUrl>()
        val cidPathsByKey = LinkedHashMap<String, String>()
        val cidResources = LinkedHashMap<String, String>()
        var blockedHttpImages = 0
        var emittedNodes = 0

        val stack = ArrayDeque<WalkFrame>()
        val sourceBody = parsed.body()
        val initialChildren = sourceBody.childNodes()
        for (i in initialChildren.lastIndex downTo 0) {
            stack.addLast(WalkFrame(initialChildren[i], cleanDoc.body()))
        }

        while (stack.isNotEmpty()) {
            val frame = stack.removeLast()
            val node = frame.source
            when (node) {
                is TextNode -> {
                    val text = node.wholeText
                    if (text.isNotEmpty()) {
                        // Drop pure indentation whitespace directly inside structural table containers
                        // where HTML ignores inter-tag whitespace, preventing table-heavy emails from
                        // inflating DOM node count and serialized output size.
                        if (text.isBlank() && frame.targetParent.tagName() in TABLE_STRUCTURAL_CONTAINERS) {
                            continue
                        }
                        if (++emittedNodes > maxOutputNodes) throw HtmlComplexityLimitException()
                        frame.targetParent.appendChild(TextNode(text))
                    }
                }

                is Element -> {
                    val tag = node.tagName().lowercase(Locale.ROOT)
                    if (tag in DROPPED_SUBTREE_TAGS) {
                        continue
                    }
                    if (tag == "img") {
                        val rawSrc = node.attr("src")
                        val resolvedSrc = resolveImageSrc(
                            rawSrc = rawSrc,
                            normalizedCids = normalizedCids,
                            cidPathsByKey = cidPathsByKey,
                            cidResources = cidResources,
                            externalImagePathsByUrl = externalImagePathsByUrl,
                            externalImages = externalImages,
                            onBlockedHttp = { blockedHttpImages++ },
                        ) ?: continue

                        if (++emittedNodes > maxOutputNodes) throw HtmlComplexityLimitException()
                        val cleanImg = Element(Tag.valueOf("img"), "")
                        cleanImg.attr("src", resolvedSrc)
                        copyBoundedPlainAttr(node, cleanImg, "alt", MAX_TEXT_ATTR_CHARS)
                        copyBoundedPlainAttr(node, cleanImg, "title", MAX_TEXT_ATTR_CHARS)
                        copyBoundedIntAttr(node, cleanImg, "width", 1, MAX_IMAGE_DIMENSION_ATTR)
                        copyBoundedIntAttr(node, cleanImg, "height", 1, MAX_IMAGE_DIMENSION_ATTR)
                        copySanitizedStyle(node, cleanImg)
                        frame.targetParent.appendChild(cleanImg)
                        continue
                    }

                    if (tag in ALLOWED_ELEMENTS) {
                        if (++emittedNodes > maxOutputNodes) throw HtmlComplexityLimitException()
                        val cleanEl = Element(Tag.valueOf(tag), "")
                        copyGlobalAllowedAttrs(node, cleanEl)
                        when (tag) {
                            "a" -> copySafeAnchorHref(node, cleanEl)
                            "td", "th", "col", "colgroup" -> copyTableAttrs(node, cleanEl)
                            "ol" -> copyBoundedIntAttr(node, cleanEl, "start", 1, MAX_LIST_START_ATTR)
                        }
                        frame.targetParent.appendChild(cleanEl)
                        val children = node.childNodes()
                        for (i in children.lastIndex downTo 0) {
                            stack.addLast(WalkFrame(children[i], cleanEl))
                        }
                    } else {
                        // Unwrap unknown benign wrapper elements (e.g. <font>, Outlook <o:p>) while preserving text.
                        val children = node.childNodes()
                        for (i in children.lastIndex downTo 0) {
                            stack.addLast(WalkFrame(children[i], frame.targetParent))
                        }
                    }
                }

                // Comments, DataNodes, XmlDeclarations, DocumentTypes, CDataNodes are dropped by default.
                else -> Unit
            }
        }

        val serialized = "<!DOCTYPE html>\n" + cleanDoc.outerHtml()
        if (utf8ByteLengthBounded(serialized, maxHtmlBytes) > maxHtmlBytes) {
            throw HtmlComplexityLimitException()
        }

        return SanitizedHtml(
            document = serialized,
            externalImages = externalImages.toMap(),
            cidResources = cidResources.toMap(),
            blockedHttpImageCount = blockedHttpImages,
        )
    }

    private fun enforcePreDomBounds(html: String) {
        if (html.length > maxHtmlBytes) {
            throw HtmlComplexityLimitException()
        }
        var ltCount = 0
        var utf8Bytes = 0
        var i = 0
        val len = html.length
        while (i < len) {
            val ch = html[i]
            if (ch == '<' && ++ltCount > maxRawTagOpeners) {
                throw HtmlComplexityLimitException()
            }
            val stepBytes = when {
                ch.code < 0x80 -> {
                    i++
                    1
                }
                ch.code < 0x800 -> {
                    i++
                    2
                }
                Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(html[i + 1]) -> {
                    i += 2
                    4
                }
                else -> {
                    i++
                    3
                }
            }
            utf8Bytes += stepBytes
            if (utf8Bytes > maxHtmlBytes) {
                throw HtmlComplexityLimitException()
            }
        }
    }

    private fun resolveImageSrc(
        rawSrc: String,
        normalizedCids: Map<String, String>,
        cidPathsByKey: MutableMap<String, String>,
        cidResources: MutableMap<String, String>,
        externalImagePathsByUrl: MutableMap<String, String>,
        externalImages: MutableMap<String, HttpUrl>,
        onBlockedHttp: () -> Unit,
    ): String? {
        val trimmed = rawSrc.trim()
        if (trimmed.isEmpty() || containsAsciiControl(trimmed)) return null

        if (trimmed.length >= 4 && trimmed.substring(0, 4).equals("cid:", ignoreCase = true)) {
            val cidKey = normalizeCidUri(trimmed) ?: return null
            val matched = normalizedCids[cidKey] ?: return null
            return cidPathsByKey.getOrPut(matched) {
                val path = "cid/${generateOpaqueToken()}"
                cidResources[path] = matched
                path
            }
        }

        val httpUrl = trimmed.toHttpUrlOrNull() ?: return null
        if (httpUrl.username.isNotEmpty() || httpUrl.password.isNotEmpty()) return null
        if (httpUrl.host.isBlank()) return null

        return when (httpUrl.scheme) {
            "https" -> {
                val canonical = httpUrl.toString()
                externalImagePathsByUrl.getOrPut(canonical) {
                    val path = "image/${generateOpaqueToken()}"
                    externalImages[path] = httpUrl
                    path
                }
            }
            "http" -> {
                onBlockedHttp()
                null
            }
            else -> null
        }
    }

    private fun copyGlobalAllowedAttrs(source: Element, target: Element) {
        val dir = source.attr("dir").trim().lowercase(Locale.ROOT)
        if (dir in ALLOWED_DIR_VALUES) {
            target.attr("dir", dir)
        }
        val lang = source.attr("lang").trim()
        if (lang.isNotEmpty() && LANG_ATTR_REGEX.matches(lang)) {
            target.attr("lang", lang)
        }
        copyBoundedPlainAttr(source, target, "title", MAX_TEXT_ATTR_CHARS)
        copySanitizedStyle(source, target)
    }

    private fun copySafeAnchorHref(source: Element, target: Element) {
        val rawHref = source.attr("href").trim()
        if (rawHref.isEmpty() || containsAsciiControl(rawHref)) return
        val url = rawHref.toHttpUrlOrNull() ?: return
        if (url.scheme != "http" && url.scheme != "https") return
        if (url.host.isBlank()) return
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return
        target.attr("href", url.toString())
        target.attr("rel", "noopener noreferrer nofollow")
    }

    private fun copyTableAttrs(source: Element, target: Element) {
        copyBoundedIntAttr(source, target, "colspan", 1, MAX_TABLE_SPAN_ATTR)
        copyBoundedIntAttr(source, target, "rowspan", 1, MAX_TABLE_SPAN_ATTR)
        copyBoundedIntAttr(source, target, "span", 1, MAX_TABLE_SPAN_ATTR)
        val align = source.attr("align").trim().lowercase(Locale.ROOT)
        if (align in ALLOWED_ALIGN_VALUES) {
            target.attr("align", align)
        }
        val valign = source.attr("valign").trim().lowercase(Locale.ROOT)
        if (valign in ALLOWED_VALIGN_VALUES) {
            target.attr("valign", valign)
        }
    }

    private fun copyBoundedPlainAttr(source: Element, target: Element, attr: String, maxChars: Int) {
        if (!source.hasAttr(attr)) return
        val raw = source.attr(attr)
        val cleaned = buildString(minOf(raw.length, maxChars)) {
            for (ch in raw) {
                if (length >= maxChars) break
                if (ch.code >= 0x20 && ch.code != 0x7F) {
                    append(ch)
                }
            }
        }.trim()
        if (cleaned.isNotEmpty()) {
            target.attr(attr, cleaned)
        }
    }

    private fun copyBoundedIntAttr(source: Element, target: Element, attr: String, min: Int, max: Int) {
        val raw = source.attr(attr).trim()
        if (raw.isEmpty() || !DIGITS_ONLY_REGEX.matches(raw)) return
        val parsed = raw.toIntOrNull() ?: return
        if (parsed in min..max) {
            target.attr(attr, parsed.toString())
        }
    }

    private fun copySanitizedStyle(source: Element, target: Element) {
        if (!source.hasAttr("style")) return
        val sanitized = sanitizeInlineStyle(source.attr("style"))
        if (sanitized != null) {
            target.attr("style", sanitized)
        }
    }

    private fun generateOpaqueToken(): String {
        val bytes = ByteArray(OPAQUE_TOKEN_BYTES)
        random.nextBytes(bytes)
        val chars = CharArray(bytes.size * 2)
        bytes.forEachIndexed { index, b ->
            val unsigned = b.toInt() and 0xFF
            chars[index * 2] = HEX_CHARS[unsigned ushr 4]
            chars[index * 2 + 1] = HEX_CHARS[unsigned and 0x0F]
        }
        return String(chars)
    }

    private data class WalkFrame(
        val source: Node,
        val targetParent: Element,
    )

    companion object {
        const val MAX_HTML_BYTES: Int = 4 * MIB.toInt()
        const val MAX_RAW_TAG_OPENERS: Int = 100_000
        const val EXPECTED_CSP: String =
            "default-src 'none'; script-src 'none'; connect-src 'none'; img-src 'self'; " +
                "style-src 'unsafe-inline'; font-src 'none'; media-src 'none'; frame-src 'none'; " +
                "object-src 'none'; base-uri 'none'; form-action 'none'"

        internal const val MAX_OUTPUT_NODES = 125_000
        private val TABLE_STRUCTURAL_CONTAINERS = setOf(
            "table", "thead", "tbody", "tfoot", "tr", "colgroup",
        )
        private const val MAX_TEXT_ATTR_CHARS = 512
        private const val MAX_IMAGE_DIMENSION_ATTR = 4_096
        private const val MAX_TABLE_SPAN_ATTR = 100
        private const val MAX_LIST_START_ATTR = 10_000
        private const val MAX_INLINE_STYLE_CHARS = 1_024
        private const val MAX_STYLE_DECLARATIONS = 16
        private const val MAX_BORDER_WIDTH_PX = 16
        private const val OPAQUE_TOKEN_BYTES = 16

        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
        )

        private val LANG_ATTR_REGEX = Regex("^[A-Za-z0-9-]{1,35}$")
        private val DIGITS_ONLY_REGEX = Regex("^\\d{1,6}$")
        private val HEX_COLOR_REGEX = Regex("^#(?:[0-9a-f]{3}|[0-9a-f]{6})$")
        private val BORDER_PX_REGEX = Regex("^(\\d{1,2})px$")

        private val ALLOWED_DIR_VALUES = setOf("ltr", "rtl", "auto")
        private val ALLOWED_ALIGN_VALUES = setOf("left", "center", "right", "justify")
        private val ALLOWED_VALIGN_VALUES = setOf("top", "middle", "bottom", "baseline")

        private val DROPPED_SUBTREE_TAGS = setOf(
            "script", "style", "iframe", "frame", "frameset", "noframes",
            "object", "embed", "applet", "param", "svg", "math", "canvas",
            "video", "audio", "source", "track", "form", "input", "button",
            "select", "option", "optgroup", "textarea", "fieldset", "legend",
            "datalist", "output", "meter", "progress", "link", "base", "meta",
            "title", "head", "template", "portal", "dialog", "map", "area",
            "picture", "marquee", "bgsound", "keygen", "menuitem", "slot",
            "noscript",
        )

        private val ALLOWED_ELEMENTS = setOf(
            "div", "p", "br", "hr", "blockquote", "pre", "address",
            "section", "article", "header", "footer", "main", "aside",
            "figure", "figcaption", "center",
            "h1", "h2", "h3", "h4", "h5", "h6",
            "ul", "ol", "li", "dl", "dt", "dd",
            "table", "thead", "tbody", "tfoot", "tr", "th", "td", "caption", "colgroup", "col",
            "span", "b", "strong", "i", "em", "u", "s", "strike", "del", "ins",
            "small", "sub", "sup", "code", "kbd", "samp", "var", "mark",
            "abbr", "cite", "q", "dfn", "time", "wbr", "bdi", "bdo",
            "a", "img",
        )

        private val ALLOWED_CSS_COLORS = setOf(
            "transparent",
            "black", "silver", "gray", "grey", "white", "maroon", "red", "purple",
            "fuchsia", "magenta", "green", "lime", "olive", "yellow", "navy",
            "blue", "teal", "aqua", "cyan", "orange",
            "aliceblue", "antiquewhite", "beige", "brown", "coral", "crimson",
            "darkblue", "darkgray", "darkgrey", "darkgreen", "darkorange", "darkred",
            "dimgray", "dimgrey", "dodgerblue", "firebrick", "forestgreen", "gainsboro",
            "gold", "goldenrod", "greenyellow", "indigo", "ivory", "khaki", "lavender",
            "lightblue", "lightgray", "lightgrey", "lightgreen", "lightyellow",
            "linen", "midnightblue", "mintcream", "mistyrose", "moccasin", "oldlace",
            "orangered", "orchid", "palegreen", "peru", "pink", "plum", "royalblue",
            "saddlebrown", "salmon", "seagreen", "seashell", "sienna", "skyblue",
            "slateblue", "slategray", "slategrey", "snow", "steelblue", "tan",
            "thistle", "tomato", "turquoise", "violet", "wheat", "whitesmoke",
        )

        private val ALLOWED_FONT_WEIGHTS = setOf(
            "normal", "bold", "100", "200", "300", "400", "500", "600", "700", "800", "900",
        )

        private val ALLOWED_FONT_STYLES = setOf("normal", "italic")
        private val ALLOWED_TEXT_ALIGNS = setOf("left", "right", "center", "justify", "start", "end")
        private val ALLOWED_WHITE_SPACES = setOf("normal", "nowrap", "pre", "pre-wrap", "pre-line")
        private val ALLOWED_BORDER_STYLES = setOf("none", "solid", "dashed", "dotted", "double")
        private val ALLOWED_BORDER_WIDTH_KEYWORDS = setOf("0", "thin", "medium", "thick")

        internal fun sanitizeInlineStyle(rawStyle: String): String? {
            if (rawStyle.isBlank() || rawStyle.length > MAX_INLINE_STYLE_CHARS) return null

            // Fail-closed on any escape, comment, at-rule, block delimiter, quote, or control char
            // anywhere in the style attribute to eliminate tokenization/smuggling differentials.
            for (i in rawStyle.indices) {
                val ch = rawStyle[i]
                if (ch == '\\' || ch == '@' || ch == '{' || ch == '}' || ch == '"' || ch == '\'' || ch == '!') {
                    return null
                }
                if ((ch.code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r') || ch.code == 0x7F) {
                    return null
                }
                if (ch == '/' && i + 1 < rawStyle.length && rawStyle[i + 1] == '*') {
                    return null
                }
                if (ch == '*' && i + 1 < rawStyle.length && rawStyle[i + 1] == '/') {
                    return null
                }
            }

            val accepted = ArrayList<String>()
            val declarations = rawStyle.split(';')
            for (decl in declarations) {
                if (accepted.size >= MAX_STYLE_DECLARATIONS) break
                val trimmed = decl.trim()
                if (trimmed.isEmpty()) continue
                if ('(' in trimmed || ')' in trimmed) continue

                val colon = trimmed.indexOf(':')
                if (colon <= 0 || colon == trimmed.lastIndex) continue
                val prop = trimmed.substring(0, colon).trim().lowercase(Locale.ROOT)
                val rawVal = trimmed.substring(colon + 1).trim().lowercase(Locale.ROOT)
                if (rawVal.isEmpty()) continue
                if (rawVal.contains("url") || rawVal.contains("var") || rawVal.contains("import") ||
                    rawVal.contains("expression")
                ) {
                    continue
                }

                val validatedValue = when (prop) {
                    "color", "background-color" -> rawVal.takeIf(::isAllowedCssColor)
                    "font-weight" -> rawVal.takeIf { it in ALLOWED_FONT_WEIGHTS }
                    "font-style" -> rawVal.takeIf { it in ALLOWED_FONT_STYLES }
                    "text-align" -> rawVal.takeIf { it in ALLOWED_TEXT_ALIGNS }
                    "white-space" -> rawVal.takeIf { it in ALLOWED_WHITE_SPACES }
                    "border", "border-top", "border-right", "border-bottom", "border-left" ->
                        sanitizeBorderValue(rawVal)
                    else -> null
                }
                if (validatedValue != null) {
                    accepted += "$prop: $validatedValue"
                }
            }

            return if (accepted.isEmpty()) null else accepted.joinToString("; ")
        }

        private fun isAllowedCssColor(value: String): Boolean =
            HEX_COLOR_REGEX.matches(value) || value in ALLOWED_CSS_COLORS

        private fun sanitizeBorderValue(raw: String): String? {
            val tokens = raw.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (tokens.isEmpty() || tokens.size > 3) return null
            if (tokens.size == 1 && tokens[0] == "none") return "none"

            var width: String? = null
            var style: String? = null
            var color: String? = null
            for (token in tokens) {
                val parsedWidth = parseBorderWidth(token)
                when {
                    parsedWidth != null -> {
                        if (width != null) return null
                        width = parsedWidth
                    }
                    token in ALLOWED_BORDER_STYLES -> {
                        if (style != null) return null
                        style = token
                    }
                    isAllowedCssColor(token) -> {
                        if (color != null) return null
                        color = token
                    }
                    else -> return null
                }
            }
            val normalized = listOfNotNull(width, style, color)
            return if (normalized.isEmpty()) null else normalized.joinToString(" ")
        }

        private fun parseBorderWidth(token: String): String? {
            if (token in ALLOWED_BORDER_WIDTH_KEYWORDS) return token
            val match = BORDER_PX_REGEX.matchEntire(token) ?: return null
            val px = match.groupValues[1].toIntOrNull() ?: return null
            return if (px in 0..MAX_BORDER_WIDTH_PX) "${px}px" else null
        }

        private fun containsAsciiControl(value: String): Boolean {
            for (ch in value) {
                if (ch.code <= 0x1F || ch.code == 0x7F) return true
            }
            return false
        }

        internal fun utf8ByteLengthBounded(value: String, limit: Int): Int {
            var bytes = 0
            var i = 0
            val len = value.length
            while (i < len) {
                val ch = value[i]
                bytes += when {
                    ch.code < 0x80 -> {
                        i++
                        1
                    }
                    ch.code < 0x800 -> {
                        i++
                        2
                    }
                    Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(value[i + 1]) -> {
                        i += 2
                        4
                    }
                    else -> {
                        i++
                        3
                    }
                }
                if (bytes > limit) return bytes
            }
            return bytes
        }
    }
}
