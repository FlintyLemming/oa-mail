<div align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png" width="96" height="96" alt="OA Mail 图标" />
  <h1>OA Mail</h1>
  <p><strong>面向 OpenArchiver 的原生 Android 邮件归档客户端</strong></p>
  <p>基于 Kotlin、Jetpack Compose 与 Material 3 Expressive 构建 —— 专注缓存优先的流畅阅读、严格隐私防护与加密离线访问。</p>
  <p>
    <a href="README.md">English</a> | <strong>简体中文</strong>
  </p>
  <p>
    <img src="https://img.shields.io/badge/Android-7.0%2B%20(API%2024)-3DDC84?logo=android&logoColor=white" alt="Android 7.0+" />
    <img src="https://img.shields.io/badge/Kotlin-Compose-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin & Jetpack Compose" />
    <img src="https://img.shields.io/badge/Design-Material%203%20Expressive-6750A4" alt="Material 3 Expressive" />
  </p>
</div>

---

## 简介

**OA Mail** 用于连接单个自托管 **OpenArchiver** 实例，让你在 Android 设备上顺畅浏览、搜索和阅读归档邮件、查看或导出附件，并在离线时继续阅读已缓存的邮件内容。客户端直接对接现有 OpenArchiver API，无需修改服务端。

> **定位说明：** OA Mail 专注单实例归档邮件浏览与阅读，不包含写信、发信、回复、转发以及归档源或用户管理功能。列表与原位快捷搜索支持多选批量本地已读/未读管理，并可选通过 OpenArchiver 的 `DELETE /api/v1/archived-emails/{id}` 接口执行经显式确认的服务端永久删除（需服务端开启 `ENABLE_DELETION=true`、具备 `delete:archive` 权限且邮件未处于 Legal Hold 保护状态）。

---

## 界面截图

> 以下截图均来自 Debug 构建内置的 **`OA Mail Mock`** 离线预览版本（使用内存模拟数据展示各核心页面）。

### 邮件列表、安全阅读与搜索

| 邮件列表（紧凑模式） | 安全阅读与外图拦截 | 首页原位快捷搜索 | 高级多条件搜索 |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/zh/mail-list.png" width="210" alt="邮件列表" /> | <img src="docs/screenshots/zh/mail-detail.png" width="210" alt="邮件详情与外图拦截" /> | <img src="docs/screenshots/zh/quick-search.png" width="210" alt="原位快捷搜索" /> | <img src="docs/screenshots/zh/advanced-search.png" width="210" alt="高级搜索" /> |

### 设置、mTLS 证书与离线缓存

| 设置首页（Pixel Expressive） | 客户端证书（mTLS） | 存储空间与缓存上限 | 自动后台预取 |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/zh/settings.png" width="210" alt="设置首页" /> | <img src="docs/screenshots/zh/settings-certificate.png" width="210" alt="客户端证书" /> | <img src="docs/screenshots/zh/settings-storage.png" width="210" alt="存储空间" /> | <img src="docs/screenshots/zh/settings-prefetch.png" width="210" alt="自动预取" /> |

### 深色主题

| 邮件列表（深色） | 安全阅读（深色） | 设置首页（深色） |
| :---: | :---: | :---: |
| <img src="docs/screenshots/zh/mail-list-dark.png" width="230" alt="邮件列表深色模式" /> | <img src="docs/screenshots/zh/mail-detail-dark.png" width="230" alt="邮件详情深色模式" /> | <img src="docs/screenshots/zh/settings-dark.png" width="230" alt="设置首页深色模式" /> |

---

## 核心功能

### 原生 Material 3 Expressive 体验
- **紧凑 / 舒适阅读密度**：默认采用信息高效的双行紧凑列表（发件人、时间、主题、未读圆点、附件图标），也可在设置中切换为带正文摘要的舒适模式。
- **现代交互与动效**：悬浮胶囊底部导航栏（“邮件”与“设置”各自维护独立返回栈）、支持触感反馈的预测性返回手势，以及 Android 系统设置风格的分组设置页与本地设置搜索。
- **自适应主题**：支持跟随系统 / 浅色 / 深色主题，Android 12 及以上支持壁纸动态取色（Dynamic Color）。
- **本地已读管理与多选批量操作**：首页右滑即可切换本地已读/未读状态，提供一键**撤销** Snackbar 及等价 TalkBack 无障碍操作；长按邮件列表或原位快捷搜索中的任意邮件即可进入多选模式，支持全选、批量设为已读/标为未读（含批量撤销）以及经显式确认的服务端永久删除（同步清理本机加密缓存与已读记录）。

### 缓存优先极速冷启动与克制同步状态
- **冷启动直达缓存**：启动后优先展示本机已缓存邮件列表（包含已缓存正文与元数据），不阻塞等待远端网络响应；多归档源在后台有界并发刷新。
- **右上角云同步状态图标**：采用克制的图标状态机展示同步中动画、已同步反馈、离线、部分来源失败或认证失效，列表顶部不堆叠干扰横幅。
- **同步状态面板与断网自动重试**：点击图标可查看上次同步时间、脱敏错误说明并手动触发重试；当网络恢复（兼容内网/VPN 环境）时自动静默重试，且任何离线或服务端异常都不会清空当前展示的本机缓存。

