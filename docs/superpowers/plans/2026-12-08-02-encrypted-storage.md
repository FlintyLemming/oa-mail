# 加密存储、预算与已读 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 提供不会因缓存清理丢失用户状态、不会因并发写入越过预算、且可在进程退出后恢复一致性的加密本地存储。

**Architecture:** 连接保险库与用户状态库属于持久边界；另一套 Room / SQLCipher 数据库和加密对象目录属于可淘汰邮件缓存。CacheManager 是唯一缓存写入口，负责物理计量、预留、代次、pin、原子提交和恢复。

**Tech Stack:** Room / SQLCipher、Keystore AES-GCM、协程 Mutex、SQLite WAL、Android `Os.stat` / `StatFs`。

**Spec:** [设计 §8–10、§13](../specs/2026-12-08-oa-mail-android-client-design.md)。前置 [01](2026-12-08-01-secure-connection.md)；继承 [00](2026-12-08-00-oa-mail-execution-order.md)；下一步 03。

## Global Constraints

- “持久用户状态与可淘汰邮件数据库使用独立的加密存储边界。”
- “所有邮件缓存写入必须经过它”中的“它”为 CacheManager。
- “缓存上限覆盖第 8.1 节所有计入项，按实际落盘占用统计，包括加密封装、数据库索引、WAL 和暂存”。
- “后台只在 80% 预算内工作”。
- “普通缓存清理不等于移除连接，不清除持久用户状态。”
- “撤销仅回退对应版本，避免覆盖后来发生的阅读。”
- 512 MB 使用二进制口径；不能先写爆再清理；历史默认已读不等同于实际打开。

---

## Task 02.1：建立相互独立的加密数据库

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/state/UserStateDatabase.kt`
- Create: `app/src/main/java/moe/flinty/oamail/state/UserStateEntities.kt`
- Create: `app/src/main/java/moe/flinty/oamail/cache/MailCacheDatabase.kt`
- Create: `app/src/main/java/moe/flinty/oamail/cache/CacheEntities.kt`
- Create: `app/src/main/java/moe/flinty/oamail/cache/DatabaseFactory.kt`
- Modify: `app/src/main/java/moe/flinty/oamail/core/AppContainer.kt`
- Create: `app/schemas/` 下由 Room 生成的两个 version 1 schema
- Test: `app/src/androidTest/java/moe/flinty/oamail/cache/DatabaseIsolationTest.kt`

**Interfaces:**
- Consumes: `CredentialVault.loadOrCreateDatabaseSecret(name)`；`SavedConnection.baseline` 是基线权威来源，用户库不另外产生 T0。
- Produces: `UserStateDatabase` 与 `MailCacheDatabase`，只向各自 Store 暴露 DAO，不向 UI 暴露 database。
- Produces: `CacheBodyState { METADATA_ONLY, STAGING, READY }`；`CacheObjectKind { MIME, HTML, TEXT, CID, ATTACHMENT, SHARE, TEMP }`。

- [ ] **Step 1：写设备 RED 测试。**

```kotlin
@Test fun databaseIsNotReadableAsPlainSqlite() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val factory = DatabaseFactory(context, CredentialVault(context))
    val identity = IdentityKey("https://archive.example/api/v1/", "u1")
    val database = factory.openUserState(identity)
    database.openHelper.writableDatabase.execSQL(
        "INSERT INTO image_permission(sender) VALUES (?)", arrayOf("private@example.test"))
    database.close()
    val file = factory.userStateFile(identity)
    assertFalse(file.readBytes().take(16).toByteArray()
        .contentEquals("SQLite format 3\u0000".toByteArray()))
}
```

`DatabaseFactory.userStateFile(identity): File` 只供存储层 / 测试定位；不提供给 WebView。测试继续用无密钥 SQLite 打开应失败，wrong key 不触发 destructive migration，正确 key 重启仍可读。

- [ ] **Step 2：运行 `DatabaseIsolationTest` 并确认失败。** 使用 01 中设备测试命令形式，class 改为完整测试类名。

- [ ] **Step 3：实现 schema 与 SQLCipher open helper。**

```kotlin
@Entity(tableName = "image_permission")
data class ImagePermissionEntity(@PrimaryKey val sender: String)

