# Compose 完整交互 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将已实现的安全数据能力整合为两项导航、两行紧凑列表和 Android 系统设置风格的原生邮件阅读体验。

**Architecture:** 页面 + ViewModel 只通过领域 Repository 收发状态与操作；应用级容器创建依赖，StateFlow 驱动 Compose。正文单独嵌入 SafeBodyWebView，其他界面全部原生；不以 WebView 草图作为实现。

**Tech Stack:** 现有 MaterialExpressiveTheme、Compose、Lifecycle ViewModel / collectAsStateWithLifecycle、SavedStateHandle、Activity Result API、Compose UI tests。

**Spec:** [设计 §3、§5、§9.3、§13–14](../specs/2026-12-08-oa-mail-android-client-design.md)；视觉参考 `.superpowers/brainstorm/5816-1796701859/content/mail-layout-v4.html`，仅参考结构，不启动旧预览服务、不复制其中简化状态逻辑。前置 [05](2026-12-08-05-prefetch.md)；继承 [00](2026-12-08-00-oa-mail-execution-order.md)；下一步07。

## Global Constraints

- “连接建立后只有两个底部导航项：**邮件、设置**。”
- “每封邮件最多两行文字”。
- “第一行：发件人在左，时间在右。”
- “第二行：主题在左，附件图标在时间下方、靠右，与主题同一行。”
- “实际布局保障至少 48 dp 的触控目标，随系统字体放大增高，不压缩字体、不裁切文字基线。”
- “密度切换仅放在‘设置 → 外观与阅读 → 阅读密度’，不占首页空间。”
- “设置搜索只搜索本地设置名称与说明，不发送邮件内容或敏感配置。”
- 不增加独立离线导航、缓存数量条、逐封离线标签、回复 / 发送 / 删除按钮或全库未读总数。

---

## Task 06.1：应用壳、连接向导与身份错误恢复

**Files:**
- Modify: `app/src/main/java/moe/flinty/oamail/MainActivity.kt:20-55`
- Create: `app/src/main/java/moe/flinty/oamail/ui/OAMailApp.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/AppDependencies.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/AppNavigation.kt`
- Create: `app/src/androidTest/java/moe/flinty/oamail/ui/TestAppDependencies.kt`
- Modify: `app/src/main/java/moe/flinty/oamail/core/AppContainer.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/connection/ConnectionScreen.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/connection/ConnectionViewModel.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/connection/CertificateImportScreen.kt`
- Modify: `app/src/main/res/values/strings.xml`
- Test: `app/src/androidTest/java/moe/flinty/oamail/ui/ConnectionFlowTest.kt`

**Interfaces:**
- Consumes: ConnectionRepository、SettingsRepository、PrefetchScheduler，页面只拿脱敏display state。
- Produces: `RootTab { MAIL, SETTINGS }`；`AppRoute` sealed interface：`Root(tab)`、`MailDetail(key)`、`SettingPage(category)`、`ConnectionEditor`、`CertificateImport`。
- Produces: `AppNavigationState(rootTab, childStack)`，由 `rememberSaveable` / SavedStateHandle 保存仅非敏感 ID；list ViewModel 不随tab切换销毁。
- Produces: `ConnectionUiState(address, tokenPresent, certificateSummary, testStages, canCommit, error, requiresIdentityConfirmation)`；token / password / key绝不放SavedState或持久化UI state。

- [ ] **Step 1：写 Compose RED。** `ConnectionFlowTest` 使用可注入的fake AppContainer接口，在setContent中提供无连接 / 已保存连接两种场景。

```kotlin
@Test fun connectedShellHasOnlyTwoRootDestinations() {
    rule.setContent { OAMailApp(dependencies = connectedFakeDependencies()) }
    rule.onNodeWithText("邮件", useUnmergedTree = true).assertExists()
    rule.onNodeWithText("设置", useUnmergedTree = true).assertExists()
    rule.onNodeWithText("离线", useUnmergedTree = true).assertDoesNotExist()
}
```

本任务创建 `ui/TestAppDependencies.kt` 到 androidTest，定义 `connectedFakeDependencies()` / `disconnectedFakeDependencies()`，实现01–05已定义接口并使用内存虚构状态；生产只用AppContainer适配，不能在release中包含“演示数据模式”。

- [ ] **Step 2：运行 `ConnectionFlowTest`，确认旧占位页面不满足测试。**

- [ ] **Step 3：实现应用壳与向导。**

