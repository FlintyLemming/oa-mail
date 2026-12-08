package moe.flinty.oamail.core

data class IdentityKey(val apiBase: String, val userId: String)
data class SessionStamp(val identity: IdentityKey, val epoch: Long)
data class MailKey(val identity: IdentityKey, val id: String)
enum class FetchPriority { FOREGROUND, PREFETCH }
