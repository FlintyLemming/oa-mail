# 安全连接与身份 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 建立可离线恢复、支持公开 CA + 可选 mTLS、具备分层能力检查和原子身份替换的单实例连接。

**Architecture:** 应用容器持有身份运行时与 Repository，页面只能得到脱敏状态。凭据与私钥资料经 Keystore AES-GCM 加密后原子保存；所有认证请求经过唯一的 origin 限制客户端。

**Tech Stack:** 现有 Kotlin / Compose 工具链、OkHttp、Moshi JsonReader、协程、Android Keystore、PKCS12、MockWebServer / okhttp-tls。

**Spec:** [设计 §4–6、§9.1、§13–14](../specs/2026-12-08-oa-mail-android-client-design.md)。先读 [00 总纲](2026-12-08-00-oa-mail-execution-order.md)。本计划完成后执行 02。

## Global Constraints

- “保留项目现有 minSdk 24（Android 7.0）基线”。
- “API Token 使用 **`X-API-Key`**”。
- “客户端证书链不加入服务端信任库。”
- “原始 P12 密码仅用于本次导入，不持久化。”
- “修改连接先保存在草稿中，测试成功后一次性替换，不先破坏可用配置。”
- “离线启动可使用已保存的连接身份阅读本地缓存，不要求每次启动先联网认证。”
- 继承 00 全部默认值、安全预算、Git 授权边界；此阶段不实现业务页面或真实实例连通性测试。

---

## Task 01.1：锁定依赖并建立可测试的应用容器

**Files:**
- Modify: `gradle/libs.versions.toml:1-24`、`build.gradle.kts:1-4`、`app/build.gradle.kts:4-7,71-79,98-111`
- Modify: `app/src/main/AndroidManifest.xml:2-10`
- Create: `app/src/main/java/moe/flinty/oamail/OAMailApplication.kt`
- Create: `app/src/main/java/moe/flinty/oamail/core/Identity.kt`
- Create: `app/src/main/java/moe/flinty/oamail/core/AppContainer.kt`
- Test: `app/src/test/java/moe/flinty/oamail/core/IdentityTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/core/ApplicationSmokeTest.kt`

**Interfaces:**
- Consumes: 现有 `OAMailTheme(darkTheme, dynamicColor, content)`，保留原样。
- Produces: 总纲的 `IdentityKey`、`SessionStamp`、`MailKey`、`FetchPriority`；`AppContainer(context: Context)`；`OAMailApplication.container: AppContainer`。容器字段随拥有它们的任务添加，不提前创建空 Repository。

- [ ] **Step 1：记录构建基线，再写失败测试。**

运行 `./gradlew :app:testDebugUnitTest :app:assembleDebug`；基线失败先调查，不把项目整体升级作为修复。添加：

```kotlin
class IdentityTest {
    @Test fun differentUsersNeverShareMailKeys() {
        val one = IdentityKey("https://archive.example/api/v1/", "one")
        val two = IdentityKey("https://archive.example/api/v1/", "two")
        assertNotEquals(MailKey(one, "mail-1"), MailKey(two, "mail-1"))
    }
}
```

- [ ] **Step 2：运行 RED。**

`./gradlew :app:testDebugUnitTest --tests '*IdentityTest'`。预期新类型尚未定义导致失败；原有 `AppIdentityTest` 保留。

- [ ] **Step 3：实现基础类型、依赖和应用入口。**

`Identity.kt` 的四种类型严格复制 00；`Application.onCreate()` 创建容器，容器使用 `SupervisorJob() + Dispatchers.IO` 管理应用级工作，不把 Activity 放进单例。清单增加 `INTERNET`、`ACCESS_NETWORK_STATE`、`android:name=".OAMailApplication"` 和 `android:usesCleartextTraffic="false"`；保留 `allowBackup="false"`。

以下为待构建验证的固定版本候选，不是已经通过 Android 兼容性测试的声明。KSP `2.3.15`、SQLCipher `4.21.0` 的存在已通过 Maven metadata 核对；其余候选也必须在本步骤解析并编译验证。优先验证这些版本，不使用 `+` 或快照，不改已有 AGP / Kotlin / BOM。

