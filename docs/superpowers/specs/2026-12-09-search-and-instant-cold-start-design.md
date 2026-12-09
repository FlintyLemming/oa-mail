# OA Mail 搜索框改造与冷启动缓存优先同步设计

日期：2026-12-09  
基线：基于当前工作区（包含 `MailListScreen.kt` 可折叠头部 `MailListHeaderScrollState` 与 `MailFilterSheet` 的现有改动）演进。

---

## 1. 背景与目标（Intent & Why）

当前 OA Mail Android 客户端在日常打开与查邮件两个高频路径上存在明显体验瓶颈：

1. **搜索框形同虚设**：首页顶部的「搜索邮件」是一个不可输入的伪按钮，点击直接跳转包含 8 个表单区块的全页 `MailSearchScreen` 且不自动聚焦键盘；右侧按钮仅用于狭窄的来源/邮箱筛选。用户无法直接点搜索框按默认参数快搜，高级搜索入口位置也不直觉。
2. **冷启动缓慢且存在两个等待页面**：
   - **等待页 1（`正在打开本机保存的连接…`）**：实际零网络请求，但被 `CacheRecovery.reconcile()` 全量逐文件 Keystore IPC + 100% AES-GCM 字节解密校验、多次全盘递归扫描、以及主线程 `WorkManager` 初始化阻塞。
   - **等待页 2（邮件列表居中转圈）**：`MailListViewModel` 初始化时不读本地缓存，直接空列表等待所有来源的远端 API 串行返回；且遇到非纯断网错误（5xx / 401 / TLS / 429）时不会降级展示本地缓存。

### 目标（Goals）
- **冷启动直达缓存**：已保存连接的冷启动尽快跳过阻塞维护，直接进入邮件列表展示本机已缓存列表数据（含 `READY` 与 `METADATA_ONLY`），仅在本地完全无缓存（首次连接）时展示初始列表加载态。
- **右上角 Google Photos 风格同步状态图标**：在 `OA Mail` / `全部邮件` 标题块右侧提供常驻、克制的同步状态图标，承载冷启动拉取动画、已同步反馈与离线/异常状态；列表上方不再插入错误或离线横幅；点击图标展开紧凑的「同步状态」BottomSheet（状态说明、上次同步时间、手动重试 / 401 重新认证），并在网络恢复时自动静默重试。
- **首页原位快捷搜索 + 旁侧高级搜索按钮**：将首页搜索框升级为真正可输入的胶囊 `OutlinedTextField`，支持直接输入关键词按默认参数（`keywords`，按时间倒序）显式提交并在列表原位展示结果；搜索框右侧 `52dp` 按钮改为「高级搜索」，一键进入完整条件搜索页并带入当前输入关键词。
- **保持安全与规范边界**：不破坏加密存储 fail-closed 完整性、不向服务端发送边打字边搜请求（避免刷审计日志）、不将敏感搜索词写入 Android `SavedState`、本地搜索结果始终显式标注「仅搜索本机缓存」。

### 非目标（Non-Goals）
- 不修改 SQLCipher 数据库密钥派生格式（避免破坏已有用户加密库迁移；密钥缓存与消除启动阻塞校验已能解决主要耗时）。
- 不新增独立「离线」底部 Tab、不在列表行增加逐行离线角标、不在首页常驻缓存计数仪表盘（遵循既有主设计规范 §3.1、§11.3）。
- 不更改 OpenArchiver 服务端 API 协议或认证方式（仍为静态 `X-API-Key` + 可选 mTLS）。

### 反目标（Anti-Goals）
- 不能在任何同步失败场景（断网、5xx、401、TLS、429、网关错误）下清空已经展示的本机缓存列表。
- 不能静默返回本地搜索结果却显示为在线搜索结果。
- 不能把两个 `52dp` 外部按钮并排放到搜索框右侧导致 2.0x 大字体下搜索框宽度被压碎或控件重叠。
- 不能绕过读取时的 AES-GCM 帧认证或留下未清理的临时/暂存文件破坏 fail-closed 语义。

---

## 2. 方案比选（Approaches）

