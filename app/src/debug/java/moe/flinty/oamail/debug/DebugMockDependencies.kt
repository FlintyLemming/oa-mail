package moe.flinty.oamail.debug

import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import moe.flinty.oamail.attachment.AttachmentExporter
import moe.flinty.oamail.attachment.AttachmentRepository
import moe.flinty.oamail.attachment.CachedAttachment
import moe.flinty.oamail.attachment.SaveResult
import moe.flinty.oamail.attachment.ShareLeaseStore
import moe.flinty.oamail.cache.CacheMaintenance
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.cache.ClearAttachmentsResult
import moe.flinty.oamail.cache.LimitChangePreview
import moe.flinty.oamail.cache.LimitChangeResult
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.connection.Capability
import moe.flinty.oamail.connection.CertificateOption
import moe.flinty.oamail.connection.CertificateSummary
import moe.flinty.oamail.connection.ConfirmationRequiredException
import moe.flinty.oamail.connection.ConnectionCapabilities
import moe.flinty.oamail.connection.ConnectionRepository
import moe.flinty.oamail.connection.DraftHandle
import moe.flinty.oamail.connection.DraftSummary
import moe.flinty.oamail.connection.SavedConnection
import moe.flinty.oamail.connection.VerifiedConnection
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.BatchDeleteResult
import moe.flinty.oamail.mail.FetchedMime
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.RemoteAttachment
import moe.flinty.oamail.mail.RemotePullPhase
import moe.flinty.oamail.mail.RemotePullProgress
import moe.flinty.oamail.mail.RemotePullResult
import moe.flinty.oamail.mail.RemotePullStatus
import moe.flinty.oamail.mail.SearchPage
import moe.flinty.oamail.mail.SearchQuery
import moe.flinty.oamail.mail.SearchRepository
import moe.flinty.oamail.mail.SearchResult
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.prefetch.NetworkEligibilityProvider
import moe.flinty.oamail.prefetch.NetworkSnapshot
import moe.flinty.oamail.prefetch.PauseReason
import moe.flinty.oamail.prefetch.PrefetchResult
import moe.flinty.oamail.prefetch.PrefetchScheduler
import moe.flinty.oamail.prefetch.PrefetchStatusSnapshot
import moe.flinty.oamail.prefetch.TriggerReason
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.reader.BodyHandle
import moe.flinty.oamail.reader.BodyRepository
import moe.flinty.oamail.reader.ExternalImagePolicy
import moe.flinty.oamail.reader.MailHeaders
import moe.flinty.oamail.reader.Mailbox
import moe.flinty.oamail.reader.ReadingCacheBackend
import moe.flinty.oamail.reader.ReadingSession
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.BatchUndoReadToken
import moe.flinty.oamail.state.ImagePermissionStore
import moe.flinty.oamail.state.PrefetchPolicy
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.ReadRecordEntity
import moe.flinty.oamail.state.ReadStateStore
import moe.flinty.oamail.state.SettingsRepository
import moe.flinty.oamail.state.SettingsSnapshot
import moe.flinty.oamail.state.UndoReadToken
import moe.flinty.oamail.state.normalizeSenderAddress
import moe.flinty.oamail.state.resolveReadStatus
import moe.flinty.oamail.state.validatePolicy
import moe.flinty.oamail.ui.AppDependencies
import moe.flinty.oamail.ui.IdentityServices
import okhttp3.HttpUrl.Companion.toHttpUrl

internal enum class DebugMockLocale {
    ZH,
    EN,
    ;

    companion object {
        fun fromExtra(value: String?): DebugMockLocale =
            if (value.equals("en", ignoreCase = true)) EN else ZH
    }
}

/**
 * Debug-only in-memory mock [AppDependencies] for visual UI inspection on an emulator.
 * Compiled only in the `debug` source set and never packaged in release builds.
 */