@Entity(tableName = "read_record")
data class ReadRecordEntity(@PrimaryKey val mailId: String, val version: Long)

@Entity(tableName = "operation_counter")
data class OperationCounterEntity(@PrimaryKey val id: Int = 1, val value: Long)
```

一套 identity 一个用户库，路径为规范 identity 序列化后的 SHA-256 名称，原始邮箱 / URL 不进入文件名。本任务同时定义 `CachePolicyEntity(@PrimaryKey val id: Int = 1, val limitBytes: Long = 536_870_912L, val cacheGeneration: Long = 1)`，表名 `cache_policy`，作为缓存上限与清理代次的唯一持久权威，02.3 / 02.5 通过用户库事务更新。用户库后续另含 `preferences` 单行和 `prefetch_result` 单行；字段在 05 定义，02 初始 schema 只包含当前已经实现的表，后续增加必须提供 migration。

缓存 `mail` 表列固定为：`id` 主键、`sourceId`、`sentAtMillis?`、`archivedAtMillis?`、`subject?`、`senderAddress?`、`senderName?`、`recipientsJson`、`attachmentPresence`、`sizeBytes?`、`storagePath?`、`completeness`、`bodyState`、`searchText`、`searchFolded`、`lastAccessMillis`、`openedByUser`、`prefetchedAtMillis?`。另建 `source`、`mail_source(mailId, sourceId)` 联合主键（支持归并来源重叠）、`cache_object`（对象 ID、mailId、kind、relativeId、明文长度、物理占用、committed、generation）、`body_manifest`（mailId、html/text/object IDs、CID 映射、附件描述）、`attachment`（归一化附件信息）表。

数据库自身位于 `noBackupFilesDir/mail-cache/<identityHash>`；其他邮件对象也只能位于这个受计量目录。用户库位于独立 `noBackupFilesDir/user-state/<identityHash>`。初始化 native SQLCipher library；使用 `SupportOpenHelperFactory` 和独立随机数据库密钥。用户库和缓存库不能复用 passphrase。WAL 加密、`temp_store=MEMORY`、禁止 SQL trace 与明文导出；不使用 destructive migration 隐藏解密失败。

缓存数据库首次创建、schema migration、checkpoint 也属于预算内写入：生产创建入口必须接受 02.3 预算许可。此任务的 isolation test 直接开库仅限测试；02.3 完成前不挂接网络写入。

- [ ] **Step 4：GREEN。** 测试 raw database / WAL / journal 不出现插入的敏感字符串；cache file 删除再建不影响 user-state；API 24、现代 16 KiB 页设备各跑开库 smoke。schema 文件不能包含测试邮件内容。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: separate encrypted user state from disposable mail storage`。