### 2.1 问题 2：冷启动缓存优先 + 离线/失败反馈方式
- **方案 A（已选定 · Google Photos 克制风）**：冷启动立刻展示缓存，右上角常驻 `48dp` 同步状态图标承载同步动画、成功短暂对勾收敛及离线/异常着色徽章；列表顶部不插横幅；点击图标打开紧凑「同步状态」BottomSheet（含上次同步时间、脱敏错误原因、立即同步 / 去重新认证）；接入网络连通性监听自动重连。
  - *权衡*：首页干净无抖动、符合既有“避免常驻横幅与视觉噪音”的 Pixel Expressive 极简风格；代价是异常态图标必须具备足够色彩与形状辨识度，让用户一眼能察觉并知道可点击。
- **方案 B（图标 + 顶部轻提示条 / Snackbar）**：在右上角图标切换的同时，首次失败时在列表顶部展示可关闭状态条或弹出 Snackbar。
  - *权衡*：提示更强，但冷启动无网时会带来额外布局跳动或遮挡内容，且与用户偏好的 Google Photos 右上角轻量状态体验相悖，故放弃。

### 2.2 问题 1：搜索框与高级搜索按钮排布
- **方案 1（已选定 · 原位可输入搜索框 + 右侧单按钮给「高级搜索」）**：首页搜索框改为真实可输入胶囊 `OutlinedTextField`，直接按默认参数 `keywords` 在当前列表原位展示结果；右侧唯一的 `52dp` 图标按钮改为「高级搜索」（点击带入当前关键词进入 `MailSearchScreen`）。原有首页「来源/邮箱筛选」保留在可点击标题（`全部邮件 ▾`）上（提案项，见 §6）。
  - *权衡*：交互直觉最直接、满足 2.0x 字体无障碍宽度约束，且完全贴合“搜索框默认参数快搜 + 高级搜索按钮放旁边”的诉求。
- **方案 2（原位输入 + 搜索框内嵌高级搜索图标 + 右侧保留筛选按钮）**：把高级搜索图标放进搜索框尾部的 `trailingIcon`，框外右侧继续留给来源筛选。
  - *权衡*：输入文字时框内同时出现 `✕` 清空与高级搜索图标会挤占输入空间，在 2.0x 字体与窄屏下体验差，故放弃。

---

## 3. 架构与详细设计

### 3.1 问题 2-A：冷启动性能优化（消除等待页 1 与等待页 2）

#### 3.1.1 缩短启动阶段 `AppState.Restoring -> Connected`（等待页 1）
保留 `AppState.Restoring` 作为安全恢复门禁，但把所有非首屏必需的重 I/O 移出阻塞路径：

1. **进程内密钥与 KEK 缓存（`CredentialVault` & `EncryptedObjectStore`）**：
   - 在 `CredentialVault` 中缓存已加载的 AndroidKeyStore `SecretKey` 引用（避免每次 `open()` 都调用 `KeyStore.getInstance("AndroidKeyStore").load(null)` 触发 Binder IPC），并在 key 轮换/重置或 `KeyPermanentlyInvalidatedException` 时失效重取。
   - 在 `EncryptedObjectStore`（或会话级 `IdentityStorage`）中缓存已解包的 `obj_kek_<hash>`（仅内存持有，随 `IdentityLifecycle.stop()` / 退出连接清零擦除），彻底消除每个对象文件重复加文件锁 + Keystore IPC 的开销。