```toml
[versions]
coroutines = "1.10.2"
okhttp = "4.12.0"
moshi = "1.15.2"
room = "2.8.4"
ksp = "2.3.15"
sqlcipher = "4.21.0"
work = "2.10.1"
mime4j = "0.8.13"
jsoup = "1.21.2"
desugar = "2.1.5"
androidxTest = "1.6.1"
androidxTestExt = "1.2.1"
```

把键合并进现有 `[versions]`，不创建重复 TOML section。添加同名 catalog library / plugin aliases：

| 用途 | 坐标 / 插件 | configuration |
| --- | --- | --- |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-android`、`kotlinx-coroutines-test` | implementation / testImplementation |
| HTTP | `com.squareup.okhttp3:okhttp` | implementation |
| 本地 HTTP / TLS 测试 | `com.squareup.okhttp3:mockwebserver`、`okhttp-tls` | testImplementation；需要设备 fixture 时 androidTestImplementation |
| 流式 JSON | `com.squareup.moshi:moshi` | implementation，不启用反射整对象 raw 解析 |
| 数据库 | `androidx.room:room-runtime`、`room-ktx`、`room-compiler` | implementation / implementation / ksp |
| KSP | `com.google.devtools.ksp` | 根 apply false、app apply；不再应用 Kotlin Android 插件 |
| 加密 SQLite | `net.zetetic:sqlcipher-android` | implementation；使用新 `net.zetetic.database.sqlcipher` API |
| 工作调度 | `androidx.work:work-runtime-ktx`、`work-testing` | implementation / androidTestImplementation |
| MIME | `org.apache.james:apache-mime4j-core`、`apache-mime4j-dom` | implementation；core 用于流式正文，dom 仅使用成熟地址 / 头字段解析器，禁止整信 MessageBuilder |
| HTML | `org.jsoup:jsoup` | implementation |
| API 24 日期兼容 | `com.android.tools:desugar_jdk_libs` | coreLibraryDesugaring |
| ViewModel / Compose 生命周期 | `androidx.lifecycle:lifecycle-viewmodel-compose`、`lifecycle-runtime-compose` | 沿用 lifecycle `2.10.0` |
| 设备测试 | `androidx.test:runner`、`androidx.test:rules`、`androidx.test.ext:junit` | androidTestImplementation |
| Compose 测试 | `androidx.compose.ui:ui-test-junit4`、`ui-test-manifest` | androidTestImplementation / debugImplementation，沿用 BOM |

构建语法：

```kotlin
compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    isCoreLibraryDesugaringEnabled = true
}
dependencyLocking { lockAllConfigurations() }
```

同时给 `androidTestImplementation` 引入同一个 Compose BOM；KSP schema 输出到 `app/schemas`。在 Room 任务首次产生 schema 后纳入版本控制。生成 `app/gradle.lockfile`，验证 native SQLCipher ABI 和 16 KiB page 支持，不用旧库 `android-database-sqlcipher` 代替。

- [ ] **Step 4：验证 GREEN 和运行环境。**

```bash
./gradlew :app:dependencies --write-locks
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
```

依赖不可解析、KSP 与内置 Kotlin 不兼容、API 24 不能加载 native library 均为阶段阻塞。记录报错和最小兼容替代版本后更新目录与锁文件，再重新测试；不默默升级现有平台。设备 smoke test 断言 Application 为 `OAMailApplication`、数据库库可加载（02 添加真实开库），占位页面仍能启动。

- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `build: prepare tested Android client dependencies`；只包含本任务列出的文件与锁文件。

## Task 01.2：规范 URL、限制认证 origin、分类错误

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/connection/ApiBaseUrl.kt`
- Create: `app/src/main/java/moe/flinty/oamail/connection/ApiClientFactory.kt`
- Create: `app/src/main/java/moe/flinty/oamail/connection/TlsIdentity.kt`（先定义私钥与证书链的进程内类型，不在本任务做导入）
- Create: `app/src/main/java/moe/flinty/oamail/core/AppFailure.kt`
- Test: `app/src/test/java/moe/flinty/oamail/connection/ApiBaseUrlTest.kt`
- Test: `app/src/test/java/moe/flinty/oamail/connection/ApiClientFactoryTest.kt`

