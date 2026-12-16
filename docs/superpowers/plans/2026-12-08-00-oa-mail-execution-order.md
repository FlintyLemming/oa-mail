# OA Mail Android 分阶段实施总纲 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将已确认的单实例只读邮件客户端设计落成可测试的原生 Android 应用，安全边界先于网络正文与后台下载上线。

**Architecture:** 保持单 `app` 模块；通过应用级依赖容器连接 Repository、独立用户状态库、可淘汰邮件缓存和 Compose 页面。身份代次、统一缓存写入协调、流式 MIME 与隔离正文是贯穿各阶段的硬边界；不建设服务端适配层。

**Tech Stack:** Kotlin、Jetpack Compose / Material 3 Expressive、协程 / StateFlow、OkHttp、Moshi 流式 JsonReader、Room / SQLCipher、Android Keystore、Apache Mime4j、jsoup、WorkManager。

**Spec:** [OA Mail Android 客户端设计](../specs/2026-12-08-oa-mail-android-client-design.md)，特别是 §14 的全部验收条目。

## Global Constraints

以下引号内为设计原文；各子计划默认同时继承本节，不能把未重复列出的约束视为可选。

- “选择**现有单 app 模块内的轻量原生分层，直接调用现有 API**。”
- “保留项目现有 minSdk 24（Android 7.0）基线；依赖版本在实施时依据现有 Android 工具链验证并锁定，不因为此功能整体升级项目。”
- “容量计算统一使用二进制单位：界面中的 1 MB 按 1,048,576 字节计算，容量说明中注明口径。”
- “连接建立后只有两个底部导航项：**邮件、设置**。”
- “紧凑模式不显示正文预览。”
- “实际布局保障至少 48 dp 的触控目标，随系统字体放大增高，不压缩字体、不裁切文字基线。”
- “API Token 使用 **`X-API-Key`**，不是把 API Key 当作 JWT 放进 `Authorization: Bearer`。”
- “客户端证书链不加入服务端信任库。”
- “原始 P12 密码仅用于本次导入，不持久化。”
- “应用保持禁止系统备份，避免加密材料和邮件被无意备份”。
- “普通缓存清理不等于移除连接，不清除持久用户状态。”
- “读取邮件详情会在 OpenArchiver 产生 `READ` 审计，**自动预取也会产生该审计**”。
- “首版仅加载 HTTPS 外部图片”。
- “外部图片只在获准的前台阅读中加载，不随预取下载；首版不将其持久写入邮件缓存。”
- “后台只在 80% 预算内工作”。
- “最多两个下载并发；有前台请求时让出预取执行机会。”
- 首版不新增“标记未读”或跨设备同步功能；撤销右滑是唯一回退该次操作的入口。
- 不做发信、回复、转发、服务端删除、多账号、自定义 CA、跳过 TLS、全库离线下载或未经核实的全库未读计数。
- 默认值必须保持：512 MB 总缓存、开启预取、7 天 / 全实例 100 封、单封 5 MB、Wi-Fi 且非计费、约 30 分钟、最多 2 下载、独立附件不预取、外部图片阻止、紧凑密度、系统主题及动态取色。
- 任何本地 API/TLS 测试只用虚构邮件与测试证书；真实实例验证必须先获得用户提供的授权测试环境。不读取或提交真实 Token、证书、签名资料。

---

## 1. 执行顺序

**严格按 `01 → 02 → 03 → 04 → 05 → 06 → 07` 执行。** 这是增量交付顺序，不是七个互不依赖的并行项目。每个阶段结束时都能构建并运行对应测试；只有 06 完成后才具备完整用户界面，07 完成验收门禁。