internal class DebugMockDependencies(
    private val locale: DebugMockLocale = DebugMockLocale.ZH,
) : AppDependencies {
    private val now: Instant = Instant.now()
    private val baseline: Instant = now.minus(2, ChronoUnit.DAYS)
    private val mockIdentity = IdentityKey("https://archive.example.test/api/v1/", "demo-user-01")
    private val workSourceId = "11111111-2222-3333-4444-555555555551"
    private val personalSourceId = "11111111-2222-3333-4444-555555555552"

    private val mockSources = when (locale) {
        DebugMockLocale.ZH -> listOf(
            SourceSummary(workSourceId, "工作邮箱", provider = "google_workspace", status = "active"),
            SourceSummary(personalSourceId, "个人归档", provider = "generic_imap", status = "active"),
        )
        DebugMockLocale.EN -> listOf(
            SourceSummary(workSourceId, "Work Mail", provider = "google_workspace", status = "active"),
            SourceSummary(personalSourceId, "Personal Archive", provider = "generic_imap", status = "active"),
        )
    }

    private val mockCertificate = CertificateSummary(
        subject = "CN=oa-mail-client, O=Example Studio",
        issuer = "CN=Example Internal CA",
        notBefore = Instant.parse("2026-01-01T00:00:00Z"),
        notAfter = Instant.parse("2028-01-01T00:00:00Z"),
    )

    private val mockMailsState = MutableStateFlow(
        when (locale) {
            DebugMockLocale.ZH -> chineseMockMails()
            DebugMockLocale.EN -> englishMockMails()
        },
    )
    private val mockMails: List<MockMailFixture>
        get() = mockMailsState.value
    private var mockPullCounter = 0
    private var lastMockSyncedAtMillis: Long = now.minus(2, ChronoUnit.MINUTES).toEpochMilli()
    private val deletedMockIds = MutableStateFlow<Set<String>>(emptySet())

    private fun chineseMockMails(): List<MockMailFixture> = listOf(
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-1"),
                sourceId = workSourceId,
                subject = "设计交付与本周 UI 配色走查记录",
                senderAddress = "design@studio.example",
                senderName = "青禾设计团队",
                recipients = listOf("me@work.example", "ui@studio.example"),
                sentAt = now.minus(18, ChronoUnit.MINUTES),
                archivedAt = now.minus(17, ChronoUnit.MINUTES),
                sizeBytes = 1_840_000,
                storagePath = "mock/1.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "本周完成了 Android 16 Pixel Expressive 设置页与邮件列表的分层配色走查，详细说明见附件。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;padding:4px 0;">
                <h3>设计交付与本周 UI 配色走查</h3>
                <p>你好，</p>
                <p>本周已完成设置首页、二级设置页和邮件列表卡片的浅/深色配色对齐，采用高对比语义分类徽章与清晰卡片层次。</p>
                <p><img src="https://cdn.example.test/assets/palette-preview.png" alt="色盘预览图" /></p>
                <p>完整规范与标注已附在邮件中，欢迎直接查看。</p>
                <p>—— 青禾设计团队</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-1",
                        filename = "设计交付说明-v2.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 1_842_112,
                        storagePath = "mock/att-1.pdf",
                    ),
                ),
            ),
            externalImages = mapOf("img-1" to "https://cdn.example.test/assets/palette-preview.png"),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-2"),
                sourceId = workSourceId,
                subject = "OpenArchiver 0.7.0 归档任务月度状态汇总",
                senderAddress = "ops@archive.example",
                senderName = "归档运维通知",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(2, ChronoUnit.HOURS),
                archivedAt = now.minus(2, ChronoUnit.HOURS),
                sizeBytes = 245_760,
                storagePath = "mock/2.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "本月共归档 1,428 封邮件，mTLS 客户端证书状态正常，存储空间余量充足。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <h3>月度归档状态正常</h3>
                <ul>
                  <li>归档新增：1,428 封</li>
                  <li>索引完整性：100%</li>
                  <li>mTLS 网关证书到期：2028-01-01</li>
                </ul>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-3"),
                sourceId = personalSourceId,
                subject = "2026 Q4 云服务器账单与发票归档",
                senderAddress = "billing@cloud.example",
                senderName = "Cloud Billing",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(6, ChronoUnit.HOURS),
                archivedAt = now.minus(6, ChronoUnit.HOURS),
                sizeBytes = 612_000,
                storagePath = "mock/3.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "本期账单已自动扣款并开具电子发票，请查收 PDF 与明细 CSV。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>您好，您的 2026 Q4 云服务账单已结算，电子发票与明细表已附在本封邮件中。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-2",
                        filename = "invoice-2026-q4.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 418_304,
                        storagePath = "mock/att-2.pdf",
                    ),
                ),
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-3",
                        filename = "usage-breakdown.csv",
                        mimeType = "text/csv",
                        sizeBytes = 42_910,
                        storagePath = "mock/att-3.csv",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-4"),
                sourceId = workSourceId,
                subject = "Android 16 Material 3 Expressive 动效验收清单",
                senderAddress = "mobile@studio.example",
                senderName = "林知夏",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(1, ChronoUnit.DAYS),
                archivedAt = now.minus(1, ChronoUnit.DAYS),
                sizeBytes = 94_200,
                storagePath = "mock/4.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "预测性返回手势、底栏胶囊展开动效以及右滑标记已读的阈值已经全部核对完成。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>预测性返回、悬浮底栏与右滑标记已读均已在 Pixel 10 Pro 模拟器上复测通过。</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-5"),
                sourceId = personalSourceId,
                subject = "周末阅读精选：移动客户端离线缓存架构实践",
                senderAddress = "newsletter@design.example",
                senderName = "Weekly Digest",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(3, ChronoUnit.DAYS),
                archivedAt = now.minus(3, ChronoUnit.DAYS),
                sizeBytes = 158_400,
                storagePath = "mock/5.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "本期聚焦本地加密 SQLite 预算管理、LRU 淘汰优先级和前后台任务并发控制。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <h3>移动客户端离线缓存架构实践</h3>
                <p>先预留预算再落盘、区分用户主动阅读与后台预取优先级，是保证离线客户端长期稳定的关键。</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-6"),
                sourceId = workSourceId,
                subject = "Re: mTLS 双向认证反向代理配置核对",
                senderAddress = "sec@infra.example",
                senderName = "安全工程组",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(5, ChronoUnit.DAYS),
                archivedAt = now.minus(5, ChronoUnit.DAYS),
                sizeBytes = 51_200,
                storagePath = "mock/6.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "反向代理已启用强制客户端证书校验，并保持公开 CA 服务端证书链。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>确认网关层已经按约开启 mTLS 校验，API 路径统一挂载在 <code>/api/v1</code> 下。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-4",
                        filename = "nginx-mtls-checklist.txt",
                        mimeType = "text/plain",
                        sizeBytes = 8_192,
                        storagePath = "mock/att-4.txt",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-7"),
                sourceId = personalSourceId,
                subject = "你的火车票电子行程单（G1234）",
                senderAddress = "tickets@rail.example",
                senderName = "铁路出行服务",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(9, ChronoUnit.DAYS),
                archivedAt = now.minus(9, ChronoUnit.DAYS),
                sizeBytes = 36_400,
                storagePath = "mock/7.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "车次 G1234，发车前 15 分钟停止检票，请提前到达候车厅。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>行程提醒：G1234 次列车，祝旅途顺利。</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-8"),
                sourceId = workSourceId,
                subject = "Q3 季度安全审计闭环报告",
                senderAddress = "audit@company.example",
                senderName = "内部审计委员会",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(16, ChronoUnit.DAYS),
                archivedAt = now.minus(16, ChronoUnit.DAYS),
                sizeBytes = 980_000,
                storagePath = "mock/8.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "所有外部图片隔离、凭据加密存储与日志脱敏整改项均已复检通过。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Q3 全部安全整改项已完成复检并闭环归档。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-5",
                        filename = "q3-security-audit.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 940_032,
                        storagePath = "mock/att-5.pdf",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-9"),
                sourceId = personalSourceId,
                subject = "GitHub Actions 工作流构建周报（oa-mail）",
                senderAddress = "ci@github.example",
                senderName = "Build Bot",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(19, ChronoUnit.DAYS),
                archivedAt = now.minus(19, ChronoUnit.DAYS),
                sizeBytes = 48_100,
                storagePath = "mock/9.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "本周共运行 42 次构建与单元测试，全部通过，平均耗时 2 分 18 秒。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>本周 CI 流水线运行稳定，所有单元测试与 UI 回归测试均已通过。</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-10"),
                sourceId = workSourceId,
                subject = "11 月产品例会纪要与下阶段排期",
                senderAddress = "pm@studio.example",
                senderName = "周明远",
                recipients = listOf("me@work.example", "ui@studio.example"),
                sentAt = now.minus(21, ChronoUnit.DAYS),
                archivedAt = now.minus(21, ChronoUnit.DAYS),
                sizeBytes = 132_600,
                storagePath = "mock/10.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "重点推进移动端搜索筛选体验优化与全屏列表浏览交互，排期见附件。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>各位好，附件为 11 月例会纪要和里程碑拆解，请核对各自负责项。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-6",
                        filename = "roadmap-nov.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 128_512,
                        storagePath = "mock/att-6.pdf",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-11"),
                sourceId = personalSourceId,
                subject = "域名续费确认：flinty.example（自动续期 1 年）",
                senderAddress = "registrar@dns.example",
                senderName = "Domain Registrar",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(24, ChronoUnit.DAYS),
                archivedAt = now.minus(24, ChronoUnit.DAYS),
                sizeBytes = 29_400,
                storagePath = "mock/11.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "您的域名已完成续期，新的到期时间为 2027 年 11 月，DNSSEC 记录保持启用。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>域名续期成功，无需进一步操作。</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-12"),
                sourceId = workSourceId,
                subject = "PostgreSQL 17 索引维护窗口通知",
                senderAddress = "dba@infra.example",
                senderName = "数据库运维",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(27, ChronoUnit.DAYS),
                archivedAt = now.minus(27, ChronoUnit.DAYS),
                sizeBytes = 64_200,
                storagePath = "mock/12.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "将于本周日凌晨 02:00 进行归档库在线 REINDEX，预计只读窗口约 3 分钟。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>归档库索引维护采用并发重建方式，客户端离线缓存阅读不受影响。</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-13"),
                sourceId = personalSourceId,
                subject = "电子书订单收据：Kotlin 协程与响应式架构",
                senderAddress = "orders@books.example",
                senderName = "云端书店",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(31, ChronoUnit.DAYS),
                archivedAt = now.minus(31, ChronoUnit.DAYS),
                sizeBytes = 81_920,
                storagePath = "mock/13.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "感谢购买，EPUB 校验摘要与电子收据已归档。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>您的电子书订单已完成结算，电子收据附后。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-7",
                        filename = "receipt-202611.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 74_240,
                        storagePath = "mock/att-7.pdf",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-14"),
                sourceId = workSourceId,
                subject = "无障碍大字体与 TalkBack 焦点顺序复查记录",
                senderAddress = "qa@studio.example",
                senderName = "质量保障组",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(35, ChronoUnit.DAYS),
                archivedAt = now.minus(35, ChronoUnit.DAYS),
                sizeBytes = 110_500,
                storagePath = "mock/14.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "在 200% 字体缩放下，邮件行高、筛选按钮触控区与设置列表均通过检测。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>无障碍走查通过，所有可交互控件均满足 48dp 以上触控面积。</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-15"),
                sourceId = personalSourceId,
                subject = "摄影器材保养预约提醒",
                senderAddress = "service@camera.example",
                senderName = "光学服务中心",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(40, ChronoUnit.DAYS),
                archivedAt = now.minus(40, ChronoUnit.DAYS),
                sizeBytes = 42_000,
                storagePath = "mock/15.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "您预约的传感器清洁与镜头光轴校准服务已确认，请携带机身到店。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>预约编号 #CM-8821 已生效，如需改期请提前 24 小时联系。</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-16"),
                sourceId = workSourceId,
                subject = "Re: 归档 EML 导出与明文风险提示文案确认",
                senderAddress = "legal@company.example",
                senderName = "合规与法务部",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(44, ChronoUnit.DAYS),
                archivedAt = now.minus(44, ChronoUnit.DAYS),
                sizeBytes = 58_900,
                storagePath = "mock/16.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "审阅通过当前 EML 与附件导出二次确认弹窗的中文告知文案。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>文案表述清晰准确，已明确提示明文副本不受应用加密与自动清理保护。</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-17"),
                sourceId = personalSourceId,
                subject = "每月精选：SQLite WAL 与加密存储性能调优",
                senderAddress = "digest@systems.example",
                senderName = "Systems Monthly",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(49, ChronoUnit.DAYS),
                archivedAt = now.minus(49, ChronoUnit.DAYS),
                sizeBytes = 175_300,
                storagePath = "mock/17.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "深入拆解 SQLCipher 页大小配置、FTS5 全文索引分片与后台 checkpoint 策略。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>合理的 WAL checkpoint 策略可以显著降低移动端冷启动读取延迟。</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-18"),
                sourceId = workSourceId,
                subject = "客户端证书轮换演练记录（2026 下半年）",
                senderAddress = "pki@infra.example",
                senderName = "PKI 证书管理",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(54, ChronoUnit.DAYS),
                archivedAt = now.minus(54, ChronoUnit.DAYS),
                sizeBytes = 89_600,
                storagePath = "mock/18.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "更换同身份 PKCS#12 客户端证书后，本地已读状态与邮件缓存均完整保留。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>演练结果符合预期，同身份证书轮换过程零数据丢失。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-8",
                        filename = "mtls-rotation-report.txt",
                        mimeType = "text/plain",
                        sizeBytes = 12_288,
                        storagePath = "mock/att-8.txt",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-19"),
                sourceId = personalSourceId,
                subject = "航班值机开放通知（MU5101）",
                senderAddress = "checkin@airline.example",
                senderName = "航空出行助手",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(60, ChronoUnit.DAYS),
                archivedAt = now.minus(60, ChronoUnit.DAYS),
                sizeBytes = 53_100,
                storagePath = "mock/19.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "MU5101 航班已开放线上值机，建议提前选座并留意登机口变更信息。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>祝您旅途愉快，电子登机牌可在出发前随时查看。</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-20"),
                sourceId = workSourceId,
                subject = "年度归档存储容量评估与留存策略说明",
                senderAddress = "storage@archive.example",
                senderName = "归档存储团队",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(66, ChronoUnit.DAYS),
                archivedAt = now.minus(66, ChronoUnit.DAYS),
                sizeBytes = 312_000,
                storagePath = "mock/20.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "预计明年归档增量约 180 GB，对象存储冷热分层与去重比例保持在 1.6x 以上。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>附件包含年度归档容量趋势与客户端预取策略建议。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-9",
                        filename = "capacity-plan-2027.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 298_496,
                        storagePath = "mock/att-9.pdf",
                    ),
                ),
            ),
        ),
    )

    private fun englishMockMails(): List<MockMailFixture> = listOf(
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-1"),
                sourceId = workSourceId,
                subject = "Design Handoff & Weekly UI Palette Review",
                senderAddress = "design@studio.example",
                senderName = "Studio Design Team",
                recipients = listOf("me@work.example", "ui@studio.example"),
                sentAt = now.minus(18, ChronoUnit.MINUTES),
                archivedAt = now.minus(17, ChronoUnit.MINUTES),
                sizeBytes = 1_840_000,
                storagePath = "mock/1.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Completed light and dark palette alignment for Pixel Expressive settings and mail list cards. Full spec attached.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;padding:4px 0;">
                <h3>Design Handoff &amp; Weekly UI Palette Review</h3>
                <p>Hi there,</p>
                <p>We finished aligning the light and dark palettes across Settings, sub-pages, and mail list cards using high-contrast semantic category badges and clear surface elevation.</p>
                <p><img src="https://cdn.example.test/assets/palette-preview.png" alt="Color palette preview" /></p>
                <p>The complete specification and redlines are attached below for review.</p>
                <p>— Studio Design Team</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-1",
                        filename = "design-handoff-v2.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 1_842_112,
                        storagePath = "mock/att-1.pdf",
                    ),
                ),
            ),
            externalImages = mapOf("img-1" to "https://cdn.example.test/assets/palette-preview.png"),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-2"),
                sourceId = workSourceId,
                subject = "OpenArchiver 0.7.0 Monthly Archive Summary",
                senderAddress = "ops@archive.example",
                senderName = "Archive Ops Alerts",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(2, ChronoUnit.HOURS),
                archivedAt = now.minus(2, ChronoUnit.HOURS),
                sizeBytes = 245_760,
                storagePath = "mock/2.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Archived 1,428 emails this month. mTLS client certificate is healthy and object storage headroom is nominal.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <h3>Monthly Archive Status: Healthy</h3>
                <ul>
                  <li>Newly archived messages: 1,428</li>
                  <li>Index integrity: 100%</li>
                  <li>mTLS gateway certificate expires: 2028-01-01</li>
                </ul>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-3"),
                sourceId = personalSourceId,
                subject = "Q4 2026 Cloud Infrastructure Invoice & Statement",
                senderAddress = "billing@cloud.example",
                senderName = "Cloud Billing",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(6, ChronoUnit.HOURS),
                archivedAt = now.minus(6, ChronoUnit.HOURS),
                sizeBytes = 612_000,
                storagePath = "mock/3.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Your Q4 2026 cloud statement has been settled automatically. PDF invoice and usage CSV are attached.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Hello, your Q4 2026 cloud infrastructure invoice has been settled. The PDF invoice and CSV breakdown are attached.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-2",
                        filename = "invoice-2026-q4.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 418_304,
                        storagePath = "mock/att-2.pdf",
                    ),
                ),
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-3",
                        filename = "usage-breakdown.csv",
                        mimeType = "text/csv",
                        sizeBytes = 42_910,
                        storagePath = "mock/att-3.csv",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-4"),
                sourceId = workSourceId,
                subject = "Material 3 Expressive Motion & Gesture Sign-off",
                senderAddress = "mobile@studio.example",
                senderName = "Clara Lin",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(1, ChronoUnit.DAYS),
                archivedAt = now.minus(1, ChronoUnit.DAYS),
                sizeBytes = 94_200,
                storagePath = "mock/4.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Predictive back transitions, floating bottom bar expansion, and swipe-to-read thresholds all passed QA.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Predictive back transitions, floating bottom navigation, and swipe-to-read gestures have all been verified on Pixel 10 Pro.</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-5"),
                sourceId = personalSourceId,
                subject = "Weekend Read: Offline Cache Architecture on Mobile",
                senderAddress = "newsletter@design.example",
                senderName = "Weekly Digest",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(3, ChronoUnit.DAYS),
                archivedAt = now.minus(3, ChronoUnit.DAYS),
                sizeBytes = 158_400,
                storagePath = "mock/5.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "A deep dive into encrypted SQLite budgets, LRU eviction priority, and foreground-first prefetch coordination.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <h3>Offline Cache Architecture on Mobile</h3>
                <p>Reserving disk budgets before writing and prioritizing foreground reading over background prefetch keep offline apps predictable.</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-6"),
                sourceId = workSourceId,
                subject = "Re: mTLS Reverse Proxy Gateway Checklist",
                senderAddress = "sec@infra.example",
                senderName = "Security Engineering",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(5, ChronoUnit.DAYS),
                archivedAt = now.minus(5, ChronoUnit.DAYS),
                sizeBytes = 51_200,
                storagePath = "mock/6.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Client certificate enforcement is now enabled at the reverse proxy while preserving the public CA server chain.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Confirmed that mandatory mTLS verification is active on the gateway and all API routes remain mounted under <code>/api/v1</code>.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-4",
                        filename = "nginx-mtls-checklist.txt",
                        mimeType = "text/plain",
                        sizeBytes = 8_192,
                        storagePath = "mock/att-4.txt",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-7"),
                sourceId = personalSourceId,
                subject = "Your Rail E-Ticket Itinerary (Train G1234)",
                senderAddress = "tickets@rail.example",
                senderName = "Rail Travel Service",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(9, ChronoUnit.DAYS),
                archivedAt = now.minus(9, ChronoUnit.DAYS),
                sizeBytes = 36_400,
                storagePath = "mock/7.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Train G1234 boarding closes 15 minutes prior to departure. Please arrive at the concourse early.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Itinerary reminder for Train G1234. Have a pleasant journey.</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-8"),
                sourceId = workSourceId,
                subject = "Q3 Security Audit Closure Report",
                senderAddress = "audit@company.example",
                senderName = "Internal Audit Committee",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(16, ChronoUnit.DAYS),
                archivedAt = now.minus(16, ChronoUnit.DAYS),
                sizeBytes = 980_000,
                storagePath = "mock/8.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "External image isolation, encrypted credential storage, and log redaction items all passed verification.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>All Q3 security audit remediation items have been verified and archived.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-5",
                        filename = "q3-security-audit.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 940_032,
                        storagePath = "mock/att-5.pdf",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-9"),
                sourceId = personalSourceId,
                subject = "GitHub Actions Weekly CI Summary (oa-mail)",
                senderAddress = "ci@github.example",
                senderName = "Build Bot",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(19, ChronoUnit.DAYS),
                archivedAt = now.minus(19, ChronoUnit.DAYS),
                sizeBytes = 48_100,
                storagePath = "mock/9.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "42 builds and unit test runs passed this week with an average duration of 2m 18s.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>CI pipelines ran cleanly this week with 100% pass rate across unit and UI regression tests.</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-10"),
                sourceId = workSourceId,
                subject = "November Product Sync Notes & Next Milestones",
                senderAddress = "pm@studio.example",
                senderName = "David Zhou",
                recipients = listOf("me@work.example", "ui@studio.example"),
                sentAt = now.minus(21, ChronoUnit.DAYS),
                archivedAt = now.minus(21, ChronoUnit.DAYS),
                sizeBytes = 132_600,
                storagePath = "mock/10.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Prioritizing inline quick search, instant cache-first startup, and refined filter controls. Notes attached.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Hi everyone, the November sync notes and milestone breakdown are attached for your review.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-6",
                        filename = "roadmap-nov.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 128_512,
                        storagePath = "mock/att-6.pdf",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-11"),
                sourceId = personalSourceId,
                subject = "Domain Renewal Confirmed: flinty.example (1 Year)",
                senderAddress = "registrar@dns.example",
                senderName = "Domain Registrar",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(24, ChronoUnit.DAYS),
                archivedAt = now.minus(24, ChronoUnit.DAYS),
                sizeBytes = 29_400,
                storagePath = "mock/11.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Your domain has been auto-renewed through November 2027 with DNSSEC active.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Domain renewal completed successfully. No further action is required.</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-12"),
                sourceId = workSourceId,
                subject = "PostgreSQL 17 Online Reindex Maintenance Window",
                senderAddress = "dba@infra.example",
                senderName = "Database Ops",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(27, ChronoUnit.DAYS),
                archivedAt = now.minus(27, ChronoUnit.DAYS),
                sizeBytes = 64_200,
                storagePath = "mock/12.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Concurrent REINDEX scheduled Sunday 02:00 UTC (~3 min read-only window); offline mobile readers unaffected.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Concurrent index maintenance will run without interrupting cached offline reading on clients.</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-13"),
                sourceId = personalSourceId,
                subject = "E-Book Order Receipt: Kotlin Coroutines in Practice",
                senderAddress = "orders@books.example",
                senderName = "Cloud Books",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(31, ChronoUnit.DAYS),
                archivedAt = now.minus(31, ChronoUnit.DAYS),
                sizeBytes = 81_920,
                storagePath = "mock/13.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Thank you for your purchase. Your EPUB checksum and digital receipt are attached.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Your e-book order is complete. Please find your PDF receipt attached.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-7",
                        filename = "receipt-202611.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 74_240,
                        storagePath = "mock/att-7.pdf",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-14"),
                sourceId = workSourceId,
                subject = "Accessibility & TalkBack Focus Audit Results",
                senderAddress = "qa@studio.example",
                senderName = "QA Team",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(35, ChronoUnit.DAYS),
                archivedAt = now.minus(35, ChronoUnit.DAYS),
                sizeBytes = 110_500,
                storagePath = "mock/14.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "At 200% font scale, mail rows, filter touch targets, and settings lists all meet 48dp accessibility targets.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Accessibility verification passed; every interactive target meets or exceeds 48dp.</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-15"),
                sourceId = personalSourceId,
                subject = "Camera Sensor Cleaning Appointment Confirmed",
                senderAddress = "service@camera.example",
                senderName = "Optics Service Center",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(40, ChronoUnit.DAYS),
                archivedAt = now.minus(40, ChronoUnit.DAYS),
                sizeBytes = 42_000,
                storagePath = "mock/15.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Your sensor cleaning and lens calibration appointment (#CM-8821) is confirmed.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Booking #CM-8821 is confirmed. Please contact us 24 hours in advance to reschedule.</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-16"),
                sourceId = workSourceId,
                subject = "Re: Plaintext EML & Attachment Export Notice Copy",
                senderAddress = "legal@company.example",
                senderName = "Compliance & Legal",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(44, ChronoUnit.DAYS),
                archivedAt = now.minus(44, ChronoUnit.DAYS),
                sizeBytes = 58_900,
                storagePath = "mock/16.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Approved the confirmation warning copy for exporting plaintext attachments and archived EML files.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>The export warning copy is approved and clearly states that exported plaintext copies leave encrypted storage.</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-17"),
                sourceId = personalSourceId,
                subject = "Monthly Digest: SQLite WAL & SQLCipher Tuning",
                senderAddress = "digest@systems.example",
                senderName = "Systems Monthly",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(49, ChronoUnit.DAYS),
                archivedAt = now.minus(49, ChronoUnit.DAYS),
                sizeBytes = 175_300,
                storagePath = "mock/17.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Exploring SQLCipher page sizing, FTS5 indexing, and WAL checkpoint tuning for fast cold starts.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Thoughtful WAL checkpoint scheduling noticeably reduces mobile cold-start read latency.</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-18"),
                sourceId = workSourceId,
                subject = "Client Certificate Rotation Drill (2026 H2)",
                senderAddress = "pki@infra.example",
                senderName = "PKI Administration",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(54, ChronoUnit.DAYS),
                archivedAt = now.minus(54, ChronoUnit.DAYS),
                sizeBytes = 89_600,
                storagePath = "mock/18.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Rotating PKCS#12 certificates for the same user identity preserved all read records and encrypted cache.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Certificate rotation completed with zero data loss and full cache retention.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-8",
                        filename = "mtls-rotation-report.txt",
                        mimeType = "text/plain",
                        sizeBytes = 12_288,
                        storagePath = "mock/att-8.txt",
                    ),
                ),
            ),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-19"),
                sourceId = personalSourceId,
                subject = "Online Check-In Now Open (Flight MU5101)",
                senderAddress = "checkin@airline.example",
                senderName = "Airline Travel Desk",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(60, ChronoUnit.DAYS),
                archivedAt = now.minus(60, ChronoUnit.DAYS),
                sizeBytes = 53_100,
                storagePath = "mock/19.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Online check-in is open for flight MU5101. Select your seat and view gate updates anytime.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Have a great flight! Your mobile boarding pass is ready before departure.</p>
                </body></html>
            """.trimIndent(),
        ),
        MockMailFixture(
            summary = MailSummary(
                key = MailKey(mockIdentity, "mock-20"),
                sourceId = workSourceId,
                subject = "Annual Archive Capacity Plan & Retention Policy",
                senderAddress = "storage@archive.example",
                senderName = "Archive Storage Team",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(66, ChronoUnit.DAYS),
                archivedAt = now.minus(66, ChronoUnit.DAYS),
                sizeBytes = 312_000,
                storagePath = "mock/20.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Projected 180 GB growth next year with 1.6x deduplication across cold/hot storage tiers.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Attached are the annual archive capacity forecast and recommended mobile prefetch defaults.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-9",
                        filename = "capacity-plan-2027.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 298_496,
                        storagePath = "mock/att-9.pdf",
                    ),
                ),
            ),
        ),
    )

    private fun fixtureById(id: String): MockMailFixture? = mockMails.firstOrNull { it.summary.key.id == id }

    private fun createMockOtpMailFixture(sequence: Int, targetSourceId: String): MockMailFixture {
        val code = "%06d".format((482916 + (sequence - 1) * 13729) % 1_000_000)
        val arrivedAt = Instant.now()
        return when (locale) {
            DebugMockLocale.ZH -> MockMailFixture(
                summary = MailSummary(
                    key = MailKey(mockIdentity, "mock-otp-$sequence"),
                    sourceId = targetSourceId,
                    subject = "登录验证码：$code（5 分钟内有效）",
                    senderAddress = "security@auth.example",
                    senderName = "安全验证中心",
                    recipients = listOf("me@work.example"),
                    sentAt = arrivedAt,
                    archivedAt = arrivedAt,
                    sizeBytes = 6_144,
                    storagePath = "mock/otp-$sequence.eml",
                    attachments = AttachmentPresence.NO,
                    completeness = MetadataCompleteness.LIST,
                ),
                preview = "你的本次登录验证码为 $code，5 分钟内有效，请勿向他人泄露。",
                html = """
                    <html><body style="font-family:sans-serif;line-height:1.7;padding:4px 0;">
                    <h3>安全验证中心 · 登录验证码</h3>
                    <p>你正在登录账户，本次一次性验证码为：</p>
                    <p style="font-size:28px;font-weight:700;letter-spacing:6px;margin:12px 0;">$code</p>
                    <p>该验证码 5 分钟内有效。如非本人操作，请忽略此邮件。</p>
                    </body></html>
                """.trimIndent(),
            )
            DebugMockLocale.EN -> MockMailFixture(
                summary = MailSummary(
                    key = MailKey(mockIdentity, "mock-otp-$sequence"),
                    sourceId = targetSourceId,
                    subject = "Your verification code: $code (valid for 5 min)",
                    senderAddress = "security@auth.example",
                    senderName = "Account Security",
                    recipients = listOf("me@work.example"),
                    sentAt = arrivedAt,
                    archivedAt = arrivedAt,
                    sizeBytes = 6_144,
                    storagePath = "mock/otp-$sequence.eml",
                    attachments = AttachmentPresence.NO,
                    completeness = MetadataCompleteness.LIST,
                ),
                preview = "Use verification code $code to finish signing in. Expires in 5 minutes.",
                html = """
                    <html><body style="font-family:sans-serif;line-height:1.7;padding:4px 0;">
                    <h3>Account Security · Verification Code</h3>
                    <p>Use the one-time verification code below to finish signing in:</p>
                    <p style="font-size:28px;font-weight:700;letter-spacing:6px;margin:12px 0;">$code</p>
                    <p>This code expires in 5 minutes. If you did not request it, you can safely ignore this email.</p>
                    </body></html>
                """.trimIndent(),
            )
        }
    }

    private val settingsState = MutableStateFlow(
        SettingsSnapshot(
            prefetch = PrefetchPolicy(),
            appearance = Appearance(),
            cacheLimitBytes = 512 * MIB,
            revision = 1,
        ),
    )

    private val readRecords = MutableStateFlow<Map<String, ReadRecordEntity>>(emptyMap())
    private var readCounter = 0L

    private val allowedImages = MutableStateFlow(
        setOf("newsletter@design.example", "updates@studio.example"),
    )

    private var usedBytes = 186 * MIB
    private var cacheGeneration = 1L

    private var savedConnection: SavedConnection? = SavedConnection(
        identity = mockIdentity,
        baseline = baseline,
        deviceClockFallback = false,
        credentialRecord = "mock_cred_demo",
        certificateRecord = "mock_cert_demo",
    )

    private val session = MutableStateFlow<SessionStamp?>(null)
    private var epoch = 0L

    override val currentSession: StateFlow<SessionStamp?> = session

    override val connectionRepository: ConnectionRepository = object : ConnectionRepository {
        private var rev = 0L
        private val drafts = mutableMapOf<String, DraftSummary>()

        private fun createSummary(id: String, base: String, hasToken: Boolean): DraftSummary {
            val normalized = normalizeApiBase(base).toString()
            return DraftSummary(DraftHandle(id), ++rev, normalized, hasToken, null).also { drafts[id] = it }
        }

        override suspend fun createDraft(apiBase: String, token: String) =
            createSummary("d-${drafts.size}", apiBase, token.isNotEmpty())

        override suspend fun createDraftFromSaved(apiBase: String?, token: String?, keepCertificate: Boolean) =
            createSummary("d-${drafts.size}", apiBase ?: savedConnection?.identity?.apiBase ?: mockIdentity.apiBase, true)

        override suspend fun updateDraft(draftId: String, apiBase: String, token: String) =
            createSummary(draftId, apiBase, token.isNotEmpty() || drafts[draftId]?.hasToken == true)

        override suspend fun draft(draftId: String) = drafts.getValue(draftId)
        override suspend fun savedCertificateSummary(): CertificateSummary? = savedConnection?.let { mockCertificate }
        override suspend fun discardDraft(draftId: String) {
            drafts.remove(draftId)
        }

        override suspend fun inspectPkcs12(draftId: String, input: InputStream, password: CharArray): List<CertificateOption> =
            throw AppFailureException(AppFailure.ClientTlsUncertain)

        override suspend fun importPkcs12(draftId: String, input: InputStream, password: CharArray, alias: String): DraftSummary =
            throw AppFailureException(AppFailure.ClientTlsUncertain)

        override suspend fun clearCertificate(draftId: String) = drafts.getValue(draftId)

        override suspend fun test(draftId: String): VerifiedConnection {
            val d = drafts.getValue(draftId)
            return VerifiedConnection(
                draftId = draftId,
                revision = d.revision,
                identity = IdentityKey(d.apiBase, mockIdentity.userId),
                capabilities = ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.AVAILABLE),
                baselineCandidate = baseline,
                deviceClockFallback = false,
            )
        }

        override suspend fun commit(verified: VerifiedConnection, confirmIdentityChange: Boolean): SavedConnection {
            val old = savedConnection
            if (old != null && old.identity != verified.identity && !confirmIdentityChange) {
                throw ConfirmationRequiredException()
            }
            return SavedConnection(
                identity = verified.identity,
                baseline = baseline,
                deviceClockFallback = false,
                credentialRecord = "mock_cred_demo",
                certificateRecord = "mock_cert_demo",
            ).also { savedConnection = it }
        }

        override suspend fun remove(confirm: Boolean) {
            if (!confirm) throw ConfirmationRequiredException()
            savedConnection = null
        }

        override suspend fun resetAfterKeyUnavailable(confirm: Boolean) {
            if (!confirm) throw ConfirmationRequiredException()
            savedConnection = null
        }

        override suspend fun restore(): SavedConnection? = savedConnection
    }

    override val mailRepository: MailRepository = object : MailRepository {
        private val flows = mutableMapOf<ListQuery, MutableStateFlow<MailWindow>>()
        private var activeQuery = ListQuery()

        private fun filter(query: ListQuery): List<MailSummary> {
            val deleted = deletedMockIds.value
            return mockMails
                .map { it.summary }
                .filter { mail ->
                    mail.key.id !in deleted &&
                        (query.sourceIds.isEmpty() || mail.sourceId in query.sourceIds) &&
                        (query.mailbox.isNullOrBlank() || mail.recipients.any { it.contains(query.mailbox, ignoreCase = true) })
                }
        }

        override fun list(query: ListQuery): Flow<MailWindow> {
            activeQuery = query
            return flows.getOrPut(query) {
                MutableStateFlow(MailWindow(filter(query), emptySet(), endReached = true, orderingComplete = true))
            }
        }

        override suspend fun loadNext() = Unit

        override suspend fun refresh() {
            val query = activeQuery
            flows.getOrPut(query) {
                MutableStateFlow(MailWindow(emptyList(), emptySet(), endReached = false, orderingComplete = true))
            }.value = MailWindow(filter(query), emptySet(), endReached = true, orderingComplete = true)
        }

        override suspend fun retryFailed() = Unit

        override suspend fun readAllCachedPage(query: ListQuery, limit: Int, offset: Int): MailWindow {
            val filtered = filter(query)
            val slice = filtered.drop(offset).take(limit)
            return MailWindow(
                items = slice,
                failedSources = emptySet(),
                endReached = offset + slice.size >= filtered.size,
                orderingComplete = true,
            )
        }

        override suspend fun lastSyncedAtMillis(): Long = lastMockSyncedAtMillis

        override suspend fun pullNewEmails(
            query: ListQuery,
            onProgress: suspend (RemotePullProgress) -> Unit,
        ): RemotePullResult {
            val targetCount = mockSources.size
            onProgress(RemotePullProgress(phase = RemotePullPhase.LOADING_SOURCES))
            delay(220)
            onProgress(
                RemotePullProgress(
                    phase = RemotePullPhase.TRIGGERING_SOURCES,
                    targetCount = targetCount,
                ),
            )
            delay(280)
            onProgress(
                RemotePullProgress(
                    phase = RemotePullPhase.WAITING_REMOTE_SYNC,
                    targetCount = targetCount,
                    triggeredCount = targetCount,
                    completedCount = 0,
                ),
            )
            delay(420)
            onProgress(
                RemotePullProgress(
                    phase = RemotePullPhase.WAITING_REMOTE_SYNC,
                    targetCount = targetCount,
                    triggeredCount = targetCount,
                    completedCount = (targetCount - 1).coerceAtLeast(1),
                ),
            )
            delay(360)
            onProgress(
                RemotePullProgress(
                    phase = RemotePullPhase.WAITING_REMOTE_SYNC,
                    targetCount = targetCount,
                    triggeredCount = targetCount,
                    completedCount = targetCount,
                ),
            )
            onProgress(
                RemotePullProgress(
                    phase = RemotePullPhase.REFRESHING_MAILS,
                    targetCount = targetCount,
                    triggeredCount = targetCount,
                    completedCount = targetCount,
                ),
            )
            delay(180)
            val targetSourceId = query.sourceIds.firstOrNull() ?: workSourceId
            val freshFixture = createMockOtpMailFixture(++mockPullCounter, targetSourceId)
            mockMailsState.update { current -> listOf(freshFixture) + current }
            lastMockSyncedAtMillis = System.currentTimeMillis()
            flows.getOrPut(query) {
                MutableStateFlow(MailWindow(emptyList(), emptySet(), endReached = false, orderingComplete = true))
            }
            flows.forEach { (trackedQuery, flow) ->
                flow.value = MailWindow(filter(trackedQuery), emptySet(), endReached = true, orderingComplete = true)
            }
            return RemotePullResult(
                status = RemotePullStatus.COMPLETED,
                triggeredCount = targetCount,
                alreadySyncingCount = 0,
                completedCount = targetCount,
                failedTriggerCount = 0,
                skippedCount = 0,
                localRefreshSucceeded = true,
            )
        }

        override suspend fun deleteMails(mailIds: List<String>): BatchDeleteResult {
            val unique = mailIds.filter { it.isNotBlank() }.toSet()
            if (unique.isEmpty()) return BatchDeleteResult(emptySet(), emptyMap())
            deletedMockIds.update { it + unique }
            mockReadStateStore.deleteByMailIds(unique)
            flows.forEach { (query, flow) ->
                flow.value = MailWindow(filter(query), emptySet(), endReached = true, orderingComplete = true)
            }
            return BatchDeleteResult(deletedIds = unique, failedById = emptyMap())
        }

        override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime =
            throw AppFailureException(AppFailure.Network)
    }

    override val searchRepository: SearchRepository = object : SearchRepository {
        override suspend fun search(query: SearchQuery, scope: SearchScope): SearchResult {
            val needle = query.keywords.trim()
            val deleted = deletedMockIds.value
            val matched = mockMails
                .filter { fixture ->
                    val s = fixture.summary
                    if (s.key.id in deleted) return@filter false
                    val matchKeyword = needle.isEmpty() ||
                        (s.subject?.contains(needle, ignoreCase = true) == true) ||
                        (s.senderName?.contains(needle, ignoreCase = true) == true) ||
                        (s.senderAddress?.contains(needle, ignoreCase = true) == true) ||
                        fixture.preview.contains(needle, ignoreCase = true)
                    val matchSource = query.sources.isEmpty() || s.sourceId in query.sources
                    val matchAttachment = query.hasAttachments != true || s.attachments == AttachmentPresence.YES
                    val matchFrom = query.from.isEmpty() ||
                        query.from.any { f -> s.senderAddress?.contains(f, ignoreCase = true) == true }
                    val matchMailbox = query.mailboxes.isEmpty() ||
                        query.mailboxes.any { mb -> s.recipients.any { it.contains(mb, ignoreCase = true) } }
                    matchKeyword && matchSource && matchAttachment && matchFrom && matchMailbox
                }
                .map { it.summary }
            return SearchResult(SearchPage(matched, matched.size.toLong(), query.page, query.limit), scope)
        }

        override suspend fun facets(field: String, query: String): List<String> {
            val candidates = if (field == "mailboxes") {
                listOf("me@work.example", "me@personal.example", "ui@studio.example")
            } else {
                mockMails.mapNotNull { it.summary.senderAddress }.distinct()
            }
            return candidates.filter { query.isBlank() || it.contains(query, ignoreCase = true) }
        }
    }

    override val bodyRepository: BodyRepository = object : BodyRepository {
        override suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle {
            val fixture = fixtureById(key.id) ?: mockMails.first()
            val summary = fixture.summary
            val htmlBytes = fixture.html.toByteArray()
            return BodyHandle(
                key = key,
                headers = MailHeaders(
                    from = listOf(Mailbox(summary.senderAddress ?: "demo@mail.example", summary.senderName)),
                    to = summary.recipients.map { Mailbox(it, null) },
                    cc = emptyList(),
                    bcc = emptyList(),
                    subject = summary.subject,
                    sentAt = summary.sentAt,
                ),
                manifestId = "mock-manifest-${key.id}",
                attachments = fixture.attachments,
                hasHtml = true,
                hasText = false,
                externalImages = fixture.externalImages.mapValues { it.value.toHttpUrl() },
                cacheGeneration = cacheGeneration,
                openHtmlStream = { ByteArrayInputStream(htmlBytes) },
                openTextStream = null,
                cidProviders = emptyMap(),
                pin = object : CachePin {
                    override val key: MailKey = key
                    override fun close() = Unit
                },
            )
        }
    }

    override val attachmentRepository: AttachmentRepository = object : AttachmentRepository {
        override suspend fun obtain(key: MailKey, ref: AttachmentRef): CachedAttachment =
            throw AppFailureException(AppFailure.Network)
    }

    override val attachmentExporter: AttachmentExporter = object : AttachmentExporter {
        override suspend fun save(key: MailKey, ref: AttachmentRef, target: Uri): SaveResult = SaveResult.SAVED
        override suspend fun saveEml(key: MailKey, target: Uri): SaveResult = SaveResult.SAVED
    }

    override val shareLeaseStore: ShareLeaseStore = object : ShareLeaseStore {
        override suspend fun grant(
            key: MailKey,
            objectId: ObjectId,
            displayName: String,
            mimeType: String?,
            plaintextBytes: Long?,
        ): Uri = Uri.parse("content://moe.flinty.oamail.debug/mock")

        override suspend fun revoke(uri: Uri) = Unit
        override suspend fun revokeIdentity(identity: IdentityKey) = Unit
    }

    override val prefetchScheduler: PrefetchScheduler = object : PrefetchScheduler {
        override suspend fun reconcile(stamp: SessionStamp, settings: SettingsSnapshot) = Unit
        override suspend fun trigger(stamp: SessionStamp, reason: TriggerReason) = Unit
        override suspend fun cancel(identity: IdentityKey) = Unit
    }

    private val mockNetworkSnapshot = NetworkSnapshot(
        connected = true,
        validated = true,
        wifi = true,
        metered = false,
    )
    override val networkEligibilityProvider: NetworkEligibilityProvider = object : NetworkEligibilityProvider {
        override fun currentSnapshot(): NetworkSnapshot = mockNetworkSnapshot
        override fun observe(): Flow<NetworkSnapshot> = flowOf(mockNetworkSnapshot)
    }

    private val mockReadStateStore = object : ReadStateStore {
        override suspend fun markSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
            val existing = readRecords.value[key.id]
            if (resolveReadStatus(facts, baseline, existing?.read) != ReadStatus.UNREAD) return null
            val version = ++readCounter
            readRecords.update { it + (key.id to ReadRecordEntity(key.id, version, read = true)) }
            return UndoReadToken(key, version, existing, ReadStatus.READ)
        }

        override suspend fun toggleSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
            val existing = readRecords.value[key.id]
            val current = resolveReadStatus(facts, baseline, existing?.read)
            val targetRead = current == ReadStatus.UNREAD
            val targetStatus = if (targetRead) ReadStatus.READ else ReadStatus.UNREAD
            val version = ++readCounter
            readRecords.update { it + (key.id to ReadRecordEntity(key.id, version, read = targetRead)) }
            return UndoReadToken(key, version, existing, targetStatus)
        }

        override suspend fun markOpened(key: MailKey) {
            val version = ++readCounter
            readRecords.update { it + (key.id to ReadRecordEntity(key.id, version, read = true)) }
        }

        override suspend fun undo(token: UndoReadToken): Boolean {
            val current = readRecords.value[token.key.id] ?: return false
            if (current.version != token.appliedVersion) return false
            readRecords.update { map ->
                val previous = token.previous
                if (previous == null) map - token.key.id else map + (token.key.id to previous)
            }
            return true
        }

        override fun observe(key: MailKey, facts: ReadFacts): Flow<ReadStatus> =
            readRecords.map { resolveReadStatus(facts, baseline, it[key.id]?.read) }

        override suspend fun setReadBatch(
            items: List<Pair<MailKey, ReadFacts>>,
            read: Boolean,
        ): BatchUndoReadToken? {
            val deduped = LinkedHashMap<String, Pair<MailKey, ReadFacts>>()
            items.forEach { (key, facts) -> deduped.putIfAbsent(key.id, key to facts) }
            val targetStatus = if (read) ReadStatus.READ else ReadStatus.UNREAD
            val current = readRecords.value
            val pending = deduped.values.filter { (key, facts) ->
                resolveReadStatus(facts, baseline, current[key.id]?.read) != targetStatus
            }
            if (pending.isEmpty()) return null
            val version = ++readCounter
            val entries = ArrayList<UndoReadToken>(pending.size)
            val updates = HashMap<String, ReadRecordEntity>(pending.size)
            for ((key, _) in pending) {
                val previous = current[key.id]
                updates[key.id] = ReadRecordEntity(key.id, version, read = read)
                entries += UndoReadToken(key, version, previous, targetStatus)
            }
            readRecords.update { it + updates }
            return BatchUndoReadToken(entries, targetStatus)
        }

        override suspend fun undoBatch(token: BatchUndoReadToken): Int {
            var restored = 0
            readRecords.update { map ->
                val mutable = map.toMutableMap()
                for (entry in token.entries) {
                    val existing = mutable[entry.key.id] ?: continue
                    if (existing.version != entry.appliedVersion) continue
                    val previous = entry.previous
                    if (previous == null) mutable.remove(entry.key.id) else mutable[entry.key.id] = previous
                    restored++
                }
                mutable
            }
            return restored
        }

        override fun observeOverrides(): Flow<Map<String, Boolean>> =
            readRecords.map { map -> map.mapValues { it.value.read } }

        override fun resolveStatus(facts: ReadFacts, overrideRead: Boolean?): ReadStatus =
            resolveReadStatus(facts, baseline, overrideRead)

        override suspend fun deleteByMailIds(mailIds: Collection<String>) {
            if (mailIds.isEmpty()) return
            readRecords.update { it - mailIds.toSet() }
        }
    }

    private val mockImagePermissionStore = object : ImagePermissionStore {
        override val allowed: StateFlow<Set<String>> = allowedImages
        override suspend fun allow(sender: String) {
            allowedImages.update { it + normalizeSenderAddress(sender) }
        }

        override suspend fun revoke(sender: String) {
            allowedImages.update { it - normalizeSenderAddress(sender) }
        }
    }

    private val mockSettingsRepository = object : SettingsRepository {
        override fun observe(): Flow<SettingsSnapshot> = settingsState

        override suspend fun updatePrefetch(policy: PrefetchPolicy) {
            validatePolicy(policy, settingsState.value.cacheLimitBytes)
            settingsState.update { it.copy(prefetch = policy, revision = it.revision + 1) }
        }

        override suspend fun updateAppearance(appearance: Appearance) {
            settingsState.update { it.copy(appearance = appearance) }
        }
    }

    private val mockCacheMaintenance = object : CacheMaintenance {
        override suspend fun previewLimit(bytes: Long) = LimitChangePreview(
            requestedBytes = bytes,
            reclaimBytes = (usedBytes - bytes).coerceAtLeast(0),
            generation = cacheGeneration,
        )

        override suspend fun applyLimit(preview: LimitChangePreview, confirmed: Boolean): LimitChangeResult {
            check(confirmed)
            usedBytes = usedBytes.coerceAtMost(preview.requestedBytes)
            cacheGeneration++
            settingsState.update { it.copy(cacheLimitBytes = preview.requestedBytes) }
            return LimitChangeResult.APPLIED
        }

        override suspend fun clearAttachments(): ClearAttachmentsResult {
            val reclaimed = (usedBytes - 48 * MIB).coerceAtLeast(0)
            usedBytes -= reclaimed
            return ClearAttachmentsResult(reclaimedBytes = reclaimed, embeddedBytesNotReclaimable = 6 * MIB)
        }

        override suspend fun clearMailCache() {
            usedBytes = 12 * MIB
        }
    }

    override val externalImagePolicy: ExternalImagePolicy = ExternalImagePolicy(
        allowedSendersFlow = mockImagePermissionStore.allowed,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )

    private val services = object : IdentityServices {
        override val identity: IdentityKey get() = savedConnection?.identity ?: mockIdentity
        override val settingsRepository: SettingsRepository = mockSettingsRepository
        override val readStateStore: ReadStateStore = mockReadStateStore
        override val imagePermissionStore: ImagePermissionStore = mockImagePermissionStore
        override val cacheMaintenance: CacheMaintenance = mockCacheMaintenance
        override val prefetchStatus: Flow<PrefetchStatusSnapshot> = MutableStateFlow(
            PrefetchStatusSnapshot(
                PrefetchResult(
                    completed = 24,
                    skipped = 3,
                    failed = 0,
                    pauseReason = PauseReason.NONE,
                    lastSuccess = now.minus(12, ChronoUnit.MINUTES),
                ),
            ),
        )

        override suspend fun cacheUsage(): CacheUsage {
            val db = 18 * MIB
            val temp = 4 * MIB
            val content = (usedBytes - db - temp).coerceAtLeast(0)
            return CacheUsage(
                database = db,
                content = content,
                temporary = temp,
                reserved = 0,
                limit = settingsState.value.cacheLimitBytes,
            )
        }

        override suspend fun sources(): List<SourceSummary> = mockSources
        override suspend fun previews(ids: List<String>): Map<String, String> =
            ids.mapNotNull { id -> fixtureById(id)?.preview?.let { id to it } }.toMap()
    }

    override suspend fun startSession(triggerAppStart: Boolean): SessionStamp? {
        val saved = connectionRepository.restore() ?: return null.also { session.value = null }
        return SessionStamp(saved.identity, ++epoch).also { session.value = it }
    }

    override suspend fun identityServices(identity: IdentityKey): IdentityServices = services

    override suspend fun openReadingSession(key: MailKey): ReadingSession {
        val handle = bodyRepository.ensureBody(key, FetchPriority.FOREGROUND)
        return ReadingSession(
            bodyHandle = handle,
            readStateStore = mockReadStateStore,
            cacheBackend = object : ReadingCacheBackend {
                override suspend fun isReadyForGeneration(
                    stamp: SessionStamp,
                    mailId: String,
                    expectedGeneration: Long,
                ): Boolean = true

                override suspend fun markCacheOpened(
                    stamp: SessionStamp,
                    mailId: String,
                    expectedGeneration: Long,
                    lastAccessMillis: Long,
                ) = Unit
            },
            currentStamp = { session.value ?: SessionStamp(mockIdentity, 0) },
        )
    }
}

private data class MockMailFixture(
    val summary: MailSummary,
    val preview: String,
    val html: String,
    val attachments: List<AttachmentRef> = emptyList(),
    val externalImages: Map<String, String> = emptyMap(),
)