**Interfaces:**
- Consumes: OkHttp `HttpUrl` / `OkHttpClient`；01.3 提供可选 `TlsIdentity`。
- Produces: `normalizeApiBase(input: String): HttpUrl`；`ApiClientFactory.create(base: HttpUrl, token: () -> String, tls: TlsIdentity?): OkHttpClient`。
- Produces: `AppFailure` sealed interface，分类为 `Network`、`ServerTls`、`ClientTlsUncertain`、`Authentication`、`CapabilityDenied`、`ResourceUnconfirmed`、`Gateway`、`Redirect`、`RateLimited(retryAt: Instant?)`、`Server`、`Limit`、`CorruptContent`、`Storage`、`KeyUnavailable`。异常对象不保存完整 URL / 请求头 / 原始响应正文。

- [ ] **Step 1：写 URL 与跨 origin RED 测试。**

```kotlin
@Test fun retainsProxySubpathAndAddsApiOnce() {
    assertEquals("https://archive.example/oa/api/v1/",
        normalizeApiBase("https://archive.example/oa/").toString())
    assertEquals("https://archive.example/oa/api/v1/",
        normalizeApiBase("https://archive.example/oa/api/v1").toString())
}
@Test fun refusesUnsafeInputs() {
    listOf("http://archive.example", "https://u:p@archive.example",
        "https://archive.example/?q=x", "https://archive.example/#x")
        .forEach { input -> assertThrows(IllegalArgumentException::class.java) {
            normalizeApiBase(input)
        } }
}
```

MockWebServer 使用两个 HTTPS origin：A 返回 Location=B；断言客户端收到 A 的 302、B 零请求、A 只有 `X-API-Key` 没有 Bearer。另测显式传入 B URL 被请求前拒绝、HTTPS→HTTP 被拒绝、重定向至同源也不自动跟随。

- [ ] **Step 2：运行 `./gradlew :app:testDebugUnitTest --tests '*ApiBaseUrlTest' --tests '*ApiClientFactoryTest'`，确认 RED。**

- [ ] **Step 3：实现 URL 与客户端。**

```kotlin
fun normalizeApiBase(input: String): HttpUrl {
    val url = input.trim().toHttpUrl()
    require(url.isHttps && url.username.isEmpty() && url.password.isEmpty())
    require(url.query == null && url.fragment == null)
    val parts = url.encodedPathSegments.toMutableList()
    while (parts.lastOrNull() == "") parts.removeAt(parts.lastIndex)
    if (parts.takeLast(2) != listOf("api", "v1")) parts.addAll(listOf("api", "v1"))
    return url.newBuilder().encodedPath("/" + parts.joinToString("/") + "/").build()
}
```

端点用 `base.newBuilder().addPathSegment("users").addPathSegment("profile")`；查询用 `addQueryParameter("page", "1")`，不能用以 `/` 开头的 resolve 丢失子路径。认证拦截器检查 `scheme/host/port` 与配置 origin 相同后才添加 `X-API-Key`，不从外部传入的 Request 沿用认证头。`followRedirects(false)`、`followSslRedirects(false)`、无 HTTP cache、无 CookieJar、无日志拦截器；设置连接 / 读超时，取消 coroutine 时 cancel Call。mTLS 只进入这个工厂，独立图片客户端不能复制其 builder。

平台默认 TrustManager 与 hostname verifier 保持不变；测试可在测试源集中注入测试 CA，生产构建没有 CA 导入或 debug 信任配置。错误按阶段与状态码分类，网关 HTML 不解析成 OA 权限错误，未知 TLS alert 不武断标为 Token 失败。