```kotlin
setContent {
    val settings by settingsRepository.observe().collectAsStateWithLifecycle(initialValue = initialSettings)
    val dark = when (settings.appearance.theme) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    OAMailTheme(darkTheme = dark, dynamicColor = settings.appearance.dynamicColor) {
        OAMailApp(dependencies = dependencies)
    }
}
```

`initialSettings` 从已恢复用户状态获取；连接未建立时用Appearance默认，不为了渲染主屏发profile。MainActivity不直接处理Token/TLS。应用状态分Restoring、NeedsConnection、Connected、KeyUnavailable、IdentityTransition，恢复完成前不闪旧身份内容。两底部项使用Material3 NavigationBar / NavigationBarItem，detail及settings二级页面用轻量原生back stack；不为两个tab新增导航框架依赖。

向导：HTTPS地址、遮罩Token、可选mTLS开关、导入证书、连接测试、提交。输入秘密仅在表单短生命周期中暂存，提交输入给repository草稿后立即清空；不进入ViewModel长期StateFlow或saved-state。显式查看Token最长30秒，失焦 / 后台 / 离开页面立即遮罩，不自动复制，password输入同理。P12用ActivityResultContracts.OpenDocument选文件，不要求长期URI授权；本次读取≤16MB。密码错误、无私钥、无效期、多alias选择分别呈现，保留旧配置。证书摘要显示主体、签发者、起止有效期，mTLS开关只改草稿。

测试按钮前提示可能产生READ/SEARCH审计；结果分TLS、身份、来源、逐条阅读、搜索，空归档显示“尚无可验证邮件”，search denied降级但不阻断可浏览连接。更换同身份直接保留状态；异身份提交前明确列出旧缓存 / 已读 / 图片许可将清除，用户取消不删数据。移除连接独立二次确认。KeyUnavailable页面只在确认后重置，不伪装首次安装。

- [ ] **Step 4：GREEN与设备使用。** 断网启动已有连接直接进入缓存；错误Token、网关403、搜索403、无邮件、证书错误分别看文案；旋转屏幕后敏感输入不恢复；同身份与异身份确认流程实测。计划阶段不声称这些测试已经完成。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: add native connection setup and a two-tab app shell`。

## Task 06.2：两行紧凑列表、分页、右滑与版本撤销

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/ui/mail/MailListScreen.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/mail/MailRow.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/mail/MailListViewModel.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/mail/MarkReadGesture.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/ui/MailListTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/ui/MarkReadGestureTest.kt`

**Interfaces:**
- Consumes: MailRepository、ReadStateStore、SettingsRepository、PrefetchScheduler。
- Produces: `MailRowUi(mail: MailSummary, read: ReadStatus, preview: String?)`；`MailRow(item, density, onOpen, onMarkRead)`。
- Produces: `MailListUiState(items, loading, partialSources, error, offline, query)`；`MailListViewModel.refresh()`、`loadNext()`、`markRead(key)`、`undo(token)`；Snackbar事件携带真正UndoReadToken，不只mailId。

- [ ] **Step 1：写布局与手势RED。**

```kotlin
@Test fun compactModeHasNoPreviewAndSupportsAccessibleMarkRead() {
    rule.setContent { MailRow(item = unreadTestRow(), density = ReadingDensity.COMPACT,
        onOpen = {}, onMarkRead = {}) }
    rule.onNodeWithTag("mail-preview").assertDoesNotExist()
    rule.onNodeWithTag("mail-row").assertHeightIsAtLeast(48.dp)
    rule.onNodeWithTag("mail-attachment").assertExists()
    rule.onNodeWithTag("mail-row").assert(
        SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
}
```

`unreadTestRow()` 在本测试文件定义完整MailSummary、ReadStatus.UNREAD与“正文摘要”。补充 performTouchInput：右滑足阈值、短拖、垂直滚动、cancel、点击、左滑、已读邮件右滑；fake recorder分别统计open和mark次数。

- [ ] **Step 2：运行 `MailListTest` / `MarkReadGestureTest`，确认RED。**

- [ ] **Step 3：实现两行布局和一次性提交。**

```kotlin
Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp)) {
    Column(Modifier.weight(1f)) {
        Text(sender, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontWeight = if (unread) FontWeight.Bold else FontWeight.Normal)
        Text(subject, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontWeight = if (unread) FontWeight.Bold else FontWeight.Normal)
    }
    Column(horizontalAlignment = Alignment.End) {
        Text(timeLabel, maxLines = 1)
        if (hasAttachment) Icon(attachmentIcon, contentDescription = "有附件")
    }
}
```