### 原位快捷搜索、筛选与高级搜索
- **首页原位快捷搜索**：在顶部胶囊搜索框输入关键词后显式提交即可原地查看结果，绝不边打字边发服务端请求（避免污染服务端审计日志）。
- **明确区分搜索范围**：始终清晰标注当前是**服务器搜索**还是**仅搜索本机缓存**，支持一键切换；在离线或 Token 无 `search:archive` 权限时透明提示并降级到本机缓存搜索。
- **来源与邮箱筛选**：支持通过底部筛选面板按一个或多个归档源、以及带建议补全的邮箱地址快速过滤列表。
- **完整高级搜索**：支持组合关键词、归档源、收发邮箱、发件人、UTC 日期范围、附件筛选（不限 / 有附件 / 无附件）、排序方式（时间倒序 / 正序 / 相关性）以及显式搜索本机缓存。

### 隐私优先的安全阅读器与附件处理
- **隔离的 HTML 渲染**：邮件头与附件区由 Compose 原生绘制，HTML 正文经净化后运行在受限的 `SafeBodyWebView` 中 —— 禁用 JavaScript、Cookie、DOM 存储、文件/内容访问、混合内容与弹窗，所有子资源请求均由本地路由拦截，并无缝适配深色主题。
- **默认阻止外部图片**：所有外部图片默认不加载（明文 HTTP 图片始终阻止）。可针对单封邮件选择**本次显示**，或按**精确发件人地址**加入持久许可（不提供按域名放行）；外部图片通过独立无认证客户端加载，不携带 API Token、mTLS 证书、Cookie 或 Referer，并可随时在设置中撤销。
- **内嵌 CID 图片与安全附件导出**：MIME 内嵌 `cid:` 图片直接本地渲染，不产生外链请求；独立附件按需下载，通过临时授权租约调起外部应用打开，或经明文风险确认后通过系统文件选择器保存（同时支持导出归档 `.eml`）。

### 安全单实例连接与可选 mTLS 双向认证
- **严格 HTTPS 与 `X-API-Key` 认证**：自动规范化站点地址并保留反向代理子路径，强制遵循系统可信 CA 与主机名校验（不提供绕过证书校验选项），禁止跨 Origin 自动重定向携带凭据。
- **可选客户端证书（mTLS）**：支持导入带密码保护的 `.p12` / `.pfx` 客户端证书，自动校验私钥与有效期并支持多私钥别名选择。导入密码仅用于当次解析且不持久化；私钥、证书链与 API Token 均经 Android Keystore 保护加密存放于应用私有目录。
- **分层连接测试与原子替换**：按序检查 TLS 与证书、用户身份（`/users/profile`）、归档源、逐条阅读与在线搜索能力。修改连接先写入草稿，仅在测试通过后原子替换；同实例同用户更换 Token 或轮换证书不会丢失本机已读状态与邮件缓存。

### 加密离线缓存与自动后台预取
- **全本地静态加密**：邮件元数据由 Room + **SQLCipher** 加密存储，邮件 MIME/正文/附件对象通过 AES-GCM 分帧加密落盘，密钥由 Android Keystore 保护。
- **可控物理存储预算**：所有托管邮件缓存纳入可配置物理上限（默认 **512 MB**，按 `1 MB = 1,048,576 字节` 计量），直观展示数据库、邮件内容与临时数据各自占用。
- **灵活的自动预取**：基于 WorkManager 的后台预取可自由配置最近天数（默认 `7` 天）、总封数上限（默认 `100` 封）、单封 MIME 大小上限（默认 `5 MB`）、仅非计费 Wi-Fi 以及后台周期（默认 `30` 分钟）；后台预取最多占用总缓存上限的 80%，始终为主动阅读预留空间。
- **精细化缓存清理**：调低上限时提供回收量预览，支持单独清理可回收附件缓存或一键清理全部邮件缓存，且始终保留连接凭据、已读记录和外部图片许可。

---

## 构建与 Mock 预览

### 环境要求
- Android Studio / JDK 17+
- Android 7.0+（`minSdk 24`、`targetSdk 36`、`compileSdk 37`）

### 应用标识
- **Release**：`moe.flinty.oamail`（`OA Mail`）
- **Debug**：`moe.flinty.oamail.debug`（`OA Mail Preview`，同时提供独立的 **`OA Mail Mock`** 桌面入口）

### 无需服务端即可预览（`OA Mail Mock`）
Debug 版本内置了由内存模拟数据驱动的 **`OA Mail Mock`** 启动入口（位于 `app/src/debug/`）。安装 Debug 包后打开 **OA Mail Mock**，即可在不连接真实 OpenArchiver 服务器的情况下体验邮件列表、安全阅读器、搜索筛选与所有设置页面。如需使用英文模拟素材预览，可通过 ADB 指定参数启动：

```bash
adb shell am start -n moe.flinty.oamail.debug/moe.flinty.oamail.debug.DebugMockActivity --es locale en
```