- [ ] **Step 4：运行上述测试及全量 unit tests。** 检查错误 `toString()`、日志回调不含 token、路径 query、响应 HTML。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: constrain authenticated requests to the configured HTTPS origin`。

## Task 01.3：P12 导入与 Keystore 凭据保险库

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/connection/Pkcs12Importer.kt`
- Create: `app/src/main/java/moe/flinty/oamail/connection/CredentialVault.kt`
- Modify: `app/src/main/java/moe/flinty/oamail/connection/TlsIdentity.kt`
- Create: `app/src/androidTest/java/moe/flinty/oamail/connection/TestCertificates.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/connection/CredentialVaultTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/connection/Pkcs12ImporterTest.kt`

**Interfaces:**
- Produces: `CertificateOption(alias: String, subject: String, issuer: String, notBefore: Instant, notAfter: Instant)`；`Pkcs12Importer.inspect(input: InputStream, password: CharArray): List<CertificateOption>`；`importSelected(input: InputStream, password: CharArray, alias: String): TlsIdentity`。
- Produces: `TlsIdentity` 只在 connection 包内暴露 private key / chain；不实现包含秘密的 `toString`。
- Produces: `CredentialVault.seal(name: String, plaintext: ByteArray)`、`open(name: String): ByteArray`、`remove(name: String)`，以及被 02 使用的 `loadOrCreateDatabaseSecret(name: String): ByteArray`。name 由应用生成，不能接收用户路径。

- [ ] **Step 1：编写设备 RED 测试与测试证书生成器。**

在 androidTest 用 `HeldCertificate` 生成测试 CA 与 clientAuth leaf，通过 Java `KeyStore.getInstance("PKCS12")` 写内存 PKCS12；生成两个 alias、仅证书、过期 / 未生效、损坏和错误密码用例，不使用仓库外真实文件。

```kotlin
@Test fun encryptedValueRoundTripsWithoutPlaintextAtRest() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val vault = CredentialVault(context)
    val secret = "unit-test-api-key".toByteArray()
    vault.seal("test-credential", secret)
    assertArrayEquals(secret, vault.open("test-credential"))
    val files = context.noBackupFilesDir.walkTopDown().filter { it.isFile }
    assertFalse(files.any { it.readBytes().toString(Charsets.ISO_8859_1)
        .contains("unit-test-api-key") })
}
```

- [ ] **Step 2：执行 `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=moe.flinty.oamail.connection.CredentialVaultTest,moe.flinty.oamail.connection.Pkcs12ImporterTest`，确认目标未实现。**

- [ ] **Step 3：实现标准加密和证书筛选。**

```kotlin
val cipher = Cipher.getInstance("AES/GCM/NoPadding")
cipher.init(Cipher.ENCRYPT_MODE, keystoreKey)
cipher.updateAAD(recordName.toByteArray(Charsets.UTF_8))
val nonce = cipher.iv
val ciphertext = cipher.doFinal(plaintext)
```

使用 Android Keystore `KeyGenParameterSpec` 的 AES/GCM、256 bit、随机 nonce；加密 envelope 包含版本、nonce 长度、nonce、密文和 tag，AAD 绑定记录名称。写 `noBackupFilesDir/secure` 下的 `AtomicFile`；未完成替换恢复旧版本。数据库 passphrase 是 `SecureRandom` 生成 32 字节，只保存 wrapped copy。解密失败显式返回 `KeyUnavailable`，不能生成新 key 并当空连接继续。

P12 输入上限 16 MB，密码以 `CharArray` 接收，在 finally 清零，不写 SavedState / 日志。枚举所有 PrivateKeyEntry，证书与私钥配对并确认链可用于 KeyManager；检查 leaf 有效期和 clientAuth EKU（存在 EKU 时必须含 clientAuth 或 anyExtendedKeyUsage），检查链证书有效期、链关系，允许链不携带根；不把链当服务器信任锚。多个条目必须显式选 alias，零私钥返回单独错误。导入资料转为受 vault 保护的私钥编码与证书链；原文件不再依赖、不自动删除。将选定身份加载到仅含一个私钥 entry 的内存 KeyStore，初始化 KeyManagerFactory，服务端 TrustManager 仍来自系统。