## Task 02.2：保守已读基线、版本撤销与精确地址许可

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/state/ReadStateStore.kt`
- Create: `app/src/main/java/moe/flinty/oamail/state/ImagePermissionStore.kt`
- Create: `app/src/main/java/moe/flinty/oamail/state/SenderAddress.kt`
- Test: `app/src/test/java/moe/flinty/oamail/state/ReadRulesTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/state/ReadStateStoreTest.kt`
- Test: `app/src/test/java/moe/flinty/oamail/state/SenderAddressTest.kt`

**Interfaces:**
- Produces: `ReadStatus`（00）、`ReadFacts(sentAt: Instant?, archivedAt: Instant?)`、`resolveReadStatus(facts, baseline, hasOverride): ReadStatus`。
- Produces: `UndoReadToken(key: MailKey, appliedVersion: Long, previous: ReadRecordEntity?)`；`ReadStateStore.markSwipe(key, facts): UndoReadToken?`、`markOpened(key)`、`undo(token): Boolean`、`observe(key, facts): Flow<ReadStatus>`；这些状态写入方法为 suspend。
- Produces: `normalizeSenderAddress(address: String): String`；`ImagePermissionStore.allow(sender)`、`revoke(sender)`、`allowed: Flow<Set<String>>`。实例由身份容器创建，不可跨身份复用。

- [ ] **Step 1：编写纯函数 RED。**

```kotlin
@Test fun incompleteAndHistoricalTimesAreConservative() {
    val t0 = Instant.parse("2026-12-08T00:00:00Z")
    assertEquals(ReadStatus.READ, resolveReadStatus(
        ReadFacts(t0.minusSeconds(1), t0.plusSeconds(1)), t0, false))
    assertEquals(ReadStatus.READ, resolveReadStatus(
        ReadFacts(t0.plusSeconds(9), t0.minusSeconds(1)), t0, false))
    assertEquals(ReadStatus.UNKNOWN, resolveReadStatus(
        ReadFacts(t0.plusSeconds(1), null), t0, false))
    assertEquals(ReadStatus.UNREAD, resolveReadStatus(
        ReadFacts(t0.plusSeconds(1), t0.plusSeconds(2)), t0, false))
    assertEquals(ReadStatus.READ, resolveReadStatus(ReadFacts(null, null), t0, true))
}
```

加入 sentAt 等于基线、无效日期被 DTO 转 null、未来历史、补归档旧信、大范围历史分页不产生状态行。地址测试保持 `Alice@example.test` 与 `alice@example.test` 不合并，仅域名大小写 / IDNA 规范化；拒绝显示名串、多地址、空 local part / domain。

- [ ] **Step 2：运行 `./gradlew :app:testDebugUnitTest --tests '*ReadRulesTest' --tests '*SenderAddressTest'`，确认 RED。**

- [ ] **Step 3：实现规则与事务。**

```kotlin
fun resolveReadStatus(facts: ReadFacts, baseline: Instant, hasOverride: Boolean): ReadStatus {
    if (hasOverride) return ReadStatus.READ
    if (facts.sentAt != null && !facts.sentAt.isAfter(baseline)) return ReadStatus.READ
    if (facts.archivedAt != null && !facts.archivedAt.isAfter(baseline)) return ReadStatus.READ
    return if (facts.sentAt != null && facts.archivedAt != null) ReadStatus.UNREAD
    else ReadStatus.UNKNOWN
}
```

同一用户库事务内，`operation_counter` 单调递增，写 read_record；`markSwipe` 只在当前状态为 UNREAD 时执行，READ / UNKNOWN 返回 null。`markOpened` 每次真正阅读完成时产生新 version，哪怕刚被右滑改成 READ，也必须使旧 undo 失效。`undo` 只比较当前 version 等于 appliedVersion 才恢复 previous（null 则 delete），并且不回退 operation_counter。不要用系统时间作为唯一版本。

ImagePermissionStore 仅保存已解析、唯一 From mailbox 的精确地址；域名用 `IDN.toASCII(domain).lowercase(Locale.ROOT)`，local part 保持原始大小写与内容，不按 plus suffix 或域归并。让 MIME 地址解析器返回单一规范 mailbox 后再调用本函数，不使用正则从显示名抓取第一个 `@`。撤销立即更新 Flow，04 会监听并 cancel 对应图片请求。

- [ ] **Step 4：运行纯函数和设备事务测试。** 顺序 `swipe(v1) → markOpened(v2) → undo(v1)` 返回 false 且保持 READ；两次撤销只有第一次成功；清理缓存后状态 / 地址许可不变；更换身份不继承。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: persist conservative read state and exact sender permissions`。