| 顺序 | 计划 | 交付物 / 独立验收门槛 |
| --- | --- | --- |
| 01 | [安全连接与身份](2026-12-08-01-secure-connection.md) | 工具链与依赖基线；URL / API 客户端；P12 导入；加密连接；分层测试与身份替换，可用本地 TLS 服务验证 |
| 02 | [加密存储、预算与已读](2026-12-08-02-encrypted-storage.md) | 两个加密存储边界；统一空间预留；可恢复提交；持久基线 / 已读 / 图片许可；清理与减额服务 |
| 03 | [邮件 API、分页与搜索](2026-12-08-03-mail-data.md) | 真实 DTO；有界流式 raw；全来源分页归并；在线 / 本地搜索；共享下载与撤权处理 |
| 04 | [MIME、安全阅读与附件](2026-12-08-04-safe-reading.md) | 正文 / CID / 附件解析；净化与 WebView 隔离；匿名图片客户端；安全打开及直接保存 |
| 05 | [自动预取与调度](2026-12-08-05-prefetch.md) | 候选集；80% 预算；前台优先；唯一 WorkManager 任务；取消代次与最近结果 |
| 06 | [Compose 完整交互](2026-12-08-06-compose-experience.md) | 向导、两项导航、列表 / 搜索 / 右滑撤销、阅读页、Android 风格设置与可访问性 |
| 07 | [故障注入与端到端验收](2026-12-08-07-acceptance.md) | TLS / 撤权 / 进程退出 / 存储压力 / 恶意邮件的回归门禁，设备人工验收与授权真实部署验证 |

同一阶段中仅能并行不修改同一文件的测试准备工作；身份、存储和下载接口的实现及评审必须有序。不要让多个代理同时修改版本目录、应用容器、Repository 或同一 schema。

## 2. 已核对的仓库与环境

- OA Mail 基线为 `e696e9f`，当前只有占位 `MainActivity`、Expressive 主题与 `AppIdentityTest`。本次编写计划前，`.superpowers/` 和 `docs/` 是未跟踪内容，不覆盖或清理它们。
- 现有版本：AGP `9.2.1`、Kotlin Compose 插件 `2.4.21`、Compose BOM `2026.12.00`、Gradle `9.6.1`、Java 字节码 17、minSdk 24、targetSdk 36、compileSdk 37 minor 2。AGP 内置 Kotlin，不额外添加 `org.jetbrains.kotlin.android`。
- `app/build.gradle.kts:24-40` 管理 SDK / 应用标识；`:98-110` 管理依赖。`MainActivity.kt:20-55` 是替换占位页的位置。`ui/theme/Theme.kt:15-35` 已有主题、动态色和动效，必须复用。
- 当前 shell 的 PATH 中没有 `java`；已验证 Android Studio 自带 JBR 可运行 Gradle。计划编写期间仅执行了 `./gradlew --version`，**未运行应用构建或功能测试**。
- 已验证可用的会话级命令如下，不修改全局环境或 Git 配置：

```bash
export JAVA_HOME='C:/Program Files/Android/Android Studio/jbr'
export PATH="/c/Program Files/Android/Android Studio/jbr/bin:$PATH"
./gradlew --version
```

若在另一台机器执行，先选择与该 AGP 兼容的已安装 JDK；不沿用不存在的路径，也不擅自安装系统依赖。以下所有 Gradle 命令都在仓库根目录运行；每个新 shell 需要重新设置上述变量。

## 3. 目录职责与跨阶段约定

根包固定为 `moe.flinty.oamail`。以下均位于 `app/src/main/java/moe/flinty/oamail/`，不新建 Gradle 模块。

| 目录 | 责任 | 首次定义 |
| --- | --- | --- |
| `core/` | 身份 / epoch、错误分类、时钟、容量单位、应用容器 | 01 |
| `connection/` | 草稿、TLS 客户端、证书、凭据、连接验证与替换 | 01 |
| `state/` | 不随缓存删除的加密用户数据库、已读、图片许可、设置 | 02 |
| `cache/` | 邮件数据库、物理计量、预留、加密对象、提交 / 恢复 / 清理 | 02 |
| `mail/` | DTO、分页归并、搜索、Repository、下载协调 | 03 |
| `reader/` | MIME 解析、净化、内部资源映射、正文 WebView、图片请求 | 04 |
| `attachment/` | 独立 / 内嵌附件、临时只读 Provider、SAF 保存 | 04 |
| `prefetch/` | 候选、运行器、网络条件、WorkManager 调度 | 05 |
| `ui/` | `connection`、`mail`、`reader`、`settings` 页面与 ViewModel | 06 |

基础类型只定义一次，后续不要各自发明别名：