2. **拆分 `CacheRecovery` 启动快速对账与后台深度校验（保留既有 `reconcile()` 契约）**：
   - **保留现有 `CacheRecovery.reconcile()` 同步全量校验契约**（保证既有恢复验收测试 `CacheRecoveryTest` / `ProcessRecoveryTest` 零破坏），新增启动专用 API `reconcileFast()` 与后台巡检 API `verifyCommittedObjectsBackground()`：
   - **启动快速对账 `reconcileFast()`（阻塞路径内，目标几十毫秒级）**：
     - 递增 `cacheGeneration`、清空 `temp/` / `staging/` / `share/` 目录（保证未提交写入与临时分享文件立即回收，满足主规范 §8.2）。
     - 在启动阻塞阶段**解包并验证 `obj_kek_<hash>` 一次**（并缓存在会话内存中），确保若 KEK 丢失仍在 `Restoring` 阶段即 fail-closed 进入 `AppState.KeyUnavailable`，无需在进入 `Connected` 后反向回退状态。
     - 打开 `mail_cache.db`（保留每次写入/回滚后的 `PRAGMA wal_checkpoint(TRUNCATE)`、`MAX_METADATA_BATCH_ROWS = 50` 以及 `openAdmission` WAL 预留等物理缓存预算不变量，确保 `PhysicalBudgetTest` 全绿；仅在只读打开且 `-wal` 为空/无需截断时避免多余同步 checkpoint）并执行**一次**单遍目录扫描，仅核对 DB 中 `READY` 邮件与附件引用的对象文件是否存在、大小非空并清理孤儿文件，**不在启动阻塞路径里读取和 AES-GCM 解密 100% 文件字节**，同时修复 `allAttachments` 重复校验两次的问题。
   - **读取时 fail-closed 保证与损坏隔离**：
     - `EncryptedObjectStore.open()` 在用户实际点开邮件正文/图片/附件时，本来就会对每个 64 KiB 帧做完整的 AES-GCM 认证校验；发现损坏立即失败返回 `CorruptContent`（绝不展示篡改数据），并触发该单封邮件的异步降级/隔离清理（或由后台巡检统一降级为 `METADATA_ONLY` 并移除损坏文件）。
   - **后台静默深度巡检 `verifyCommittedObjectsBackground()`（非阻塞）**：
     - 进入 `Connected` 后，在低优先级 `Dispatchers.IO` 协程里按可取消方式分批对**已提交且未被 pin 的 `READY` 邮件清单**做完整 AES-GCM 深度校验（**绝不在有活跃写入器时全局清扫 `objects/` 目录**，避免误删 `EncryptedObjectStore.write()` 尚未提交 DB 的在写对象）；异常文件按既有策略降级为 `METADATA_ONLY` 并安全删除。
3. **`WorkManager` 异步离主线程调度（保留 `bootstrap()` 契约）**：
   - 将 `RealWorkManagerGateway` 中的 `WorkManager.getInstance(applicationContext)` 及 `enqueueUnique*().await()` 全部切到 `Dispatchers.IO`。
   - **保留 `PrefetchStartupBootstrap.bootstrap()` 原有 5 步同步契约**（确保 `PrefetchSchedulerUnitTest` / `PrefetchSchedulerTest` 零破坏），新增供 `AppContainer.startSession()` 调用的拆分路径：`bootstrapFast()`（仅执行 `connectionRepository.restore()` + `storageRuntime.getOrOpen()` + `reconcileFast()` 后即放行进入 `Connected`）与 `launchPostBootstrapWork()`（在会话作用域 `Dispatchers.IO` 协程内继续受 `PrefetchStartupBootstrap.mutex` 串行保护地完成 `readSettings` -> `reconcileScheduler` -> `triggerAppStart` 及后台深度校验，与 `PrefetchWorker.ensureReadyForWorker()` 及 `IdentityLifecycle.stop()` 正确互斥）。

#### 3.1.2 列表缓存优先与远端后台合并（消除等待页 2）
改造 `MailListViewModel` 与 `MailRepository` 启动及刷新状态流：

1. **缓存优先首帧读取与离线分页（保留 `cachedOnly = true` 既有契约）**：
   - **保留 `ListQuery(cachedOnly = true)` / `LocalSearch.listCached()` 的 `READY`-only 既有语义**（避免破坏 `LocalSearchTest` / `ProcessRecoveryTest`），在 `LocalSearch` 与 `MailRepository` 新增独立的全部缓存分页读取路径（`listAllCached` / `cachedSession`，读取 `mail_cache.db` 中符合当前 `ListQuery` 的全部 `READY` + `METADATA_ONLY` 行，按 `sentAtMillis DESC` 排序）。
   - `MailListViewModel` 初始化与切换筛选（`setQuery`）时均先立即读取该全部缓存快照：
     - 若本地快照**非空**：立刻更新 `items` 并置 `initialized = true`，首帧直接渲染缓存列表，不显示列表区居中转圈；且在离线/失败状态下 `loadNext()` 可继续从 `mail_cache.db` 分页加载更多本地缓存行。
     - 若本地快照**为空**（如首次新建连接尚未拉过任何邮件）：保持 `initialized = false`，在列表区展示初始加载态，直到首次同步返回或失败。