## Task 02.3：物理空间预留与有界数据库写入

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/cache/CacheBudget.kt`
- Create: `app/src/main/java/moe/flinty/oamail/cache/CacheManager.kt`
- Create: `app/src/main/java/moe/flinty/oamail/cache/CacheFiles.kt`
- Create: `app/src/main/java/moe/flinty/oamail/cache/BudgetedDatabaseWriter.kt`
- Test: `app/src/test/java/moe/flinty/oamail/cache/CacheBudgetTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/cache/PhysicalBudgetTest.kt`

**Interfaces:**
- Produces: `MIB = 1_048_576L`、`CacheBudget(limitBytes: Long)`、`prefetchCeiling(limitBytes): Long`。
- Produces: `CacheTicket(stamp: SessionStamp, generation: Long, priority: FetchPriority)`。
- Produces: `CacheManager.ticket(stamp, priority): CacheTicket`、`reserve(ticket, bytes): Reservation`、`writeMetadata(ticket, growthPages: Int, block: suspend (MailCacheDatabase) -> T): T`、`pin(key): CachePin`、`usage(): CacheUsage`。reserve / writeMetadata / pin / usage 为 suspend；`Reservation` / `CachePin` 是 Closeable，幂等释放。
- Produces: `CacheUsage(database: Long, content: Long, temporary: Long, reserved: Long, limit: Long)`；界面占用使用前三项之和，reserved 单独解释不重复计量。

- [ ] **Step 1：写并发预算 RED。**

```kotlin
@Test fun prefetchUsesExactlyEightyPercent() {
    assertEquals(429_496_729L, prefetchCeiling(512L * MIB))
}
@Test fun twoReservationsCannotSpendTheSameFreeSpace() {
    val budget = CacheBudget(100)
    assertTrue(budget.tryReserve(60, FetchPriority.FOREGROUND))
    assertFalse(budget.tryReserve(60, FetchPriority.FOREGROUND))
    budget.release(60)
    assertTrue(budget.tryReserve(60, FetchPriority.FOREGROUND))
}
```

`CacheBudget.tryReserve(bytes, priority): Boolean`、`release(bytes)`、`reconcile(actualBytes)` 在同一 manager mutex 下使用；fake physical meter 支持每块增长 / 删除，测试以实际已占用 + 未消耗预留计算，不把已落盘字节再加一遍。

- [ ] **Step 2：运行 `./gradlew :app:testDebugUnitTest --tests '*CacheBudgetTest'`，确认 RED。**

- [ ] **Step 3：实现统一预留与数据库上限。**

```kotlin
const val MIB = 1_048_576L
fun prefetchCeiling(limitBytes: Long): Long = limitBytes / 5L * 4L + limitBytes % 5L * 4L / 5L
```

使用 checked arithmetic 防止设置数值转换溢出。扫描唯一受管目录，文件物理占用按 `Os.stat(path).st_blocks * 512`，同时以 `StatFs` 的分配粒度向上预留；统计 DB、WAL、SHM、加密对象、临时、共享文件和目录自身新增分配。文件系统报告异常不能当 0，拒绝新写并展示 Storage 错误。启动扫描处理真实旧占用，不能只相信数据库记录 size。

所有写入（包含列表 metadata）持有 ticket 并在写前验证身份 / generation。流每 64 KiB 先预留加密头 / tag / 分配块，再写；预留部分转换为已落盘部分，操作末重新 reconcile。未知大小不允许 `readBytes()` 先占内存。

数据库不能仅用 `journal_size_limit` 假装 WAL 有硬上限。`BudgetedDatabaseWriter` 串行化写事务并采用如下保守上界：先 checkpoint(TRUNCATE)，短读事务全部关闭；令现有 `page_count=P`、`page_size=S`，本次允许最大页数 `M=P+growthPages`，设置 `max_page_count=M`。在事务前为主库最大增长 `(M-P)*S`、最坏 WAL `32+M*(S+24)`、SHM 实际扩容及分配舍入共同预留。一个写事务最多产生 M 页的 dirty frames；禁用 cache spill，使单事务页不会因 spill 多次写 WAL，事务内输入行数 / 文本总字节也必须有界。SQLITE_FULL 只回滚当前操作并报预算不足，不能重试无限增加 M。

没有可验证的 WAL / spill / 内存上界时，停止该实现门禁，不能声称总预算达标。SQLCipher 的 `PRAGMA cache_spill=OFF`、事务页增长限制与 WAL 实测必须在设备证明有效；大批列表写入切为最多 50 行、每行有 03 的字符串上界。事务提交后 checkpoint，恢复 max_page_count 到按当前剩余预算允许的值并 reconcile。首次开库 / migration 的保守最大空间也在本流程预留。读游标不能跨页面生命周期长期持有。

预取 ceiling 对全部实际缓存占用和预留生效，不是只统计标为 prefetch 的文件；如果用户内容已超过 80%，不启动新预取。本任务在配额不足时先实现可测试的安全拒绝；02.5 加入淘汰后再尝试预留，仍不足返回带原因的拒绝，不绕到系统 cacheDir。不在本任务引用尚未定义的淘汰器。

- [ ] **Step 4：GREEN 加物理高水位测试。** 两个并发下载、DB 索引增长、WAL、空闲 checkpoint、满盘、allocation rounding、异常中断均采样实际占用，断言每次写前预留充足且从未超过 limit；不能只验证任务结束后的占用。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: reserve physical cache space before every managed write`。