以上为排布骨架，实际实现用两行共享baseline或明确相同文本lineHeight，让附件在时间下方、与主题同行；UNKNOWN不显示“无附件”，其semantics描述“附件信息尚未确认”。未读圆点不另占行。紧凑普通字号目标约56dp量级，**不把草图54 CSS px机械翻成54dp**；使用最小高度而非固定高度，fontScale2.0时自然增长不裁文字。舒适模式同信息顺序，额外摘要与间距，仅设置页切换。

LazyColumn key=mailId，列表窗口 / 过滤条件与LazyListState存入screen状态；detail返回保留位置，刷新失败保留当前内容。paging尾部indicator不吞来源部分失败文案。断网仅轻量提示“正在显示本机缓存”，不为每行增加离线badge。

手势用水平方向锁、触摸slop和行宽阈值（例如35%）判定，物理向右为正；只有onDragEnd且超过阈值才调用markSwipe，cancel和短距离回弹。纵向drag不consume；提交后行回位而非删除。手势提交设置本次pointer sequence已处理，阻止同一手势触发onOpen；TalkBack custom action“标记已读”走相同store，READ/UNKNOWN不提供未读提交动作。Snackbar撤销持有版本token，后来的阅读触发版本变化则旧undo不改状态并提示操作已过期；不能把状态强改UNREAD。

手动刷新先更新当前列表，再调用Scheduler.trigger(MANUAL_REFRESH)，后者自行检查网络；清理操作不能借由列表observer自动触发预取。进入app一次触发APP_START，不因每次重组 / 返回tab重触发。

- [ ] **Step 4：GREEN与真实手势。** 在可见模拟器/设备实际右滑、撤销、垂直滚动、系统返回；fontScale1.0/1.3/2.0与TalkBack测试。结构检查或静态截图不能代替指针手势验证。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: build compact mail browsing with safe mark-read gestures`。

## Task 06.3：来源 / 邮箱筛选与诚实的搜索范围

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/ui/mail/MailSearchScreen.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/mail/MailSearchViewModel.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/mail/MailFilterSheet.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/ui/MailSearchTest.kt`

**Interfaces:**
- Consumes: SearchRepository、SearchQuery、ConnectionCapabilities、ListQuery；复用MailRow。
- Produces: `SearchUiState(query, scope, results, suggestions, loading, error)`；`search()`显式提交；`updateSuggestions(text)`防抖300ms且取消旧查询，不发邮件内容给设置搜索。

- [ ] **Step 1：写搜索空态RED。**

```kotlin
@Test fun emptyKeywordAndSortOnlyDoesNotCallNetwork() {
    val recorder = SearchRecorder()
    rule.setContent { MailSearchScreen(viewModel = testSearchViewModel(recorder)) }
    rule.onNodeWithText("搜索").performClick()
    rule.onNodeWithText("请输入关键词或选择筛选条件").assertExists()
    assertEquals(0, recorder.searchCalls)
}
```

本任务在androidTest定义 `SearchRecorder`（searchCalls递增、可指定SearchResult / error）和testSearchViewModel，构造production ViewModel并注入fake SearchRepository；禁止UI测试靠真实服务器。

- [ ] **Step 2：运行 `MailSearchTest`，确认RED。**

- [ ] **Step 3：实现表单与scope展示。**

```kotlin
val scopeLabel = when (state.scope) {
    SearchScope.ONLINE -> "搜索服务器归档"
    SearchScope.LOCAL_CACHE -> "仅搜索本机缓存"
}
```

来源选择、可手输完整邮箱、发件人、UTC起止日期、附件有/无、日期升/降或相关性，按03真实字段序列化。邮箱建议写“建议”，不伪装全量目录；search不可用时来源浏览仍可用，在线邮箱筛选和其他搜索能力明确禁用或说明权限，不把本地筛选当在线全库结果。

关键词为空但有有效日期/来源允许执行；只有sort则不执行。DatePicker显示“按UTC日期筛选”，将选中年月日保留为LocalDate，不跟系统时区漂移。结果缺archivedAt等显示UNKNOWN已读状态，不触发逐条detail下载。搜索result body只用于有界摘要/本地文本，不当HTML插入UI；服务端_formatted不直接信任为标记文本。

在线失败保留已有在线结果和错误，提供显式“搜索本机缓存”；切换后始终显示scopeLabel，无网络恢复也不悄悄把本地结果改称完整服务端结果。“仅看已缓存”独立筛选，清缓存后本地空态不说归档为空。

