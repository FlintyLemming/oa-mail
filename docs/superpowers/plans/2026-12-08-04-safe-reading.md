# MIME、安全阅读与附件 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将加密 MIME 转成可离线阅读的正文和附件，同时确保不可信邮件不能执行脚本、窃取认证或访问设备及内网。

**Architecture:** 后台有界 MIME parser 产出原生邮件头和受计量对象；HTML 经过白名单净化，WebView 只读取受控内部 origin。外部图片由匿名、限网段的独立客户端代理到内部资源，附件经受限 Provider 或 SAF 流式导出。

**Tech Stack:** Apache Mime4j streaming parser、jsoup、Android WebView、OkHttp、ContentProvider、Storage Access Framework、02 / 03 的存储与下载层。

**Spec:** [设计 §3.4、§7、§8.2、§12、§13](../specs/2026-12-08-oa-mail-android-client-design.md)。前置 [03](2026-12-08-03-mail-data.md)；继承 [00](2026-12-08-00-oa-mail-execution-order.md)；下一步 05。

## Global Constraints

- “受限制的 WebView 只承担 HTML 正文。”
- “To/Cc/Bcc 以 MIME 明确提供的信息为准，不从服务端扁平收件人列表猜测。”
- “净化、CSP 与请求拦截共同约束正文，不将‘禁用 JavaScript’视为完整隔离。”
- “外部图片使用**独立的无认证 HTTP 客户端**”。
- “首版仅加载 HTTPS 外部图片”。
- “首版不将其持久写入邮件缓存。”
- “不得为了外部打开而留下不计量的永久明文副本。”
- 正文成功下载、解析并首屏可用后才创建本地已读；后台解析永远不创建已读。

---

## Task 04.1：有界 MIME 解析和附件归一化

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/reader/MimeParser.kt`
- Create: `app/src/main/java/moe/flinty/oamail/reader/MimeModels.kt`
- Create: `app/src/main/java/moe/flinty/oamail/reader/MimeBudgets.kt`
- Test: `app/src/test/java/moe/flinty/oamail/reader/MimeParserTest.kt`
- Create: `app/src/test/resources/mime/` 中 `plain.eml`、`html-cid.eml`、`multipart-alternative.eml`、`retained-attachment.eml`、`split-attachment.eml`

**Interfaces:**
- Produces: `Mailbox(address: String, displayName: String?)`；`MailHeaders(from: List<Mailbox>, to: List<Mailbox>, cc: List<Mailbox>, bcc: List<Mailbox>, subject: String?, sentAt: Instant?)`。
- Produces: `AttachmentRef` sealed interface：`Remote(reference: RemoteAttachment)`、`Embedded(partId: String, objectId: ObjectId, filename: String, mimeType: String?, sizeBytes: Long)`。
- Produces: `ParsedBody(headers: MailHeaders, html: ObjectId?, text: ObjectId?, plainSearchText: String, cid: Map<String,ObjectId>, attachments: List<AttachmentRef>)`。
- Produces: `MimeParser.parse(input: InputStream, ticket: CacheTicket, remote: List<RemoteAttachment>): ParsedBody`，为 suspend。本任务只产出已解析 staging，不发布正文 READY；04.2 在净化能力存在后接入完整 BodyRepository。

- [ ] **Step 1：写 fixture 与 RED。** plain.eml 使用 CRLF：

```text
From: "Sender" <sender@example.test>
To: one@example.test
Cc: two@example.test
Bcc: hidden@example.test
Subject: =?UTF-8?B?5rWL6K+V?=
MIME-Version: 1.0
Content-Type: text/plain; charset=UTF-8
Content-Transfer-Encoding: base64