```kotlin
data class IdentityKey(val apiBase: String, val userId: String)
data class SessionStamp(val identity: IdentityKey, val epoch: Long)
data class MailKey(val identity: IdentityKey, val id: String)
enum class FetchPriority { FOREGROUND, PREFETCH }
enum class ReadStatus { READ, UNREAD, UNKNOWN }
enum class AttachmentPresence { YES, NO, UNKNOWN }
```

`apiBase` 为 URL 库规范化后以 `/api/v1/` 结尾的完整 HTTPS 地址；身份比较包含子路径。`epoch` 是会话 / 凭据替换代次；缓存清理另外递增 `cacheGeneration`，不更改身份与基线。任务必须同时持有两种代次；取消 coroutine 不是迟到写入检查的替代品。

日期统一用 `java.time.Instant`；启用 core library desugaring 支持 API 24。服务器 ID 保持原始字符串。不同来源相同服务端记录 ID 去重；不同 ID 即使 Message-ID 一样也保留。

依赖注入只在实际需要替换的边界使用 interface：`ConnectionRepository`、`OpenArchiverApi`、`MailRepository`、`SearchRepository`、`BodyRepository`、`ReadStateStore`、`ImagePermissionStore`、`SettingsRepository`、`CacheManager`、`CacheMaintenance`、`AttachmentRepository`、`AttachmentExporter`、`ShareLeaseStore`、`PrefetchScheduler`。各任务列出的同名文件中同时放该接口与 `Default` 前缀实现（例如 `DefaultBodyRepository`），不为每个 helper 创建接口；测试使用接口 fake，不能继承 Kotlin final class 假装可注入。`CredentialVault`、decoder、parser、pager、DownloadCoordinator 等有实际构造测试的类型保持具体 class。06.1 创建 `ui/AppDependencies.kt`，定义 `AppDependencies` 聚合上述页面所需服务与 PrefetchScheduler；AppContainer 在06实现该接口，测试的 `TestAppDependencies` 提供真实签名的fake。

所有子计划 `Interfaces` 中未特别注明的 Repository / Store IO 操作是 `suspend`，Flow 属性不是 suspend。接口只有实际实现完成的成员才能接入生产容器，禁止靠空实现、固定成功或抛未实现异常绕过阶段验收。

## 4. 实施节奏与 Git 边界

每个任务的代码块给出关键测试、接口和核心实现；周围文字规定必须实现的适配和失败语义，不得只粘贴接口后报告功能完成。测试里的 JUnit / coroutine 标准导入按类添加。测试用 `https://archive.example/` 等保留域名，不代表真实服务。

1. 读本总纲、该子计划和对应设计章节。
2. 写该任务测试，运行并确认因为目标行为缺失而失败；依赖、编译环境或测试夹具错误不算有效 RED。
3. 实现该任务，跑定向测试，再跑已有回归；需要设备的门禁不能用 JVM 测试冒充。
4. 检查差异、接口及安全边界，再进入下一任务。无设备时明确记录未完成的门禁。
5. **本次请求只授权编写计划，不授权提交或实现。** 子计划的提交点是未来执行建议；只有用户另行授权 Git 提交后才执行。授权后每任务一个新提交，不 amend、不 push、不跳过 hooks，不包含凭据或用户已有无关变更。提交消息通过 HEREDOC 传递。

获得提交授权后的单任务命令形式如下；每个子计划会列出建议消息，实际 `git add` 逐项列出该任务文件，不能 `git add .`：

```bash
git diff --check
git status --short
git diff --stat
git commit -m "$(cat <<'EOF'
feat: establish secure single-instance connection
EOF
)"
git status --short
```

没有授权则停留在已验证的工作区差异，不因技能中提到频繁提交而自行提交。执行前若需要隔离工作区，使用 `superpowers:using-git-worktrees`；不在计划编写阶段创建工作区或改应用代码。

## 5. 全局安全预算

设计已规定的大小不得放宽。设计未指定的解析限额在 03 / 04 中固定为实现安全策略，并提供超限 UI 错误；这些不是新的用户设置。