- [ ] **Step 4：GREEN。** 测UTC时区跨日、缺搜索权限、手工邮箱不在建议内、中文本地查询、空归档与权限空态不同、在线失败不清列表、搜索返回detail再返回保留状态。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: expose scoped mail search and truthful filter capabilities`。

## Task 06.4：原生邮件头、受控正文、图片许可和附件交互

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/ui/reader/MailDetailScreen.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/reader/MailDetailViewModel.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/reader/ImageConsentDialog.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/reader/AttachmentRow.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/ui/MailDetailTest.kt`

**Interfaces:**
- Consumes: BodyRepository、ReadingSession、ExternalImagePolicy / ImagePermissionStore、AttachmentRepository / Exporter / ShareLeaseStore。
- Produces: `DetailUiState { Loading, MetadataOnlyOffline, Ready, Failed }`（sealed interface，各状态保存必要脱敏数据）；ViewModel `open(key)`、`bodyPresented(sessionId)`、`allowImagesOnce()`、`allowSenderConfirmed(address)`、`downloadAttachment(ref)`。

- [ ] **Step 1：写离线未缓存RED。**

```kotlin
@Test fun metadataOnlyOfflineDoesNotCountAsReading() {
    val dependencies = detailTestDependencies(bodyCached = false, online = false)
    rule.setContent { MailDetailScreen(viewModel = dependencies.viewModel) }
    rule.onNodeWithText("此邮件正文尚未缓存").assertExists()
    assertEquals(0, dependencies.markOpenedCalls)
    rule.onNodeWithText("回复").assertDoesNotExist()
    rule.onNodeWithText("删除").assertDoesNotExist()
}
```

本任务实现 `detailTestDependencies` fake（字段viewModel、markOpenedCalls），并能切换HTML READY、纯文本READY、解析失败、单发件人、多个From、附件巨大。

- [ ] **Step 2：运行 `MailDetailTest`，确认RED。**

- [ ] **Step 3：连接阅读会话与原生部件。**

```kotlin
DisposableEffect(session.id) {
    onDispose { session.detachRenderer() }
}
```

Compose头显示发件人、主题、时间和可展开To/Cc/Bcc，只用ParsedBody.headers，未明确提供则不猜。HTML用AndroidView嵌SafeBodyWebView；plainText用原生Text / SelectionContainer，有界且首次可见布局才发bodyPresented。Loading或解析失败不提前markOpened；外部图片成功与否不影响已读。

顶部或正文前提供轻量“已阻止外部图片”及“本次显示”“始终允许此发件人”。持久确认对话框展示完整地址并说明IP、打开时间、阅读行为和From可伪造；非唯一From仅提供本次显示。HTTP图片保持阻止并解释只允许HTTPS。离开detail销毁一次许可与请求；撤销设置会实时改变当前详情。

附件行显示名称、类型、大小（未知写未知）、下载/打开状态；04定义的Alternatives组只显示一个分组行，展开后明确列出远端/嵌入来源，先选择实际Remote或Embedded再操作，不静默丢弃歧义部件。打开仅经Provider grant，保存使用CreateDocument返回Uri，用户确认明文边界后执行。超整个缓存容量不开始注定失败下载，展示“增大缓存上限”或“保存到文件”；内嵌附件清理限制在操作时说明。无查看器不作为下载失败，提供保存。下载EML标注“归档EML可能不含独立附件”，不写“原始完整邮件”。

detail返回不改变list过滤/位置；旋转时BodyHandle与session由ViewModel拥有，WebView实例重建，重新绑定可见回调但ReadingSession只记录一次；ViewModel真正清除时close，不能在每个重组重复下载。

- [ ] **Step 4：GREEN和设备阅读。** 用真实AndroidWebView打开HTML、纯文本、CID；点击普通链接确认外部浏览器且不带认证；图片确认/撤销、附件打开/保存/取消均实际交互，监控测试服务器请求和logcat脱敏。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: connect safe reading and attachment actions to native detail UI`。

## Task 06.5：Android风格设置、清理确认与可访问性

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/ui/settings/SettingsScreen.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/settings/SettingsViewModel.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/settings/SettingsCatalog.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/settings/StorageSettingsScreen.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/settings/PrefetchSettingsScreen.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/settings/AppearanceSettingsScreen.kt`
- Create: `app/src/main/java/moe/flinty/oamail/ui/settings/ImagePermissionsScreen.kt`
- Create: `app/src/main/res/drawable/` 中五个分类vector资源 `ic_connection.xml`、`ic_certificate.xml`、`ic_storage.xml`、`ic_prefetch.xml`、`ic_appearance.xml`
- Modify: `app/src/main/res/values/strings.xml`
- Test: `app/src/androidTest/java/moe/flinty/oamail/ui/SettingsFlowTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/ui/AccessibilityTest.kt`