5Lit5paH5q2j5paH
```

```kotlin
@Test fun decodedOutputIsBoundedIndependentlyFromMimeInput() {
    val budget = MimeBudgets(maxDecodedBytes = 8, maxParts = 2, maxDepth = 1)
    budget.consumeDecoded(8)
    assertThrows(MimeLimitException::class.java) { budget.consumeDecoded(1) }
    budget.enterPart(depth = 1)
    budget.enterPart(depth = 1)
    assertThrows(MimeLimitException::class.java) { budget.enterPart(depth = 1) }
}
```

parser 测试通过预算内 test sink 输出对象，断言解码主题“测试”、正文“中文正文”、Bcc 只来自 MIME、html-cid 的 Content-ID map、multipart/alternative 优先 HTML 且纯文本可用于搜索。再测 GBK / ISO-8859-1、quoted-printable、缺 charset 的受控降级和未知 charset 的可理解错误。

- [ ] **Step 2：运行 `./gradlew :app:testDebugUnitTest --tests '*MimeParserTest'`，确认 RED。**

- [ ] **Step 3：实现流式 parser 及缓存提交。**

```kotlin
class MimeBudgets(
    private val maxDecodedBytes: Long = 128L * MIB,
    private val maxParts: Int = 512,
    private val maxDepth: Int = 16
) {
    private var decoded = 0L
    private var parts = 0
    fun consumeDecoded(bytes: Long) {
        if (bytes < 0 || bytes > maxDecodedBytes - decoded) throw MimeLimitException()
        decoded += bytes
    }
    fun enterPart(depth: Int) {
        if (depth > maxDepth || parts == maxParts) throw MimeLimitException()
        parts++
    }
}
```

Mime4j token / content handler 在 IO / Default 后台线程工作；头总量 256 KiB、单头 16 KiB、部件512、深度16、所有 transfer-decoded 字节累计128 MB、单个 HTML / text4 MB。任何字符集转换后的输出再计量，不能只限制编码输入。每个新产物先经 CacheManager 预留并写 EncryptedObjectStore，不落明文临时文件；parser 的中间字符串只允许有界正文 / 小头，不把附件转 ByteArray。

multipart/alternative 选择可用 HTML 否则 plain；multipart/related 解析 CID，匹配时去除 `< >` 并规范 cid scheme，不把 CID 变远程 URL。相同 CID 重复且内容冲突视为无效引用，不任意读取本地文件。inline CID 默认不重复列为普通附件，用户可下载的附件保留真实信息。

已补核对 `OpenArchiver/packages/backend/src/helpers/emlUtils.ts:143-220`：正常拆分直接移除非 inline 部件、保留被引用的 CID，不生成空附件占位；失败时保留原 MIME。`IngestionService.ts:1863-1948` 的 preserveOriginal 分支不建附件表；`:1993-2020` 的默认分支会给提取到的附件建立远端引用。因此 fixture 必须包括“正常拆分 + CID”“原 MIME + 空远端数组”“剥离失败的原 MIME + 远端引用”，不能假设不存在的 partId/hash 响应字段。

附件目录以服务端引用为主（非空时），否则以 MIME 的非 inline 部件为主；同一 MIME partId 只创建一个条目，CID 只作为正文资源，不再加一份 MIME 附件行。当两套表示同时存在时，以规范 filename、类型、解码大小建立候选分组，而不是证明内容相同：单组显示一个附件条目并保留 remote 与 embedded 两种来源信息；重复名称 / 大小造成歧义时，组内列明各部件供用户选择，不能丢弃不同部件，也不能在未验证前把任一 embedded 字节标为远端缓存命中。取得远端内容后用 SHA-256 与嵌入内容验证相同才真正合并存储来源；不得为了判重预取独立附件。该分组扩展 `AttachmentRef`：增加 `Alternatives(label: String, entries: List<AttachmentRef>)`，entries 只含 Remote / Embedded，不递归；04.4 与06.4必须先选择一个实际来源后执行。没有候选匹配的 MIME 部件保留为单独 Embedded。

plainSearchText 同样受4 MB解码正文上限约束，不引入额外未说明的截断；正文索引不同于03小API的64 KiB metadata字段上限。本任务返回ParsedBody及对象归属信息，异常回收自己的staging；只有04.2的完整提交才能把这些对象发布为可读缓存。

- [ ] **Step 4：GREEN。** 语料覆盖 damaged boundary、过深嵌套、多个 From、内嵌 message/rfc822、超大 base64、合法空正文、CID 缺失；超限不 READY、不已读、不阻塞 UI。附件双形态完成 fixture 对照后才能验收。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: parse bounded MIME into encrypted readable content`。