## Task 02.4：分块认证加密、提交清单与崩溃恢复

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/cache/EncryptedObjectStore.kt`
- Create: `app/src/main/java/moe/flinty/oamail/cache/CacheCommitter.kt`
- Create: `app/src/main/java/moe/flinty/oamail/cache/CacheRecovery.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/cache/EncryptedObjectStoreTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/cache/CacheRecoveryTest.kt`

**Interfaces:**
- Produces: `ObjectId(value: String)`；`EncryptedObjectStore.write(ticket, kind, source: InputStream): ObjectId`、`open(id): InputStream`（write 为 suspend）。
- Produces: `StagedBody(key: MailKey, mime: ObjectId, html: ObjectId?, text: ObjectId?, cid: Map<String,ObjectId>, attachmentObjects: List<ObjectId>)`；`CacheCommitter.commit(ticket, body): Unit`。
- Produces: `CacheRecovery.reconcile(identity): Unit`，恢复完成前不能发布缓存 READY 状态。

- [ ] **Step 1：写篡改与未提交状态 RED。**

```kotlin
@Test fun truncatedAuthenticatedRecordIsNotReadable() {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    cipher.init(Cipher.ENCRYPT_MODE, key)
    val nonce = cipher.iv
    val sealed = cipher.doFinal("mail body".toByteArray())
    val reader = Cipher.getInstance("AES/GCM/NoPadding")
    reader.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
    assertThrows(AEADBadTagException::class.java) { reader.doFinal(sealed.dropLast(1).toByteArray()) }
}
```

该标准库测试只验证测试环境支持 GCM，不单独算功能 RED。必须再对 `EncryptedObjectStore` 写 2 条记录、篡改第二条，断言第二条任何明文都未交付；去掉末尾 manifest、交换记录顺序、替换 objectId、nonce 冲突注入均拒绝。使用临时受计量目录与 fake ticket；test scope 不接网络。

- [ ] **Step 2：运行两个设备测试类，确认 store / committer 行为尚未实现导致 RED。**

- [ ] **Step 3：实现加密容器和两阶段提交。**

每个对象生成独立随机 256-bit DEK，DEK 由 vault 包装存入该对象 header（header 计入预算）。nonce 为对象随机 8 字节前缀加 4 字节单调记录号，记录号溢出必须终止；每个 DEK 只用于该对象，不重用任何 nonce。GCM AAD 绑定格式版本、对象 ID、记录号、明文长度及 kind。每条最多 64 KiB，`doFinal` 成功前不向 MIME / WebView 输出该条明文；禁止把可能先吐明文后报 tag 错的 CipherInputStream 直接交给消费者。末尾再用独立记录认证总记录数和总字节数，缺失 trailer 不算完整对象。

提交顺序固定：写加密 staging → flush / fsync → 同文件系统 rename 成随机不可预测对象 ID → 在预算内 DB 事务写 body_manifest / 对象引用并把 bodyState 改 READY。所有步骤校验 ticket；失败只能保留原先 READY 版本，不能覆盖成半封。解析需要的正文和 CID 全齐才提交；独立附件不在正文必备对象内。

恢复先取消旧进程代次，再扫描 DB 引用与文件：未被引用的 staging / final 文件删除；引用缺失、认证失败或 manifest 不完整的邮件降为 METADATA_ONLY 并移除其不完整对象，不删除已读状态。不要把恢复误当服务器撤权。每个文件 handle / pin / reservation 在 finally 释放。

- [ ] **Step 4：GREEN。** 在每个 rename / transaction 边界注入终止并重启；断言不存在 READY 但缺 CID、没有跨身份提交、不会留下明文 temporary；同一 MIME 前后台共用任务的入口由 03 添加。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: commit authenticated cache objects with crash recovery`。