**Interfaces:**
- Produces: `SettingCategory { CONNECTION, CERTIFICATE, STORAGE, PREFETCH, APPEARANCE }`；`SettingEntry(category, titleRes, descriptionRes, destination)`；`SettingsCatalog.search(query, localizedStrings): List<SettingEntry>`。
- Consumes: SettingsRepository、CacheMaintenance、ConnectionRepository、ImagePermissionStore、PrefetchResult。view state只含必要展示数据，不含token/passphrase。

- [ ] **Step 1：写设置RED。**

```kotlin
@Test fun densityIsChangedOnlyInAppearanceSettings() {
    rule.setContent { OAMailApp(dependencies = connectedFakeDependencies()) }
    rule.onNodeWithText("阅读密度").assertDoesNotExist()
    rule.onNodeWithText("设置").performClick()
    rule.onNodeWithText("外观与阅读").performClick()
    rule.onNodeWithText("阅读密度").performClick()
    rule.onNodeWithText("舒适").performClick()
    rule.onNodeWithText("舒适").assertExists()
}
```

补清理全部确认后已读 / 许可仍保留、减额先展示预计清理字节、pin阻止降额不报成功、数字0/负数/小数/溢出、间隔14、单封>80%预算、撤销sender permission、设置搜索零网络请求。

- [ ] **Step 2：运行 `SettingsFlowTest` / `AccessibilityTest`，确认RED。**

- [ ] **Step 3：实现设置分类与操作。**

```kotlin
val categories = listOf(
    SettingCategory.CONNECTION, SettingCategory.CERTIFICATE,
    SettingCategory.STORAGE, SettingCategory.PREFETCH, SettingCategory.APPEARANCE
)
```

首页大胶囊搜索、彩色圆形分类图标、大圆角分组、紧凑分隔；每组只摘要与入口，具体参数在二级页，不把缓存图表做首页。颜色来自现有MaterialTheme色彩角色，保留动态色/浅深色，不硬编码橄榄色。分类图标用本地vector，装饰图标无重复contentDescription，行整体至少48dp并有清楚label。

服务器连接复用06.1编辑器；证书页可看主体/签发者/有效期与更换，不直接读私钥；存储显示database/content/temporary实际占用和总上限，注明1 MB=1,048,576字节，持久用户状态另说明不计入。清理附件说明嵌入MIME不能单独回收；清全部说明保留连接/已读/图片许可，动作期间禁用重复提交，完成不立即补预取。减额先preview再confirm，STALE_PREVIEW重算并再次确认，其他失败保留旧值。

预取页全部默认值可调，正整数输入和05校验相同；仅Wi-Fi项说明排除计费Wi-Fi，关闭后可用移动数据；间隔说明Android可能延后；展示最近成功、暂停原因、完成/跳过/失败计数以及预取会产生服务器READ审计、不代表实际阅读，原MIME可能携带附件字节。

外观页主题System/Light/Dark、动态取色、密度Compact/Comfortable、图片许可管理。名单展示完整精确地址，逐项撤销时终止在途图片请求；没有域级总开关。设置搜索只对固定名称和说明做本地匹配，不索引实例Token、邮件正文、私钥或完整凭据。

所有错误使用01分类映射，404不能直接写“撤权”；5xx保留界面、可重试；KeyUnavailable明确数据不可恢复并确认重置；认证失效提示连接设置而不封死离线缓存。控件semantics包含unknown read、unknown attachment，TalkBack提供右滑等价动作；大字号下设置行自动增高，dialog按钮不横向溢出，系统返回与水平标记不冲突。

- [ ] **Step 4：GREEN与可见设备验收。** 每分类黄金路径与取消/失败路径实际使用；fontScale2.0、窄屏、动态色开关、浅深色、TalkBack、返回手势，检查无裁切/额外第三行/常驻缓存标签。不能只跑类型检查或静态结构检查。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: add Android-style settings and accessible reading controls`。

## 阶段出口

执行 `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:connectedDebugAndroidTest`，然后实际安装使用06全部黄金路径与边界。记录尚未实测设备场景，不宣称完成；07提供跨域故障注入与最终验收，不替代每个页面自己的测试。