2. **启动后台自动拉取与并行化**：
   - 首帧读取缓存的同时，发起一次非阻塞远端同步（`syncStatus = MailSyncStatus.Syncing`）。
   - 优化 `MergedSourcePager.refresh()`：多来源首屏拉取改为有界并发（`coroutineScope` + `async` 并发请求各来源第 1 页，再按时间归并），并将各来源的元数据持久化提升为归并后的分批 `persistMailSummariesBestEffort`（严格保持每批 `<= 50` 行的 `MAX_METADATA_BATCH_ROWS` 预算限制），减少多来源串行等待与重复磁盘扫描。
   - 远端同步成功后，平滑合并更新 `items`（保留滚动位置并将分页句柄切换至在线会话），更新 `lastSyncedAtMillis` 并进入 `Synced` 状态。
   - **`lastSyncedAtMillis` 跨重启持久化（零 Schema 迁移）**：冷启动从 `mail_cache.db` 读取 `MAX(source.updatedAtMillis)`（或已保存邮件的最近同步时间戳）作为初始 `lastSyncedAtMillis`；这样离线冷启动打开「同步状态」面板也能看到上次真实同步时间，清空邮件缓存时自动归零，且无需对 `UserStateDatabase` 或 `MailCacheDatabase` 做 Room schema 迁移。
3. **任何失败都不清空缓存**：
   - 统一 `MailListViewModel` 的错误处理：无论是 `AppFailure.Network`、`Server` (5xx)、`Gateway`、`ServerTls` / `ClientTlsUncertain`、`RateLimited` (429)、还是 `Authentication` (401) / `CapabilityDenied` (403)：
     - 若当前已有缓存列表（或本地库存在缓存）：保留缓存列表继续可读，**绝不清空 `items`**，也不切回空白错误页；通过 `syncState` 驱动右上角同步图标展示对应异常态。
     - 仅当本地完全无缓存（`items.isEmpty()`）且首次同步失败时，在列表空白区显示居中的离线/失败空态与「重试」按钮。
   - 点击未缓存正文（`METADATA_ONLY`）的邮件且服务器不可达时，继续复用现有 `MailDetailViewModel` 的 `MetadataOnlyOffline`（`此邮件正文尚未缓存`）行为。

---

### 3.2 问题 2-B：右上角 Google Photos 风格同步状态图标与状态面板