## Task 02.5：淘汰、清理与容量降低的事务语义

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/cache/CacheMaintenance.kt`
- Create: `app/src/main/java/moe/flinty/oamail/cache/EvictionPolicy.kt`
- Modify: `app/src/main/java/moe/flinty/oamail/cache/CacheManager.kt`
- Modify: `app/src/main/java/moe/flinty/oamail/core/AppContainer.kt`
- Test: `app/src/test/java/moe/flinty/oamail/cache/EvictionPolicyTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/cache/CacheMaintenanceTest.kt`

**Interfaces:**
- Produces: `EvictionEntry(id: String, bytes: Long, opened: Boolean, prefetched: Boolean, age: Long, pinned: Boolean)`；`evictionOrder(entries, priority): List<EvictionEntry>`。
- Produces: `CacheMaintenance.previewLimit(bytes): LimitChangePreview`、`applyLimit(preview, confirmed): LimitChangeResult`、`clearAttachments()`、`clearMailCache()`，均 suspend。
- Produces: `LimitChangePreview(requestedBytes: Long, reclaimBytes: Long, generation: Long)`；`LimitChangeResult { APPLIED, NEEDS_CLOSE_READERS, INSUFFICIENT_SPACE, STALE_PREVIEW }`。

- [ ] **Step 1：写淘汰 RED。**

```kotlin
@Test fun prefetchCannotEvictOpenedOrPinnedMail() {
    val entries = listOf(
        EvictionEntry("opened", 10, true, false, 1, false),
        EvictionEntry("old-prefetch", 10, false, true, 2, false),
        EvictionEntry("pinned", 10, false, true, 0, true))
    assertEquals(listOf("old-prefetch"),
        evictionOrder(entries, FetchPriority.PREFETCH).map { it.id })
}
```

补充历史默认 READ 但 opened=false 仍可被预取替换；右滑只改已读不会设置 opened；前台最后才淘汰普通 LRU；metadata 也可淘汰，不能保留无限 ID 索引。

- [ ] **Step 2：运行 `./gradlew :app:testDebugUnitTest --tests '*EvictionPolicyTest'`，确认 RED。**

- [ ] **Step 3：实现顺序与清理屏障。**

```kotlin
fun evictionOrder(entries: List<EvictionEntry>, priority: FetchPriority): List<EvictionEntry> =
    entries.asSequence().filterNot { it.pinned }
        .filter { priority != FetchPriority.PREFETCH || (it.prefetched && !it.opened) }
        .sortedWith(compareBy<EvictionEntry> { if (it.prefetched && !it.opened) 0 else 1 }
            .thenBy { it.age }).toList()
```

回收失败暂存 / 无引用文件先于这个正常条目顺序；age 对未打开预取用邮件时间 / 预取年龄，对普通缓存用最近访问时间。pin 由正在显示的正文、Provider 当前读取持有。长期打开的内容可以导致无法降额，此时明确失败，不强制破坏读取。

clear / 降额屏障：禁止新 ticket → generation++ → 取消相关下载 / prefetch → 等待写入退出 → 删除 / checkpoint / 重建 cache DB → reconcile → 发布结果 → 允许新工作。generation 在持久非缓存设置中保存，迟到 callback 无法复活内容。清理完成不触发新的预取，正常下一次启动 / 刷新 / 周期才允许。clearMailCache 保留 credential、baseline、read_record、permission、preferences；身份 purge 才删除用户库及密钥。

降额先显示预估 reclaimBytes，confirm 后重新计算；preview generation 变化返回 STALE_PREVIEW，让 UI 重新确认；只有实际占用 ≤ 新值才保存新上限。清理附件只删除可独立释放对象；MIME 内嵌部件不可单独删除原始 MIME 字节，结果包含 `embeddedBytesNotReclaimable: Long` 供说明，不能报告这些空间已清除。

- [ ] **Step 4：GREEN。** 设备测试在清理期间释放旧 HTTP 结果，断言提交失败；清后用户库仍含 read / permission；无法降额时保留旧 limit；删除失败与磁盘不足不能显示成功。
- [ ] **Step 5：检查差异；获授权后提交。** 建议消息 `feat: enforce eviction and cache maintenance without losing user state`。

## 阶段出口

运行全量 unit tests、02 全部仪器测试和 debug build。物理占用、数据库 WAL 高水位、密文落盘、崩溃提交和清理代次都要有测试证据；它们是 03 网络写入的前置门禁，不可留到界面完成后补做。