## Task 04.2：HTML 净化、内部资源和 WebView 隔离

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/reader/HtmlSanitizer.kt`
- Create: `app/src/main/java/moe/flinty/oamail/reader/BodyRepository.kt`
- Create: `app/src/main/java/moe/flinty/oamail/reader/BodyResourceRouter.kt`
- Create: `app/src/main/java/moe/flinty/oamail/reader/SafeBodyWebView.kt`
- Test: `app/src/test/java/moe/flinty/oamail/reader/HtmlSanitizerTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/reader/BodyIsolationTest.kt`

**Interfaces:**
- Consumes: 04.1 ParsedBody、03.fetchMime、02 CacheCommitter。
- Produces: `BodyRepository.ensureBody(key: MailKey, priority: FetchPriority): BodyHandle`，为 suspend；`BodyHandle(key, headers, manifestId, attachments)` 为 Closeable 并持有 pin。
- Produces: `SanitizedHtml(document: String, externalImages: Map<String,HttpUrl>)`；`HtmlSanitizer.sanitize(html: String, cidIds: Set<String>): SanitizedHtml`。
- Produces: `BodySession(id: String, key: MailKey, resources: BodyResourceRouter)`，随机会话 ID、关闭后全部资源失效；`BodyResourceRouter.intercept(url: Uri): WebResourceResponse` 对所有请求都返回本地资源或拒绝，不返回 null。
- Produces: `SafeBodyWebView(context, session, onPresented: () -> Unit, onExternalLink: (Uri) -> Unit)`；页面代码在 06 通过 AndroidView 使用。

- [ ] **Step 1：写净化 RED。**

```kotlin
@Test fun activeAndRemoteResourcesCannotSurviveAsNetworkUrls() {
    val html = "<script>alert(1)</script><iframe src='https://x.example'></iframe>" +
        "<img src='https://x.example/pixel'><div style='background:url(https://x.example/bg)'>x</div>"
    val result = HtmlSanitizer().sanitize(html, emptySet())
    val document = Jsoup.parse(result.document)
    assertTrue(document.select("script,iframe,form,svg,object,embed,link,meta[http-equiv=refresh]").isEmpty())
    assertFalse(document.html().contains("url("))
    assertTrue(document.select("img").all { it.attr("src").startsWith("image/") })
    assertEquals(1, result.externalImages.size)
}
```

- [ ] **Step 2：运行 `./gradlew :app:testDebugUnitTest --tests '*HtmlSanitizerTest'`，确认 RED。**

- [ ] **Step 3：实现白名单和完全拦截。**

BodyRepository执行 fetchMime → parse → sanitize → CacheCommitter.commit，所有正文和CID引用同事务READY；plainSearchText完整写入加密索引，为单封正文事务单独预留DB增长/WAL。失败保留旧READY并回收新staging，成功才修正附件UNKNOWN。该流程有独立集成测试验证没有sanitize就不能提交READY。

在jsoup建DOM前先执行4 MB输入字节上限，并以原始`<`字符计数≤100,000、净化输出节点≤125,000作为保守节点上界，超出明确报复杂度超限；避免4MB极短标签产生百万DOM节点。净化输出也限4MB。只允许正文文本、段落、列表、引用、表格、基本字体强调和图片。移除 script / form / iframe / object / embed / svg / math / canvas / video / audio / link / base / meta、所有 on* / srcset / ping / download 属性。`a.href` 只保存 HTTP/HTTPS，图片 src 改成相对路径 `cid/<opaque>` 或 `image/<opaque>`（不以斜线开头，保留base URL中的session前缀），远程原 URL 只在应用 map，data / file / content / intent / javascript URL 全部去除。

样式只保留小型可解析白名单：color、background-color 的标准色 / hex、font-weight 数字或 normal/bold、font-style normal/italic、text-align、white-space、border 的有界纯值；禁止反斜线、注释、函数、url、var、@import 与远程字体，删除 style 标签。可牺牲复杂邮件排版换取明确隔离，不能用正则删 `url(` 后保留任意 CSS。

固定应用内部 origin 使用 `https://body.oamail.invalid/<session>/`，所有资源 ID 为不可猜测映射，解析后核对 scheme / host / port / session / exact path；拒绝路径穿越与任意 query。HTML 引入受控 viewport 与如下 CSP（正文内的 CSP 一律先移除）：

```text
default-src 'none'; script-src 'none'; connect-src 'none'; img-src 'self'; style-src 'unsafe-inline'; font-src 'none'; media-src 'none'; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'
```

```kotlin
with(webView.settings) {
    javaScriptEnabled = false
    javaScriptCanOpenWindowsAutomatically = false
    allowFileAccess = false
    allowContentAccess = false
    domStorageEnabled = false
    databaseEnabled = false
    cacheMode = WebSettings.LOAD_NO_CACHE
    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    setSupportMultipleWindows(false)
}
CookieManager.getInstance().setAcceptCookie(false)
CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
```

同时关闭 file URL 跨域访问，删除 / 不添加 JavaScript interface，生产关闭 WebView 调试；不设置下载监听去自动下载任意资源。`shouldInterceptRequest` 任何未命中的 URL 都返回 403 空资源；不让 WebView 自行上网。HTML 资源通过本地响应设置 no-store，正文与 CID 不进入 WebView 磁盘缓存。Safe Browsing 使用平台能力，不因正文展示而关闭。

顶层导航只认 `request.isForMainFrame && request.hasGesture()` 的 HTTP/HTTPS 链接，交 ACTION_VIEW 浏览器且零认证头；自动导航 / redirect / popup 全拒绝。没有外部浏览器时提供可理解错误，不回退为 WebView 带认证打开。`onPageCommitVisible` 只在当前内部文档、当前 generation、正文提交完成且 Activity 可见时触发一次 presented；空白页和错误页不能触发。纯文本路径由 06 的 Compose 首次布局可见回调触发相同语义。

- [ ] **Step 4：GREEN。** BodyIsolationTest 嵌入记录请求的测试服务，初次正文加载请求计数必须为0；尝试脚本、CSS背景、字体、SVG、meta refresh、iframe、表单、file/content、重定向均无外泄。设备断网可读 CID，页面关闭后旧内部 URL 返回拒绝。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: isolate sanitized mail bodies from network and device resources`。

## Task 04.3：匿名外部图片、精确许可与私网拦截

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/reader/ExternalImagePolicy.kt`
- Create: `app/src/main/java/moe/flinty/oamail/reader/PublicAddressPolicy.kt`
- Create: `app/src/main/java/moe/flinty/oamail/reader/ExternalImageLoader.kt`
- Modify: `app/src/main/java/moe/flinty/oamail/reader/BodyResourceRouter.kt`
- Test: `app/src/test/java/moe/flinty/oamail/reader/PublicAddressPolicyTest.kt`
- Test: `app/src/test/java/moe/flinty/oamail/reader/ExternalImageLoaderTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/reader/ImageConsentTest.kt`

**Interfaces:**
- Consumes: `ImagePermissionStore.allowed`、`DownloadCoordinator`；绝不接收 `CredentialVault` / `ApiClientFactory` / token provider。
- Produces: `PublicAddressPolicy.isPublic(address: InetAddress): Boolean`；`ExternalImagePolicy.allowOnce(sessionId)`、`isAllowed(session, uniqueSender): Boolean`、`close(sessionId)`。
- Produces: `ExternalImageLoader.load(session, imageId, url): ImageResult`、`cancelSender(sender)`、`closeSession(session)`，load 为 suspend；`ImageResult` 表示有界内存编码图片或明确阻止原因。

- [ ] **Step 1：写 IP / HTTPS RED。**

```kotlin
@Test fun localAndMappedAddressesAreNeverPublic() {
    listOf("127.0.0.1", "0.0.0.0", "10.0.0.1", "172.16.0.1", "192.168.1.1",
        "169.254.169.254", "100.64.0.1", "::1", "::", "fc00::1", "fe80::1",
        "::ffff:127.0.0.1").forEach {
        assertFalse(it, PublicAddressPolicy.isPublic(InetAddress.getByName(it)))
    }
}
```

加入 multicast、保留 / 文档网段、IPv4 嵌入 IPv6、IPv6 scope id、混合 public/private DNS 结果、DNS 二次解析换成私网。测试图片仅本地 MockWebServer；测试注入允许回环的 resolver / dialer 只放在 test 源集，不留下生产 allowPrivate 开关。

- [ ] **Step 2：运行 `./gradlew :app:testDebugUnitTest --tests '*PublicAddressPolicyTest' --tests '*ExternalImageLoaderTest'`，确认 RED。**

- [ ] **Step 3：实现默认拒绝的匿名加载。**

```kotlin
val client = OkHttpClient.Builder()
    .cookieJar(CookieJar.NO_COOKIES)
    .cache(null)
    .followRedirects(false)
    .followSslRedirects(false)
    .proxy(Proxy.NO_PROXY)
    .build()
```

这是独立 builder，不 clone API client；没有 X-API-Key、Authorization、Cookie、Referer、mTLS KeyManager。禁用自动重定向并手动最多5跳，每跳只允许 HTTPS、无 URL credentials，重新检查 host 和 DNS。自定义 Dns 将系统解析的所有地址检查为可公开路由；有一个 forbidden 就拒绝整个结果；将这组已验证地址直接交 OkHttp 连接，不能检查一次后重新用另一个 resolver 解析。禁用自动代理防止由代理在客户端不可见处改成私网；不复用 API connection pool。拒绝 loopback / unspecified / link-local / site-local / multicast / ULA / CGNAT / 保留地址及映射形式，不仅靠 `isSiteLocalAddress`。域名字符串拦截 localhost 是额外规则，不替代 IP 检查。

网络请求必须在 foreground BodySession 且 policy 允许时发生；本次许可只存在 session 内存；persistent 仅在单一 From 地址且确认后由 Store 保存。即使 url host 与 archive 相同也走这个匿名客户端，认证失败是预期行为。撤销 Flow 取消该 sender 所有在途 Call / decode，清除该 session 内存图片并关闭后续资源映射；再次请求必须重新许可，不能仅隐藏按钮。

接受安全栅格 image MIME 并验证 magic / 解码尺寸，拒绝 SVG / HTML 和 polyglot 类型不符。单张编码8 MB、会话32 MB、单张16百万像素、同时解码32 MB；只显示动画首帧，避免无限帧解码。图片只存有限内存，不进邮件数据库、临时文件或 WebView 磁盘缓存。与正文 / 附件共享下载许可，总在途下载仍≤2。

- [ ] **Step 4：GREEN。** MockWebServer 检查每跳 headers 为零应用认证，TLS server 看不到 client cert；同源图片也不泄漏；无许可零请求、一次许可关闭失效、exact local part 不扩大、撤销会停止后续请求；拒绝私网重定向与 DNS rebinding。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: load consented images without credentials or private-network access`。

## Task 04.4：附件获取、直接保存和安全名称

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/attachment/AttachmentRepository.kt`
- Create: `app/src/main/java/moe/flinty/oamail/attachment/AttachmentNames.kt`
- Create: `app/src/main/java/moe/flinty/oamail/attachment/AttachmentExporter.kt`
- Test: `app/src/test/java/moe/flinty/oamail/attachment/AttachmentNamesTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/attachment/AttachmentExporterTest.kt`

**Interfaces:**
- Produces: `AttachmentRepository.obtain(key: MailKey, ref: AttachmentRef): CachedAttachment`，返回持有 pin 的加密对象；`CachedAttachment(objectId, filename, mimeType, plaintextBytes)` 为 Closeable。
- Produces: `safeDisplayFilename(raw: String): String`；`AttachmentExporter.save(key, ref, target: Uri): SaveResult`、`saveEml(key, target): SaveResult`；`SaveResult { SAVED, CANCELLED, FAILED }`。所有 IO suspend。

- [ ] **Step 1：写名称和直接保存 RED。**

```kotlin
@Test fun filenameNeverBecomesPrivateStoragePath() {
    assertEquals("report.pdf", safeDisplayFilename("../../report.pdf"))
    assertEquals("report.pdf", safeDisplayFilename("C:\\temp\\report.pdf"))
    assertEquals("attachment", safeDisplayFilename("\u0000"))
}
```

设备使用测试 DocumentsProvider：给出比 cache limit 大的虚构流，断言 save 成功但 cache object 字节不增长；中断写入与用户取消不返回 SAVED，输出 handle 关闭且调用可行的文档删除。

- [ ] **Step 2：运行定向 unit / instrumentation，确认 RED。**

- [ ] **Step 3：实现两条数据路径。**

```kotlin
fun safeDisplayFilename(raw: String): String {
    val basename = raw.replace('\\', '/').substringAfterLast('/')
    return basename.filter { it >= ' ' && it != '\u007f' }
        .trim().take(180).ifBlank { "attachment" }
}
```

展示名仅建议保存名，不当私有文件路径；再移除 bidi 控制字符避免扩展名视觉混淆，但不把它称为文件内容安全扫描。缓存名随机 ObjectId。Remote 只经授权 storagePath 下载并在实际流逐块预算；Embedded 从已验证 MIME 对象 / 解码部件读取，不额外请求服务器。附件类型无法判定用 `application/octet-stream`，展示实际状态：未下载 / 下载中 / 已可打开 / 失败。

已知附件>总容量直接拒绝缓存下载并提供“调整上限 / 保存到文件”；未知大小达到缓存限额时中断并解释，用户另选直接保存后重新流式请求。SAF `ACTION_CREATE_DOCUMENT` 返回用户指定 Uri 后，直接由 API 流或解密流复制到 ContentResolver OutputStream，不先制造完整私有副本；这条用户导出不计缓存，但内存 buffer 仍固定大小、占用一个 foreground 下载槽。

保存成功必须 read EOF、flush、close 均成功；取消 / 异常关闭资源并 `DocumentsContract.deleteDocument` 尽力移除未完成文件，无法删除时明确告知残留位置，不报成功。保存 EML 从归档 MIME 输出，并提示可能不含服务端拆出的独立附件。所有导出都事先提示“导出的明文不再受 OA Mail 的加密与清理保护”。

- [ ] **Step 4：GREEN。** 测有 / 无 Content-Length、附件大小虚报、无可用磁盘、恶意文件名、MIME 内部附件、目标 provider 写 / close 报错、用户取消；保存 EML 不声称原始完整投递文件。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: save attachments directly without oversized cache copies`。

## Task 04.5：受限附件 Provider 与首屏阅读确认

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/attachment/AttachmentProvider.kt`
- Create: `app/src/main/java/moe/flinty/oamail/attachment/ShareLeaseStore.kt`
- Create: `app/src/main/java/moe/flinty/oamail/reader/ReadingSession.kt`
- Modify: `app/src/main/AndroidManifest.xml`
- Test: `app/src/androidTest/java/moe/flinty/oamail/attachment/AttachmentProviderTest.kt`
- Test: `app/src/test/java/moe/flinty/oamail/reader/ReadingSessionTest.kt`

**Interfaces:**
- Produces: `ShareLeaseStore.grant(key, objectId): Uri`、`revoke(uri)`、`revokeIdentity(identity)`。
- Produces: `ReadingSession.presented(sessionId)`、`detachRenderer()`、`setVisible(visible: Boolean)`、`close()`；内部关联 BodyHandle、ReadStateStore 和 CacheManager，并确保首屏确认只消费一次。detachRenderer释放当前WebView/资源流但不关闭ViewModel拥有的BodyHandle；setVisible(false)暂停图片，导航离开或ViewModel清除才close会话并撤销一次许可。

- [ ] **Step 1：写 RED 测试。**

```kotlin
@Test fun stalePresentationCannotMarkMailRead() = runTest {
    var reads = 0
    val gate = PresentationGate("current") { reads++ }
    gate.presented("old")
    assertEquals(0, reads)
    gate.presented("current")
    gate.presented("current")
    assertEquals(1, reads)
}
```

本任务定义 `PresentationGate(id: String, onPresented: suspend () -> Unit)`，`presented` 为 suspend；仅用于当前 ReadingSession 的一遍确认。另测预取没有 ReadingSession、解析失败 / 离线缺正文都不创建 gate。

- [ ] **Step 2：运行 `./gradlew :app:testDebugUnitTest --tests '*ReadingSessionTest'` 及 Provider 设备测试，确认 RED。**

- [ ] **Step 3：实现最小读权限与阅读回调。**

Provider authority=`${applicationId}.attachments`，`exported=false`、`grantUriPermissions=true`，只支持 `openFile(mode="r")` 和安全 displayName / size query。URI 只含随机 lease token，不暴露 objectId、路径、Token 或身份。grant 只发给用户选定 Activity，通过 ACTION_VIEW / chooser + FLAG_GRANT_READ_URI_PERMISSION 和 ClipData 传播；不授写、prefix 或持久权限。

API 24 使用只读 pipe，由后台解密流写入外部应用，不留下明文磁盘副本；外部应用需要 seek 而不支持 pipe 时明确提供“保存后打开”，不为兼容创建无限缓存明文副本。lease 有短时有效期（10 分钟），过期阻止新 open；已打开 pipe 持有 pin 直到关闭。身份移除 / 明确撤权立即 revoke 并 cancel pipe；重启不恢复 lease。目标应用找不到仍可走 SAF 保存，不下载查看器。

```kotlin
class PresentationGate(private val id: String, private val onPresented: suspend () -> Unit) {
    private val mutex = Mutex()
    private var consumed = false
    suspend fun presented(actual: String) = mutex.withLock {
        if (actual == id && !consumed) {
            onPresented()
            consumed = true
        }
    }
}
```

ReadingSession 在 gate 回调内再校验身份 / cacheGeneration / READY / UI 可见，然后 `markOpened(key)` 并更新 cache.openedByUser=true 与 lastAccess。后者失败不能丢掉已读，但必须报告存储错误；不要让后台打开数据流触发该回调。session close 释放 pin、WebView、图片请求与一次许可。成功显示不等待远程图片，也不因图片失败撤销阅读。

- [ ] **Step 4：GREEN。** 未授 URI、伪造 token、过期、写模式、跨身份均失败；合法目标只读成功；屏幕旋转不重复制造用户动作，导航返回后迟到 presented 无效；旧 swipe undo 无法覆盖本次阅读。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: grant temporary attachment access and acknowledge visible reading`。

## 阶段出口

运行全部 unit tests、正文 / 图片 / Provider 仪器测试、debug build 和 lint。任何正文产生未经许可网络请求、渲染路径可接触认证对象、磁盘出现明文共享副本，都阻止进入后续发布；不能以页面“看起来正常”代替隔离证据。