#### 3.2.1 头部布局位置
在 [MailListScreen.kt](file:///d:/Projects/oa-mail/app/src/main/java/moe/flinty/oamail/ui/mail/MailListScreen.kt) 的 `MailListHeader` 中，将 `OA Mail` + 标题列包进水平 `Row`：
- 左侧：`Column`（`OA Mail` 标签 + `全部邮件` 标题，占满剩余宽度）。
- 右侧：垂直居中对齐的 `48dp` 触控区同步状态按钮（`testTag("mail-sync-status-button")`），视觉图标主体为 `36dp–40dp` 圆形 tonal 容器，遵循 `MailListHeaderScrollState` 一起随头部折叠与展开。

#### 3.2.2 同步状态机（`MailSyncStatus`）与动效设计
新增独立状态模型（挂载在 `MailListUiState.syncStatus`），统一反映冷启动拉取、下拉刷新与后台恢复结果：

| 状态 | 触发条件 | 右上角图标与动效（Pixel Expressive + M3E） |
|---|---|---|
| `Syncing` | 冷启动首次拉取、下拉刷新、点击状态面板「立即同步」、或断网恢复自动重试 | `primaryContainer` / 柔和主题色圆形底 + 云同步图标，外圈配轻量无限循环弧形进度环（`CircularProgressIndicator` 细描边或平滑旋转同步箭头，使用 `MaterialTheme.motionScheme` 过渡） |
| `Synced(syncedAtMillis, recent = true)` | 刚完成一次完整同步（所有来源成功） | 过渡为语义绿色（复用 Pixel Expressive `PREFETCH` 绿 tonal 容器 + 深绿图标）带对勾云朵图标，保持 **2.5 秒**后自动将 `recent` 降为 `false` |
| `Synced(syncedAtMillis, recent = false)` | 同步完成超过 2.5 秒后的常驻静默态 | 收敛为低存在感的柔和中性色云对勾图标（透明/极淡 `surfaceContainerHighest` 底 + `onSurfaceVariant` 图标），不抢视线，仍可点击 |
| `PartialFailure(failedCount, syncedAtMillis)` | 部分来源拉取成功、部分来源失败 | 琥珀色 tonal 圆形徽章（复用 `STORAGE` 琥珀 tonal 色系）+ 带感叹号云图标 |
| `Offline(lastSyncedAtMillis)` | 纯网络不可用 / 超时 / 无法连接服务器（`AppFailure.Network`） | 柔和中性/琥珀色圆形徽章 + 断云图标（`ic_cloud_off`），明确表示“当前显示缓存，未连上服务器” |
| `AuthRequired(lastSyncedAtMillis)` | `AppFailure.Authentication` (401) | `errorContainer` 圆形徽章 + `onErrorContainer` 告警图标，提示凭据已失效需重新认证 |
| `Error(failure, lastSyncedAtMillis)` | 5xx / TLS / Gateway / 429 等非纯断网服务端故障 | `errorContainer` 圆形徽章 + `onErrorContainer` 云告警图标 |

> 图标资产：由于项目未引入 `material-icons-extended`，需在 `app/src/main/res/drawable/` 新增一套风格统一的自定义 Vector Drawable：`ic_cloud_sync.xml`、`ic_cloud_done.xml`、`ic_cloud_off.xml`、`ic_cloud_alert.xml`（以及搜索相关的 `ic_close.xml`、`ic_tune.xml`、`ic_arrow_drop_down.xml`）。

> 列表顶部原有横幅收敛：按照用户选定的 **方案 A**，正常缓存浏览时移除列表顶部的 `网络不可用，正在显示本机缓存` 横幅、部分来源失败 `InlineNotice` 以及同步失败 `InlineNotice`，所有同步与连接异常统一收口至右上角图标与「同步状态」面板（列表下方仍保留分页加载失败时的局部重试提示）。

#### 3.2.3 「同步状态」BottomSheet 交互
点击右上角同步状态图标弹出紧凑 `ModalBottomSheet`（`testTag("mail-sync-status-sheet")`）：
- **顶部状态摘要**：图标 + 标题（如「已同步」「正在同步最新邮件…」「无法连接服务器」「部分来源同步失败」「连接认证已失效」）+ 上次成功同步时间（如「刚刚」「3 分钟前」或「尚未完成同步」）。
- **详情文案**：失败时显示经 `UiMessages` 脱敏后的具体原因说明（例如「部分来源（2 个）未能加载，当前继续显示本机缓存」或「请检查网络或服务器地址」）；离线时说明已缓存正文可直接离线阅读。
- **操作区**：
  - `PartialFailure` 状态：主按钮「重试失败来源」（调用 `MailRepository.retryFailed()` 仅重试失败来源，遵循主规范 §13），次按钮「全部重新同步」。
  - 其他非 `AuthRequired` 状态：主按钮「立即同步」（同步中时禁用并展示进行中状态）。
  - `AuthRequired` 状态：主按钮「前往连接设置」（跳转或切换到设置/连接管理页重新验证 API Key），次按钮「重试」。

#### 3.2.4 网络恢复自动静默重试
- 将 `AppContainer.networkEligibilityProvider`（基于 `ConnectivityManager.registerDefaultNetworkCallback`）暴露给 `MailListViewModel`。
- 触发条件以 **`connected`（具备 `NET_CAPABILITY_INTERNET`）为准，不强制要求 `NET_CAPABILITY_VALIDATED`**（适配自建内网 / 企业 LAN / VPN / mTLS 场景下系统互联网探针无法校验的情况）。
- 当且仅当当前处于 `Offline`、`PartialFailure` 或临时性 `Error` 且**不是** `AuthRequired`（401），且页面处于活跃会话时，监测到网络从不可用变为 `connected` 后，防抖（约 800ms）触发一次静默后台同步（`PartialFailure` 走 `retryFailed()`，其余走完整 `refresh()`）；同步时右上角图标切到 `Syncing`，成功后平滑过渡到 `Synced`。

---

### 3.3 问题 1：首页原位默认搜索 + 旁侧高级搜索按钮

#### 3.3.1 搜索行布局与交互
在 `MailListHeader` 中保留「搜索框 + 右侧单个 `52dp` 图标按钮」的单行 `Row(spacedBy(10.dp))` 布局：

1. **首页可输入搜索框（`testTag("mail-search-bar")`）**：
   - 从不可编辑 `Surface` 升级为胶囊型 `OutlinedTextField`（对齐 `SettingsScreen.kt` 现有 Pixel Expressive 搜索框规范：`RoundedCornerShape(50)`、`heightIn(min = 56.dp)`、浅色 `surfaceContainerLowest` / 深色 `surfaceContainerHigh`、未聚焦无边框、聚焦 `primary` 边框）。
   - **leadingIcon**：搜索图标 `ic_search`。
   - **trailingIcon**：当输入框有非空文字或处于搜索结果态时，显示 `48dp` 触控区的清空按钮（`ic_close`，`testTag("mail-search-clear")`），点击清空输入并退出搜索结果态回到默认邮件列表。
   - **键盘动作**：`ImeAction.Search`。点击键盘「搜索」后隐藏键盘，若输入修剪后非空则**按默认参数提交搜索**：
     - `SearchQuery(keywords = trimmed, sources = activeListSources, mailboxes = activeListMailboxSet, sort = SearchSort.DATE_DESC)`（关于是否继承首页来源筛选见 §6 提案说明）。
     - 若输入为空白，点击键盘搜索不发请求（符合主规范 §6.1，禁止发空搜索），仅收起键盘；若原先在搜索态且用户删空后提交，则退出搜索态回到列表。
   - **不边打字边搜服务端**：输入变化只更新本地文本状态，严格等待显式提交，满足主规范 §6.4 服务端审计日志约束。
   - **头部防折叠**：当搜索框获得焦点或处于激活的快捷搜索结果态时，锁定 `MailListHeaderScrollState` 为展开态（`canCollapse = false`），防止滚动结果时输入框和清空按钮被折走。
   - **返回键处理**：使用标准 `BackHandler(enabled = quickSearchActiveOrFocused)`——当处于快捷搜索结果态或搜索框聚焦态时拦截返回键，优先退出搜索态（清空结果并恢复全部邮件列表）；空闲时 `enabled = false`，确保不影响根页面预测性返回退出行为（`PredictiveBackTest.rootMailWithEmptyStackDisablesBackHandlerAndDoesNotSwallowBack` 保持通过）。
   - **快捷搜索态下的筛选联动与下拉刷新**：
     - 当处于快捷搜索结果态时，用户主动点击「清除筛选」或通过 `全部邮件 ▾` 修改来源/邮箱筛选，属于显式用户动作，将按当前搜索范围（在线/本地）使用新筛选条件重新执行当前关键词搜索（不额外在本地态切回在线）。
     - 当处于快捷搜索结果态时，下拉刷新（`PullToRefreshBox`）重新执行当前快捷搜索（**不触发** `PrefetchScheduler`），而不刷新底层普通列表；退出搜索态后下拉刷新恢复为刷新收件箱。

2. **原位快捷搜索结果展示与在线/离线范围标注**：
   - 提交快捷搜索后，当前邮件列表区域切换渲染快捷搜索结果（支持分页加载更多，每页 50 条，展示估计命中数 `约 N 封` 或本机命中数）。
   - **搜索范围策略（严格遵守主规范 §8.3）**：
     - 默认在非离线且未触发 `onlineDenied`（403 `search:archive`）时请求 `SearchScope.ONLINE`（`GET /api/v1/search`）。
     - 若当前已知处于 `Offline`、或 `onlineDenied == true`、或在线快捷搜索返回 `AppFailure.Network` / `CapabilityDenied`：
       - **绝不把本地结果静默伪装成在线结果**。
       - 在结果顶部显示一行紧凑范围条（`testTag("mail-search-scope-bar")`）：
         - 在线命中时：简洁显示「服务器搜索 · 约 N 封」（可附「改搜本机缓存」切换 chip，方便用户需要时切换）。
         - 离线/权限受限切换为本地搜索时：明确高亮标注「**仅搜索本机缓存** · N 封」（若因离线/403 自动降级或用户主动切换，文案清晰告知原因，在线恢复时可点「搜服务器」）。
         - 若在线请求失败且是其他错误（如 5xx / 401），给出错误提示并提供「重试」与「仅搜索本机缓存」两个显式操作按钮。
   - **状态留存与安全**：快捷搜索文本与结果存放在 `SessionScope` 的 `MailListViewModel` 内存中（点进邮件详情再返回时保留搜索结果与滚动位置），**绝不写入 `AppNavigationState.saver` 或任何 `Bundle`/磁盘状态**。

3. **右侧 `52dp` 高级搜索按钮（`testTag("mail-advanced-search-button")`）**：
   - 取代原工作区中的 `MailFilterIconButton` 占据搜索框右侧 `52dp` 槽位（保证在 2.0x 字体缩放下搜索框宽度远大于 `120dp`，满足 `AccessibilityTest`）。
   - 图标采用自定义 `ic_tune`（滑块/高级搜索语义），`contentDescription = "高级搜索"`。
   - 点击跳转到 `AppRoute.MailSearch`（[MailSearchScreen.kt](file:///d:/Projects/oa-mail/app/src/main/java/moe/flinty/oamail/ui/mail/MailSearchScreen.kt)），通过内存会话状态（非 `SavedState`）将首页当前输入的关键词（以及当前激活的来源/邮箱筛选，若有）预填进高级搜索表单。
   - 顺手修复 `MailSearchScreen.kt` 现有两个小缺陷：
     - 关键词输入框 `KeyboardActions(onSearch)` 改为尊重 `state.onlineDenied`（403 时回落到 `submit(local = true)` 而非继续发被拒的在线请求）；
     - 放开 `onlineDenied` 时本地搜索模式下的邮箱输入框编辑限制，并给关键词输入框补上清空按钮。

4. **原有首页「来源 / 邮箱筛选」的去向（提案，待确认）**：
   - 将头部标题 `全部邮件`（以及筛选态的 `所选来源` / `按邮箱筛选`）加上轻量下拉箭头 `▾`，做成可点击的标题控件，点击继续打开现有的 `MailFilterSheet`；有激活筛选时继续保留搜索行下方的 `AnimatedVisibility` 已选筛选胶囊 + `清除筛选`。
   - 这样既满足“搜索框右侧只放高级搜索按钮”，又没有丢掉工作区刚刚做好的来源/邮箱筛选与折叠头部能力。

---

## 4. 关键代码触点与模块边界

| 模块 | 涉及文件（预期） | 职责 |
|---|---|---|
| 启动与缓存加速 | `CredentialVault.kt`, `EncryptedObjectStore.kt`, `CacheRecovery.kt`, `BudgetedDatabaseWriter.kt`, `PrefetchScheduler.kt`, `OAMailApp.kt` | Keystore/KEK 会话内存缓存、快速对账 vs 后台深度校验拆分、WorkManager 离主线程异步调度 |
| 缓存列表与并发刷新 | `LocalSearch.kt`, `MailRepository.kt`, `MergedSourcePager.kt`, `AppDependencies.kt` | 全部缓存行（`READY`+`METADATA_ONLY`）首帧读取、多来源有界并发刷新、避免启动期重复 WAL checkpoint |
| 列表状态与搜索/同步联动 | `MailListViewModel.kt`, `NetworkEligibility.kt`, `AppNavigation.kt` | 缓存优先初始化、`MailSyncStatus` 状态机与自动重连、原位快捷搜索状态（在线/本地显式标注）、内存态关键词传递到高级搜索 |
| UI 与视觉资源 | `MailListScreen.kt`, `MailSearchScreen.kt`, `MailSyncStatusSheet.kt` (新增), `res/drawable/ic_cloud_*.xml`, `ic_close.xml`, `ic_tune.xml`, `ic_arrow_drop_down.xml`, `strings.xml` | 标题行右上角同步状态图标+动效、同步状态 BottomSheet、原位胶囊输入框+清空/返回处理、右侧高级搜索按钮、可点击标题筛选 |
| 自动化测试 | `MailListTest.kt`, `AccessibilityTest.kt`, `UiLogicTest.kt`, 新增/扩展冷启动、同步状态、快捷搜索与 `CacheRecovery` 单元测试 | 覆盖缓存优先首帧、全错误不清空缓存、右上角图标与 Sheet 状态流、快捷搜索显式提交与本地标注、2.0x 大字体无障碍边界 |

---

## 5. 交给实现者的细节（Left to the Builder）

- 右上角同步状态圆环动画的具体 Compose 动画参数（帧率、描边宽度、过渡时长，遵循 `MaterialTheme.motionScheme` 即可）。
- 多来源并发刷新具体的并发上限（如 `4`）与写库合并事务粒度。
- 后台深度完整性巡检的调度节流策略（如启动进入首页后延迟数秒并在低优先级协程分批校验、遇取消安全退出）。
- 同步状态 BottomSheet 的具体间距、排版字号（遵循现有 `MailFilterSheet` 与 Pixel Expressive Surface/Color Token 规范）。
- 现有测试中依赖旧 `mail-filter-button` tag 的用例迁移与新增断言组织方式。

---

## 6. 需要你确认的设计裁决（Our Calls）

以下几处你在对话中未单独指定、我按最佳实践补齐了提案，请阅读时顺手核对是否符合预期：

1. **冷启动展示范围**：展示本机 `mail_cache.db` 中**全部已保存列表行**（`READY` + `METADATA_ONLY`，与上次关闭前看到的收件箱一致），而非只展示已下载正文的 `READY` 邮件；离线点开未缓存正文继续显示「此邮件正文尚未缓存」。
2. **「已同步」图标收敛**：同步成功后绿色对勾云朵停留约 **2.5 秒**，之后收敛为低调的中性静态图标，避免常驻绿色抢走视觉焦点（点击仍可查看上次同步时间并手动同步）。
3. **原有「来源/邮箱筛选」保留方式**：搜索框右侧唯一按钮给「高级搜索」，把顶部 `全部邮件 ▾` 标题做成可点击唤起 `MailFilterSheet`（避免丢失现有筛选能力）。
4. **首页快捷搜索与当前来源筛选的关系**：若用户已通过 `全部邮件 ▾` 选中了某个来源或邮箱，首页快捷搜索**默认带上当前激活的来源/邮箱范围**（并在范围条显示，清除筛选即可搜全量）。
5. **快捷搜索结果行交互**：原位快捷搜索结果复用现有 `MailRow` 卡片（允许点击进入详情阅读，不启用右滑标记已读以与 `MailSearchScreen` 保持一致）。
6. **工程边界与不变量保持（Builder Check 补齐）**：
   - 保留 `CacheRecovery.reconcile()`、`PrefetchStartupBootstrap.bootstrap()`、`ListQuery(cachedOnly = true)` 与 `PhysicalBudgetTest` 全部既有契约与物理预算限制，采用新增快速路径/全部缓存分页路径的方式零破坏演进；
   - 启动快速对账阶段仍预先解包验证一次 `obj_kek_<hash>`（确保密钥丢失仍在 `Restoring` 阶段 fail-closed）；
   - `lastSyncedAtMillis` 通过 `mail_cache.db` 已有来源更新时间持久化（零 Room 迁移，清缓存自动归零）；
   - 前台断网自动重连按 `NET_CAPABILITY_INTERNET` 触发（兼容内网/VPN/mTLS 环境），且 `PartialFailure` 优先调用 `retryFailed()` 仅重试失败来源。
