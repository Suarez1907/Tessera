package com.suarez.coder.bots

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Manus Cue: Bot Cüzdan Limiti.
 * Her botun günlük token ve USD harcamasını takip eder; tavana ulaşınca botu duraklatıp
 * grup odasına satır içi `Limit Artır / Durdur` onay kartı düşürür (Qwen/OpenRouter kotasını korur).
 */

/** Most a FREE_ONLY bot may spend per day when it was explicitly bound to a paid model. */
const val FREE_ONLY_PAID_SAFETY_CAP_USD = 0.25

class BotWalletGuard(
    private val file: File? = null,
    private val profileStore: BotProfileStore? = null,
    private val dayKeyProvider: () -> String = { defaultDayKey() },
) {
    enum class LimitKind { NONE, TOKEN_CAP, USD_CAP }

    data class WalletEntry(
        val botId: String,
        val dayKey: String,
        val dailyTokenCap: Long,
        val dailyUsdCap: Double,
        val tokensSpentToday: Long,
        val walletSpentToday: Double,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("botId", botId)
            .put("dayKey", dayKey)
            .put("dailyTokenCap", dailyTokenCap)
            .put("dailyUsdCap", dailyUsdCap)
            .put("tokensSpentToday", tokensSpentToday)
            .put("walletSpentToday", walletSpentToday)

        companion object {

            fun fromJson(obj: JSONObject): WalletEntry = WalletEntry(
                botId = obj.optString("botId"),
                dayKey = obj.optString("dayKey"),
                dailyTokenCap = obj.optLong("dailyTokenCap", BotProfile.DEFAULT_DAILY_TOKEN_CAP),
                dailyUsdCap = obj.optDouble("dailyUsdCap", BotProfile.DEFAULT_DAILY_USD_CAP),
                tokensSpentToday = obj.optLong("tokensSpentToday", 0L),
                walletSpentToday = obj.optDouble("walletSpentToday", 0.0),
            )
        }
    }

    data class WalletVerdict(
        val allowed: Boolean,
        val limitKind: LimitKind = LimitKind.NONE,
        val reason: String = "",
        val tokensSpentToday: Long = 0L,
        val dailyTokenCap: Long = 0L,
        val walletSpentToday: Double = 0.0,
        val dailyUsdCap: Double = 0.0,
    )

    private val inMemory = LinkedHashMap<String, WalletEntry>()

    @Synchronized
    fun stateFor(profile: BotProfile): WalletEntry {
        val safe = profile.sanitized()
        val today = dayKeyProvider()
        val existing = loadAll()[safe.id]
        val baseTokens = if (existing != null && existing.dayKey == today) existing.tokensSpentToday else {
            if (safe.walletDayKey == today) safe.tokensSpentToday else 0L
        }
        val baseUsd = if (existing != null && existing.dayKey == today) existing.walletSpentToday else {
            if (safe.walletDayKey == today) safe.walletSpentToday else 0.0
        }
        val capTokens = if (existing != null && existing.dayKey == today) {
            maxOf(existing.dailyTokenCap, safe.dailyTokenCap)
        } else safe.dailyTokenCap
        val capUsd = if (existing != null && existing.dayKey == today) {
            maxOf(existing.dailyUsdCap, safe.dailyUsdCap)
        } else safe.dailyUsdCap

        return WalletEntry(
            botId = safe.id,
            dayKey = today,
            dailyTokenCap = capTokens,
            dailyUsdCap = if (safe.workerModelPolicy == WorkerModelPolicy.FREE_ONLY) 0.0 else capUsd,
            tokensSpentToday = baseTokens,
            walletSpentToday = baseUsd,
        )
    }

    @Synchronized
    fun check(profile: BotProfile, extraTokens: Long = 0L, extraUsd: Double = 0.0): WalletVerdict {
        val safe = profile.sanitized()
        val entry = stateFor(safe)
        val projectedTokens = entry.tokensSpentToday + extraTokens.coerceAtLeast(0L)
        val projectedUsd = entry.walletSpentToday + extraUsd.coerceAtLeast(0.0)

        if (entry.dailyTokenCap > 0 && (entry.tokensSpentToday >= entry.dailyTokenCap || projectedTokens > entry.dailyTokenCap)) {
            return WalletVerdict(
                allowed = false,
                limitKind = LimitKind.TOKEN_CAP,
                reason = "${safe.handle} günlük token cüzdan tavanına ulaştı ($projectedTokens / ${entry.dailyTokenCap} token).",
                tokensSpentToday = entry.tokensSpentToday,
                dailyTokenCap = entry.dailyTokenCap,
                walletSpentToday = entry.walletSpentToday,
                dailyUsdCap = entry.dailyUsdCap,
            )
        }
        // FREE_ONLY bots should cost nothing; if one is bound to a paid endpoint anyway (an explicit, locked choice),
        // its real spending is still counted and stopped at a small safety cap instead of being unlimited.
        val usdCap = if (safe.workerModelPolicy == WorkerModelPolicy.FREE_ONLY) FREE_ONLY_PAID_SAFETY_CAP_USD else entry.dailyUsdCap
        if (usdCap > 0.0 &&
            (entry.walletSpentToday >= usdCap || projectedUsd > usdCap)
        ) {
            return WalletVerdict(
                allowed = false,
                limitKind = LimitKind.USD_CAP,
                reason = String.format(
                    Locale.US,
                    "%s günlük dolar cüzdan tavanına ulaştı ($%.2f / $%.2f).",
                    safe.handle,
                    projectedUsd,
                    usdCap,
                ),
                tokensSpentToday = entry.tokensSpentToday,
                dailyTokenCap = entry.dailyTokenCap,
                walletSpentToday = entry.walletSpentToday,
                dailyUsdCap = entry.dailyUsdCap,
            )
        }
        return WalletVerdict(
            allowed = true,
            tokensSpentToday = entry.tokensSpentToday,
            dailyTokenCap = entry.dailyTokenCap,
            walletSpentToday = entry.walletSpentToday,
            dailyUsdCap = entry.dailyUsdCap,
        )
    }

    @Synchronized
    fun recordSpend(profile: BotProfile, tokens: Long, usd: Double): WalletEntry {
        val safe = profile.sanitized()
        val cur = stateFor(safe)
        val effectiveUsd = usd.coerceAtLeast(0.0) // real money is counted whatever the policy says
        val updated = cur.copy(
            tokensSpentToday = cur.tokensSpentToday + tokens.coerceAtLeast(0L),
            walletSpentToday = cur.walletSpentToday + effectiveUsd,
        )
        saveEntry(updated)
        profileStore?.let { store ->
            store.get(safe.id)?.let { stored ->
                store.save(
                    stored.copy(
                        dailyTokenCap = updated.dailyTokenCap,
                        dailyUsdCap = updated.dailyUsdCap,
                        tokensSpentToday = updated.tokensSpentToday,
                        walletSpentToday = updated.walletSpentToday,
                        walletDayKey = updated.dayKey,
                    ),
                )
            }
        }
        return updated
    }

    @Synchronized
    fun increaseLimit(
        profile: BotProfile,
        extraUsd: Double = 1.0,
        extraTokens: Long = 100_000L,
    ): WalletEntry {
        val safe = profile.sanitized()
        val cur = stateFor(safe)
        val updated = cur.copy(
            dailyTokenCap = (cur.dailyTokenCap + extraTokens.coerceAtLeast(0L)).coerceAtMost(BotProfile.MAX_DAILY_TOKEN_CAP),
            dailyUsdCap = if (safe.workerModelPolicy == WorkerModelPolicy.FREE_ONLY) {
                0.0
            } else {
                (cur.dailyUsdCap + extraUsd.coerceAtLeast(0.0)).coerceAtMost(BotProfile.MAX_DAILY_USD_CAP)
            },
        )
        saveEntry(updated)
        profileStore?.let { store ->
            store.get(safe.id)?.let { stored ->
                store.save(
                    stored.copy(
                        dailyTokenCap = updated.dailyTokenCap,
                        dailyUsdCap = updated.dailyUsdCap,
                        tokensSpentToday = updated.tokensSpentToday,
                        walletSpentToday = updated.walletSpentToday,
                        walletDayKey = updated.dayKey,
                    ),
                )
            }
        }
        return updated
    }

    /**
     * Günlük limit aşımında görevi duraklatır ve Bot Grup Odası'na `Limit Artır / Durdur` onay kartı bırakır.
     */
    @Synchronized
    fun pauseAndNotifyRoom(
        profile: BotProfile,
        mission: BotMission,
        verdict: WalletVerdict,
        queueStore: BotQueueStore?,
        mailbox: DurableMailbox?,
    ): BotMission {
        val paused = mission.copy(
            status = BotMissionStatus.PAUSED_FOR_USER,
            ownerId = null,
            pauseReason = "[Cüzdan Tavanı] ${verdict.reason}",
            pauseOptions = listOf(OPTION_INCREASE_LIMIT, OPTION_STOP),
            decisionLog = mission.decisionLog + SupervisorDecision(
                type = SupervisorDecisionType.POLICY_BLOCKED,
                summary = verdict.reason,
                violatedRule = BotPolicyGateway.RULE_DAILY_WALLET_CAP,
            ),
            updatedAt = System.currentTimeMillis(),
        )
        queueStore?.update(paused)
        mailbox?.post(
            toBotId = "user",
            fromBotId = profile.id,
            body = "$WALLET_CARD_PREFIX ${verdict.reason} [${OPTION_INCREASE_LIMIT} / $OPTION_STOP]",
            missionId = paused.missionId,
        )
        return paused
    }

    private fun loadAll(): Map<String, WalletEntry> {
        val targetFile = file ?: return inMemory.toMap()
        if (!targetFile.exists() || targetFile.length() == 0L) return inMemory.toMap()
        return runCatching {
            val arr = JSONArray(targetFile.readText())
            val map = LinkedHashMap<String, WalletEntry>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { obj ->
                    val e = WalletEntry.fromJson(obj)
                    if (e.botId.isNotBlank()) map[e.botId] = e
                }
            }
            inMemory.clear()
            inMemory.putAll(map)
            map
        }.getOrElse { inMemory.toMap() }
    }

    private fun saveEntry(entry: WalletEntry) {
        inMemory[entry.botId] = entry
        val targetFile = file ?: return
        val all = loadAll().toMutableMap()
        all[entry.botId] = entry
        targetFile.parentFile?.mkdirs()
        val arr = JSONArray()
        all.values.forEach { arr.put(it.toJson()) }
        val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
        tmp.writeText(arr.toString(2))
        if (!tmp.renameTo(targetFile)) {
            targetFile.writeText(arr.toString(2))
            tmp.delete()
        }
    }

    companion object {
        const val WALLET_CARD_PREFIX = "[CÜZDAN ONAY KARTI]"
        const val OPTION_INCREASE_LIMIT = "Limit Artır"
        const val OPTION_STOP = "Durdur"

        fun defaultDayKey(nowMs: Long = System.currentTimeMillis()): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(nowMs))
        }
    }
}