| 项目 | 计划值 |
| --- | --- |
| 自动预取单封 MIME | 默认 5 × 1,048,576 字节，可配置 |
| 预取解压后详情 JSON | `6 × 单封 MIME 限额 + 2 × 1,048,576`；默认 32 MB |
| 前台单封 MIME 安全上限 | 128 MB，同时受实际可用缓存预算约束，不受自动预取 5 MB 限制 |
| 前台详情 JSON | `6 × 前台本次 MIME 预算 + 2 MB`，绝不一次 materialize |
| MIME 解码总量 / 部件 / 嵌套 | 128 MB / 512 / 16 |
| 单个正文 HTML 或纯文本输入 / 净化输出 | 各 4 MB；HTML建DOM前原始`<`字符最多100,000、净化输出节点最多125,000；超过停止，不静默截成成功 |
| 预取候选ID工作集 | 32 MB保守记账预算；超过明确暂停，不把未完成N候选报告成成功 |
| 单邮件头总量 / 单头 | 256 KiB / 16 KiB |
| 图片解码 | 单张 16 百万像素；阅读会话同时持有最多 32 MB 解码位图 |
| 外部图片 | 单张编码字节 8 MB；会话总下载 32 MB；并发 2；最多 5 次重定向 |
| 通用小型 API JSON（profile / sources / list / search） | 解压后 8 MB、单字符串 64 KiB；超限明确报错 |
| 加密内容记录 | 每条最多 64 KiB 明文，独立 AES-GCM 验证后交付 |

修改这些实现安全限额必须补充资源压力测试，不能用增大限制掩盖非流式实现。若实际工具链或服务器合同与计划不符，先给出证据并调整该计划；不得默默升级项目、放宽认证或取消安全门禁。

## 6. 设计覆盖映射

| 设计章节 / 验收 | 实施任务 | 最终证据 |
| --- | --- | --- |
| §1–4 范围、导航、架构、MD3E | 01.1；06.1–06.5 | 构建、Compose 测试与设备截图 |
| §5.1 URL、Token、origin | 01.2；07.1 | URL 表驱动测试、跨 origin / 降级拒绝 |
| §5.2 P12、密钥、CA | 01.3；07.1 | 多私钥、密码、有效期、TLS 集成 |
| §5.3–5.4 能力、身份、离线启动 | 01.4–01.5；02.1；07.2 | 原子替换、身份切换故障注入 |
| §6 API、搜索、分页、审计 | 03.1–03.5；05.1 | 合同 fixture、归并窗口、审计请求计数 |
| §7 正文隔离、外部图片 | 04.1–04.3；07.3 | WebView 恶意语料、匿名请求与私网拦截 |
| §8 本地缓存、恢复、离线搜索 | 02.1–02.4；03.4–03.5 | 密文检查、进程恢复、中文搜索 |
| §9 基线、已读、撤销 | 01.5；02.2；06.2–06.4 | 时间真值表、版本竞争、正文可见回调 |
| §10 容量、淘汰、减额、清理 | 02.3–02.5；04.4；07.2 | 物理占用、高水位、并发预留、直接保存 |
| §11 预取、候选、调度 | 03.3；05.1–05.3 | 7 天 / 100 封、大小限制、WorkManager 测试 |
| §12 附件打开、导出 | 04.4–04.5；06.4 | Provider 最小授权、SAF 取消 / 无查看器 |
| §13 错误与脱敏 | 01.2；03.5；06.5；07.1–07.3 | 错误分类与日志扫描 |
| §14 所有验收、可访问性 | 07.1–07.4 | 自动化报告、设备记录、授权环境结果 |
| §15 视觉及源码依据 | 03.1；06.1；07.4 | 对照本地源码与草图，不把草图视为 Android 测试 |

## 7. 完成定义

所有子计划任务通过，`testDebugUnitTest`、`lintDebug`、`assembleDebug` 和相关 `connectedDebugAndroidTest` 成功；API 24 及现代设备上的安全、离线、可访问性交互人工验证完成。无授权真实 mTLS 环境时，只能交付“本地测试完成，真实部署验证待授权”，不能声称已验证用户实例。

本总纲只编排工作，不增加产品需求。执行方式由用户后续选择：逐任务子代理加评审，或当前会话按计划分批执行；两种方式都遵守上述顺序和相同验收门禁。