- [ ] **Step 4：运行设备测试，增加 tag 篡改、记录名置换、密钥删除后不可解密测试。** JVM TLS 集成测试需证明没有客户端证书握手失败、正确身份成功、错误服务端 CA 仍失败；不得仅验证 key 能被读出。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: protect imported client identities and API credentials`。

## Task 01.4：分层连接验证与能力报告

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/connection/ConnectionVerifier.kt`
- Create: `app/src/main/java/moe/flinty/oamail/connection/ConnectionModels.kt`
- Test: `app/src/test/java/moe/flinty/oamail/connection/ConnectionVerifierTest.kt`

**Interfaces:**
- Consumes: 01.2 客户端与 URL；01.3 身份。
- Produces: `Capability { AVAILABLE, DENIED, UNVERIFIED }`；`ConnectionCapabilities(sources: Capability, archive: Capability, search: Capability)`；`VerifiedConnection`（internal 构造，含草稿 revision、identity、capabilities、baseline 候选及来源）。
- Produces: `ConnectionVerifier.verify(draft: ConnectionDraft): VerifiedConnection`；`ConnectionDraft` 是普通 class，不自动生成包含秘密的 data-class toString。UI 只接触 draft handle、证书摘要、脱敏状态与输入方法。

- [ ] **Step 1：写 fixture 路由与断言。** MockWebServer profile 返回顶层 `{"id":"u1"}`、sources 返回 `[{"id":"source-1","name":"Inbox"}]`、列表返回 `{"items":[],"total":0,"page":1,"limit":1}`，search 返回 hits envelope。

```kotlin
@Test fun profileAloneDoesNotProveArchiveRead() = runTest {
    val result = verifier.verify(draft)
    assertEquals(Capability.AVAILABLE, result.capabilities.sources)
    assertEquals(Capability.UNVERIFIED, result.capabilities.archive)
    assertTrue(recordedSearchUrl.queryParameter("dateTo") != null)
    assertEquals("u1", result.identity.userId)
}
```

测试类 setup 创建 verifier、draft 和 HTTPS 测试客户端；dispatcher 记录搜索 URL，测试数据全部内存生成。补充 profile 200 / sources 403、archive 列表 403、search 403、HTML 403、错误 Token 401、空归档、detail 404、同次 profile 有 / 无 Date。

- [ ] **Step 2：运行 `./gradlew :app:testDebugUnitTest --tests '*ConnectionVerifierTest'`，确认 RED。**

- [ ] **Step 3：按顺序实现探测。**

```kotlin
fun probeSearch(base: HttpUrl, todayUtc: LocalDate): Request {
    return Request.Builder().url(base.newBuilder().addPathSegment("search")
        .addQueryParameter("dateTo", todayUtc.toString())
        .addQueryParameter("page", "1").addQueryParameter("limit", "1")
        .build()).get().build()
}
```

先让 profile 请求完成 DNS → 服务端 TLS → 可选客户端 TLS → HTTP；保留准确失败阶段，没有独立“ping 成功即 TLS 成功”的推断。profile 读顶层 id；sources 为裸数组；选有记录的来源 `page=1&limit=1` 探测单条详情，受 32 MB 解压体预算约束，使用 JsonReader 流式 skip raw，不构建 Buffer 数组。不存在记录时 archive=`UNVERIFIED`，不伪称逐条读取通过；明确 archive 403 或 sources 403 不允许新连接作为完整浏览配置提交。search 403 是降级能力，可保留来源浏览；网络导致搜索未测为 UNVERIFIED，后续请求仍处理失败。

同次 profile HTTPS 响应的有效 RFC 1123 Date 是基线候选；解析失败或缺失使用注入的 UTC `Clock`，标记 `deviceClockFallback=true`，交给 UI 提示。测试步骤的 READ / SEARCH 审计告知在 UI 按钮之前展示，不能把探测结果当本地已读。

