package moe.flinty.oamail.state

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import moe.flinty.oamail.core.IdentityKey

interface SettingsRepository {
    fun observe(): Flow<SettingsSnapshot>
    suspend fun updatePrefetch(policy: PrefetchPolicy)
    suspend fun updateAppearance(appearance: Appearance)
}

class DefaultSettingsRepository(
    val identity: IdentityKey,
    private val database: UserStateDatabase,
    private val onPrefetchPolicyChanged: suspend (SettingsSnapshot) -> Unit = {},
) : SettingsRepository {
    private val preferencesDao = database.preferencesDao()
    private val cachePolicyDao = database.cachePolicyDao()

    override fun observe(): Flow<SettingsSnapshot> = combine(
        preferencesDao.observe(),
        cachePolicyDao.observe(),
    ) { prefs, cachePolicy ->
        toSnapshot(
            prefs = prefs ?: PreferencesEntity(),
            cachePolicy = cachePolicy ?: CachePolicyEntity(),
        )
    }.distinctUntilChanged()

    override suspend fun updatePrefetch(policy: PrefetchPolicy) {
        val updatedSnapshot = withContext(Dispatchers.IO) {
            database.withTransaction {
                val cachePolicy = cachePolicyDao.get() ?: CachePolicyEntity().also {
                    cachePolicyDao.insertIfAbsent(it)
                }
                validatePolicy(policy, cachePolicy.limitBytes)
                val current = preferencesDao.get() ?: PreferencesEntity().also {
                    preferencesDao.insertIfAbsent(it)
                }
                val nextRevision = Math.incrementExact(current.revision)
                val nextEntity = current.copy(
                    prefetchEnabled = policy.enabled,
                    prefetchDays = policy.days,
                    prefetchCount = policy.count,
                    prefetchMaxMimeMb = policy.maxMimeMb,
                    prefetchWifiOnly = policy.wifiOnly,
                    prefetchIntervalMinutes = policy.intervalMinutes,
                    revision = nextRevision,
                )
                preferencesDao.upsert(nextEntity)
                toSnapshot(nextEntity, cachePolicy)
            }
        }
        onPrefetchPolicyChanged(updatedSnapshot)
    }

    override suspend fun updateAppearance(appearance: Appearance) {
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val current = preferencesDao.get() ?: PreferencesEntity().also {
                    preferencesDao.insertIfAbsent(it)
                }
                val nextEntity = current.copy(
                    themeMode = appearance.theme.name,
                    dynamicColor = appearance.dynamicColor,
                    readingDensity = appearance.density.name,
                )
                preferencesDao.upsert(nextEntity)
            }
        }
    }

    override fun toString(): String = "DefaultSettingsRepository(redacted)"

    companion object {
        internal fun PreferencesEntity.toPrefetchPolicy(): PrefetchPolicy = PrefetchPolicy(
            enabled = prefetchEnabled,
            days = prefetchDays,
            count = prefetchCount,
            maxMimeMb = prefetchMaxMimeMb,
            wifiOnly = prefetchWifiOnly,
            intervalMinutes = prefetchIntervalMinutes,
        )

        internal fun PreferencesEntity.toAppearance(): Appearance = Appearance(
            theme = runCatching { ThemeMode.valueOf(themeMode) }.getOrDefault(ThemeMode.SYSTEM),
            dynamicColor = dynamicColor,
            density = runCatching { ReadingDensity.valueOf(readingDensity) }.getOrDefault(ReadingDensity.COMPACT),
        )

        internal fun toSnapshot(
            prefs: PreferencesEntity,
            cachePolicy: CachePolicyEntity,
        ): SettingsSnapshot = SettingsSnapshot(
            prefetch = prefs.toPrefetchPolicy(),
            appearance = prefs.toAppearance(),
            cacheLimitBytes = cachePolicy.limitBytes,
            revision = prefs.revision,
        )
    }
}
