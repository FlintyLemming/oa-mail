# OA Mail Privacy Policy / OA Mail 隐私政策

**[English](#english)** | **[简体中文](#简体中文)**

---

<a id="english"></a>

## English

**Effective Date:** December 17, 2026  
**Application:** OA Mail (`moe.flinty.oamail`)  
**Developer:** Flinty Software (FlintyLemming)  
**Contact Email:** [admin@flinty.moe](mailto:admin@flinty.moe)  
**Project Repository:** [https://github.com/FlintyLemming/oa-mail](https://github.com/FlintyLemming/oa-mail)

### 1. Overview

**OA Mail** is a read-only Android email archive client for connecting to a self-hosted **OpenArchiver** server that you own or are authorized to access. The developer of OA Mail does not operate any backend servers for the app, does not collect, sell, or share your personal data, and does not embed any advertising, analytics, telemetry, or crash-reporting SDKs.

### 2. Offline Demo Mode

OA Mail includes an optional, strictly offline **Demo Mode** that lets you explore the interface using bundled sample archive data without configuring a server. Demo Mode runs entirely in memory on your device, makes zero network requests, never writes credentials to secure storage, and never touches your real server configuration or local mail database.

### 3. Data Processed When Connected to Your Server

When you connect OA Mail to your own OpenArchiver instance, the app processes only the information required to provide client functionality on your device:

- **Server Connection Details & Credentials:** Your OpenArchiver HTTPS URL, `X-API-Key` authentication token, and — if you enable mutual TLS (mTLS) — the client certificate and private key imported from a `.p12` / `.pfx` file. Certificate import passwords are used only in memory to decrypt the PKCS#12 file during import and are never persisted.
- **Archived Email Content:** Email metadata, message bodies, and attachments retrieved from your configured OpenArchiver instance for reading, searching, and optional offline caching.
- **Local App State & Preferences:** Local read/unread status, theme and layout preferences, storage budget and background prefetch settings, and per-sender external HTTPS image permissions.

### 4. Network Connections & Data Transmission

- **Direct HTTPS Connection to Your OpenArchiver Server:** All email API traffic goes directly from your device to the HTTPS server URL you configure, enforcing standard Android system CA and hostname verification (cleartext HTTP and TLS verification bypasses are disabled). No credentials, certificates, or emails are sent to the developer or any third-party relay. Reading, searching, or background-prefetching messages may create `READ` or `SEARCH` audit log entries on your OpenArchiver server according to your server's settings.
- **Opt-In External Images:** Remote images in HTML emails are blocked by default, and plaintext HTTP images are always blocked. Only when you explicitly tap **Show once** or **Always allow this sender** does OA Mail fetch HTTPS images directly from the third-party image hosts referenced in the message, using an isolated, credential-free HTTP client (with zero API keys, client certificates, cookies, or `Referer` headers, private/local IP addresses blocked, and images kept strictly in session memory). When you permit external images, those remote image servers receive your device's IP address and request timestamp. You can revoke sender permissions anytime under **Settings → Appearance & reading → External image permissions**.

### 5. Local Storage, Encryption & Exports

- Cached email metadata is stored on-device in a **Room + SQLCipher** encrypted database.
- Cached message bodies, MIME archives, and downloaded attachments are encrypted at rest with **AES-GCM** using keys protected by the **Android Keystore**.
- Saved API tokens and mTLS private keys/certificates are stored encrypted in app-private storage protected by the Android Keystore.
- Android cloud backups and device-to-device data transfers are disabled (`allowBackup="false"` and full domain exclusions in `data_extraction_rules.xml`).
- **Opening or Exporting Files:** Opening an attachment grants a temporary, scoped, read-only URI to the viewer app you select. Saving an attachment or archived `.eml` file writes a plaintext copy to a user-selected location via the Android system file picker, outside OA Mail's encryption and automatic cleanup scope.

### 6. Permissions & Third-Party SDKs

OA Mail integrates **no** advertising networks, analytics libraries, tracking SDKs, or third-party crash reporters. The app uses only standard network permissions (`INTERNET` and `ACCESS_NETWORK_STATE`) required to communicate with your configured server and detect connectivity changes.

### 7. Data Retention & Deletion

Because the developer collects and stores zero user data on external servers, all local data remains under your full control on your device:

- **Clear Mail Cache:** Go to **Settings → Storage → Clear all mail cache** (or **Clear attachment cache**).
- **Delete All Local Credentials & Data:** Go to **Settings → Server connection → Remove connection** to permanently erase your server URL, API token, client certificate, cached emails, local read records, and external image permissions, or clear app storage / uninstall OA Mail via Android system settings.
- **Server-Side Archives:** OA Mail is strictly read-only and never modifies or deletes emails on your OpenArchiver server. Server-side retention and deletion are managed solely by your OpenArchiver server administrator.

### 8. Children's Privacy

OA Mail is a utility for accessing self-hosted email archives and is not directed to children under 13. The developer does not knowingly collect personal information from children.

### 9. Changes to This Policy

We may update this Privacy Policy to reflect app changes or legal requirements. Updates will be posted at this URL with a revised effective date.

### 10. Contact

For privacy questions or requests, please contact:

- **Email:** [admin@flinty.moe](mailto:admin@flinty.moe)
- **GitHub:** [https://github.com/FlintyLemming/oa-mail](https://github.com/FlintyLemming/oa-mail)

---

<a id="简体中文"></a>

## 简体中文

**生效日期：** 2026 年 12 月 17 日  
**应用名称：** OA Mail（包名：`moe.flinty.oamail`）  
**开发者：** Flinty Software（FlintyLemming）  
**联系邮箱：** [admin@flinty.moe](mailto:admin@flinty.moe)  
**项目仓库：** [https://github.com/FlintyLemming/oa-mail](https://github.com/FlintyLemming/oa-mail)

### 1. 概述

**OA Mail** 是一款用于连接你自行托管或获授权访问的 **OpenArchiver** 服务的原生 Android 只读邮件归档客户端。OA Mail 开发者不运营任何与本应用配套的后端服务器，不收集、出售或向第三方共享你的个人数据，也不在应用中集成任何广告、统计分析、用户追踪或崩溃上报 SDK。

### 2. 离线演示模式

OA Mail 内置可选且完全离线的**演示模式**，允许你在不配置服务器的情况下使用预置示例数据体验界面功能。演示模式仅在设备内存中运行，不发起任何网络请求，不会将任何凭据写入加密存储，也不会接触你的真实服务器配置或本地邮件数据库。

### 3. 连接你的服务器时处理的数据

当你将 OA Mail 连接到自己的 OpenArchiver 实例时，应用仅在设备本地处理实现客户端功能所必需的数据：

- **服务器连接信息与凭据：** 你填写的 OpenArchiver HTTPS 地址、`X-API-Key` 认证 Token，以及开启 mTLS 双向认证时从 `.p12` / `.pfx` 文件导入的客户端证书与私钥。证书导入密码仅在导入解析期间短暂存在于内存，绝不持久化保存。
- **归档邮件内容：** 从你指定的 OpenArchiver 服务器获取的邮件元数据、正文与附件，用于阅读、搜索及可选的本地离线缓存。
- **本地偏好与状态：** 本地已读/未读标记、主题与阅读密度偏好、存储上限与后台自动预取设置，以及按发件人记录的外部 HTTPS 图片加载许可。

### 4. 网络通信与数据传输

- **直连你的 OpenArchiver 服务器：** 所有邮件 API 请求均在你的设备与你配置的 HTTPS 地址之间直接传输，严格强制系统可信 CA 与主机名校验（禁用明文 HTTP 与证书绕过）。应用不会将你的凭据、证书或邮件发送给开发者或任何第三方中转服务器。请注意，浏览、阅读、搜索或后台预取邮件可能会根据你的服务端配置在 OpenArchiver 中产生 `READ` 或 `SEARCH` 审计日志。
- **按需授权加载外部图片：** HTML 邮件中的外部图片默认全部阻止，明文 HTTP 图片始终阻止。仅当你明确点击**本次显示**或**始终允许此发件人**时，应用才会通过独立的匿名无认证 HTTP 客户端直接向邮件引用的第三方图片服务器发起 HTTPS 请求（不携带 API Token、客户端证书、Cookie 或 `Referer` 头，阻止访问私有/内网 IP，且图片仅驻留于会话内存）。允许加载外部图片时，第三方图片服务器会收到你的设备 IP 地址和请求时间。你可随时在 **设置 → 外观与阅读 → 外部图片许可** 中撤销许可。

### 5. 本地存储、加密与导出

- 本机缓存的邮件元数据使用 **Room + SQLCipher** 加密数据库存储。
- 本机缓存的邮件正文、MIME 原文与已下载附件均采用 **AES-GCM** 静态加密落盘，密钥由 **Android Keystore** 保护。
- API Token 与 mTLS 客户端私钥/证书链经 Android Keystore 保护加密存放于应用私有目录。
- 应用已明确禁用 Android 云端备份与设备迁移提取（`allowBackup="false"`，且在 `data_extraction_rules.xml` 中排除全部域）。
- **打开或导出文件：** 使用外部应用打开附件时，OA Mail 仅通过临时、限定范围的只读 URI 进行共享；当你主动通过系统文件选择器将附件或归档 `.eml` 保存到设备存储时，导出的明文副本将脱离 OA Mail 的加密与自动清理保护范围。

### 6. 权限与第三方 SDK

OA Mail **未集成**任何广告网络、统计分析库、行为追踪 SDK 或第三方崩溃上报服务。应用仅声明连接你的服务器与检测网络状态所必需的基础网络权限（`INTERNET` 与 `ACCESS_NETWORK_STATE`）。

### 7. 数据留存与删除

由于开发者不在外部服务器上收集或保存任何用户数据，设备本地的全部数据完全由你掌控，可随时删除：

- **清理邮件缓存：** 前往 **设置 → 存储空间 → 清理全部邮件缓存**（或**清理附件缓存**）。
- **彻底删除本机凭据与全部数据：** 前往 **设置 → 服务器连接 → 移除连接**，即可永久擦除本机保存的服务器地址、API Token、客户端证书、邮件缓存、本地已读记录与外部图片许可；也可在 Android 系统设置中清除应用存储或卸载应用。
- **服务端归档数据：** OA Mail 严格保持只读，绝不会修改或删除 OpenArchiver 服务器上的邮件。服务端归档数据的留存与删除由你的 OpenArchiver 管理员全权负责。

### 8. 未成年人隐私

OA Mail 是面向自托管邮件归档访问的工具应用，并非面向 13 周岁以下儿童设计，开发者不会有意收集儿童的个人信息。

### 9. 隐私政策更新

如因应用功能变化或合规要求需要更新本政策，我们将在本页面发布更新版本并更新生效日期。

### 10. 联系我们

如有任何隐私相关问题或请求，请联系：

- **电子邮箱：** [admin@flinty.moe](mailto:admin@flinty.moe)
- **GitHub 仓库：** [https://github.com/FlintyLemming/oa-mail](https://github.com/FlintyLemming/oa-mail)