- [ ] **Step 4：运行上述矩阵及 01.2 回归。** 断言无空搜索、无大整数数组常驻内存、所有 response 都关闭、取消测试保留原连接。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: distinguish identity and archive capabilities during connection tests`。

## Task 01.5：原子配置替换、基线和身份生命周期

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/connection/ConnectionRepository.kt`
- Create: `app/src/main/java/moe/flinty/oamail/connection/SessionRuntime.kt`
- Create: `app/src/main/java/moe/flinty/oamail/connection/IdentityLifecycle.kt`
- Modify: `app/src/main/java/moe/flinty/oamail/core/AppContainer.kt`
- Test: `app/src/test/java/moe/flinty/oamail/connection/ConnectionRepositoryTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/connection/ConnectionRecoveryTest.kt`

**Interfaces:**
- Produces: `SavedConnection(identity: IdentityKey, baseline: Instant, deviceClockFallback: Boolean, credentialRecord: String, certificateRecord: String?)`，该记录自身也加密。
- Produces: `SessionRuntime.current: StateFlow<SessionStamp?>`、`requireCurrent(stamp: SessionStamp)`、`suspend barrier(block: suspend () -> T): T`（实现为泛型方法）。
- Produces: `IdentityLifecycle.suspend stopAndPurge(identity: IdentityKey)`；02 注册数据清除，05 注册调度取消；01 内注册 OkHttp / scope 关闭。生产容器必须列出全部参与者，不能依赖运行时“自动发现”。
- Produces: `ConnectionRepository.test(draftId: String): VerifiedConnection`、`commit(verified: VerifiedConnection, confirmIdentityChange: Boolean): SavedConnection`、`remove(confirm: Boolean)`、`restore(): SavedConnection?`。

- [ ] **Step 1：写同身份轮换与旧结果竞争测试。**

```kotlin
@Test fun oldEpochCannotCommitAfterCredentialRotation() = runTest {
    val identity = IdentityKey("https://archive.example/api/v1/", "u1")
    val runtime = SessionRuntime()
    val old = runtime.activate(identity)
    runtime.activate(identity)
    assertThrows(StaleSessionException::class.java) { runtime.requireCurrent(old) }
}
```

`activate(identity): SessionStamp` 与 `StaleSessionException` 在本任务同时实现；repository 测试用 fake lifecycle 记录 cancel → purge → publish 顺序。测试已验证草稿修改后不能提交、未确认身份变更不执行任何删除、同身份换 Token / 证书保持 baseline、进程退出后只见完整旧或新连接。

- [ ] **Step 2：运行 `./gradlew :app:testDebugUnitTest --tests '*ConnectionRepositoryTest'`，确认 RED。**

- [ ] **Step 3：实现身份锁与两阶段持久替换。**

```kotlin
fun requireCurrent(stamp: SessionStamp) {
    if (current.value != stamp) throw StaleSessionException()
}
```

基线只在首次提交新身份时取 verified 候选；同身份复用旧值，即使再次请求得到更新 Date。保存新 sealed credentials 到新记录，写 replacement journal（旧身份、新身份、阶段、不含明文秘密）。同身份：屏障内取消旧网络 / task scope、切换新 sealed pointer、递增 epoch、发布；缓存与用户状态不删。异身份：先确认，屏障内使旧身份不可用、持久化切换意图、取消全部参与者并完成旧数据清理，之后发布新连接及新基线；新身份永远不能看到旧空间。

崩溃恢复：未开始 purge 的 staging 可丢弃并保留旧连接；purge 已开始则启动时继续清理，完成后才发布新连接，绝不回退到已部分清理的可用旧会话。remove 使用同一 journal，先停止任务再清凭据、用户库与缓存；失败保持“移除未完成”而非成功。02 / 05 的 lifecycle 参与者必须在 restore 之前挂入容器。无网 restore 不调用 profile。密钥失效要求 UI 确认重置，不能静默生成空库。

- [ ] **Step 4：运行 unit 与 ConnectionRecoveryTest。** 在 journal 写入、凭据 pointer 切换、purge 开始和完成处注入进程重启；检查不存在跨身份可见内容、孤立 secret 记录能安全回收。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: persist connection identity and replace sessions atomically`。

## 阶段出口

01 的目标是可调用且通过测试的连接域，不是已经完成的向导 UI。完成时运行 `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 及本计划设备测试；记录依赖兼容性、TLS 测试和未完成的设备门禁，再进入 02。