Mock 相关代码不会打包进 Release 版本。

### 常用构建命令
```bash
# 构建 Debug APK（包含 OA Mail Mock 预览入口）
./gradlew assembleDebug

# 安装 Debug APK 到已连接的设备或模拟器
./gradlew installDebug

# 运行单元测试
./gradlew testDebugUnitTest

# 构建签名 Release APK（需配置 keystore.properties 或 ANDROID_KEYSTORE_* 环境变量）
./gradlew assembleRelease
```

### Release 签名配置
Release 签名支持以下两种模式（本地配置文件优先于环境变量）：

- **本地构建**：将仓库根目录下的 `keystore.properties.example` 复制为 `keystore.properties`，并将 `storeFile` 指向仓库目录外的本地签名密钥库文件。`keystore.properties` 已被 `.gitignore` 忽略，不会被提交。
- **CI / 无头构建**：当不存在 `keystore.properties` 时，可通过环境变量提供 `ANDROID_KEYSTORE_PATH`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS` 与 `ANDROID_KEY_PASSWORD`。

---

## 正式发布与 CI

### 版本号管理
仓库根目录下的 [`version.properties`](version.properties) 是应用版本号的唯一事实来源，统一定义 `VERSION_NAME`（严格 SemVer，如 `0.1.0` 或 `0.2.0-rc.1`）与 `VERSION_CODE`（正整数）。`app/build.gradle.kts` 与单元测试 `AppIdentityTest` 均直接读取并校验该文件。

### Tag 触发的 GitHub Actions 自动发布
推送符合 `v[0-9]*` 规则的 SemVer 标签（如 `v0.1.0`、`v0.2.0`、`v0.2.0-rc.1`）后，会自动触发 [`.github/workflows/release.yml`](.github/workflows/release.yml)：

1. 校验标签是否符合严格 SemVer 规范，并核对 `version.properties` 中的 `v${VERSION_NAME}` 与推送标签完全一致。
2. 在下载 Android SDK（`platforms;android-37.2`、`build-tools;36.0.0`）前优先检查必需的签名 Secrets 是否齐全。
3. 执行 `./gradlew testDebugUnitTest` 单元测试，并通过 `./gradlew assembleRelease` 构建签名 Release APK。
4. 使用 `apksigner` 校验 APK 签名，生成 `oa-mail-<tag>.apk` 与 `oa-mail-<tag>.apk.sha256`，并将 R8 ProGuard `mapping.txt` 上传为 Workflow Artifact 留存。
5. 自动创建或更新 GitHub Release（含 `-` 的标签自动标记为 Pre-release），附带按提交类型分组的更新说明、校验和以及签名证书 SHA-256 指纹。

#### 必需的 GitHub Repository Secrets
请在仓库 **Settings → Secrets and variables → Actions** 中配置以下 4 个 Secrets（发布 GitHub Release 直接使用内置 `GITHUB_TOKEN` 与 `contents: write` 权限，无需额外 PAT）：

| Secret 名称 | 说明 |
| :--- | :--- |
| `ANDROID_KEYSTORE_BASE64` | Release 密钥库文件的 Base64 编码内容 |
| `ANDROID_KEYSTORE_PASSWORD` | 密钥库密码 |
| `ANDROID_KEY_ALIAS` | 签名密钥别名 |
| `ANDROID_KEY_PASSWORD` | 签名密钥密码 |

在 Windows PowerShell 中可将密钥库的 Base64 编码直接复制到剪贴板，避免在终端回显敏感内容：

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("C:\path\to\oamail-release.jks")) | Set-Clipboard
```

### 执行正式发版

#### 使用 Windows 发版辅助脚本（`scripts/release.ps1`）
[`scripts/release.ps1`](scripts/release.ps1) 会自动检查工作区是否干净、本地及远端是否已存在同名标签，在版本升级时更新 `version.properties`（升级 `VERSION_NAME` 时自动递增 `VERSION_CODE`；为当前版本打首个标签时默认保持 `VERSION_CODE` 不变），运行 `.\gradlew.bat testDebugUnitTest`，提交 `chore(release): v<Version>`（如有变更）并创建附注标签：

```powershell
# 预检并预览发版步骤，不修改任何文件或 Git 状态
.\scripts\release.ps1 -Version 0.2.0 -DryRun

# 在本地完成版本号更新、测试、提交并创建附注标签（默认不自动推送）
.\scripts\release.ps1 -Version 0.2.0

# 可选参数：-VersionCode <整数>、-SkipTests，或显式传入 -Push 立即推送
.\scripts\release.ps1 -Version 0.2.0 -Push
```

#### 手动 Git 发版步骤
```bash
# 1. 如需升级版本，更新 version.properties 中的 VERSION_NAME 与 VERSION_CODE
# 2. 运行单元测试
./gradlew testDebugUnitTest
# 3. 提交 version.properties（如有变更）并创建附注标签
git add version.properties
git commit -m "chore(release): v0.2.0"
git tag -a v0.2.0 -m "Release v0.2.0"
# 4. 推送分支与标签，触发 GitHub Actions 自动构建并发布
git push origin main v0.2.0
```
