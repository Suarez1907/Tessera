package com.suarez.coder.memory

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/**
 * C++ native `SIGABRT` çökme koruyucusu.
 *
 * - İzole `:litert` süreci native başlatma/çıkarım yapmadan hemen önce `litert_probe_in_progress.flag`
 *   dosyasını `fsync` ile diske yazar.
 * - İşlem hatasız tamamlanırsa flag temizlenir.
 * - Süreç native `SIGABRT` ile ani ölürse flag diskte kalır; sonraki çağrıda `litert_crash_guard.json`
 *   kaydına terfi ettirilir ve aynı APK sürümü + aynı model dosyası için `:litert` süreci tekrar
 *   otomatik başlatılmaz (ana Tessera süreci VPS / BM25 yedeğinde kalır).
 */
class LiteRtCrashGuard(
    private val stateDir: File,
    private val appVersionCode: Long = 1L,
) {
    private val probeFlagFile = File(stateDir, PROBE_FLAG_FILE_NAME)
    private val crashGuardFile = File(stateDir, CRASH_GUARD_FILE_NAME)
    private val lock = Any()

    data class CrashRecord(
        val modelPath: String,
        val modelSize: Long,
        val modelModified: Long,
        val appVersionCode: Long,
        val reason: String,
        val crashedAtMs: Long,
    )

    fun beginProbe(modelFile: File, action: String) {
        synchronized(lock) {
            runCatching { stateDir.mkdirs() }
            val json = JSONObject()
                .put("modelPath", modelFile.absolutePath)
                .put("modelSize", modelFile.length())
                .put("modelModified", modelFile.lastModified())
                .put("appVersionCode", appVersionCode)
                .put("action", action)
                .put("startedAtMs", System.currentTimeMillis())
                .toString()
            writeSync(probeFlagFile, json)
        }
    }

    fun finishProbeSuccess() {
        synchronized(lock) {
            runCatching {
                if (probeFlagFile.exists()) probeFlagFile.delete()
            }
        }
    }

    fun recordNativeCrash(
        modelFile: File,
        reason: String = DEFAULT_CRASH_MESSAGE,
    ): CrashRecord {
        synchronized(lock) {
            runCatching { stateDir.mkdirs() }
            val record = CrashRecord(
                modelPath = modelFile.absolutePath,
                modelSize = modelFile.length(),
                modelModified = modelFile.lastModified(),
                appVersionCode = appVersionCode,
                reason = reason.ifBlank { DEFAULT_CRASH_MESSAGE },
                crashedAtMs = System.currentTimeMillis(),
            )
            writeCrashRecord(record)
            runCatching {
                if (probeFlagFile.exists()) probeFlagFile.delete()
            }
            return record
        }
    }

    fun recoverStaleProbeIfNeeded(): CrashRecord? {
        synchronized(lock) {
            if (!probeFlagFile.isFile) return readCrashRecord()
            val obj = runCatching { JSONObject(probeFlagFile.readText()) }.getOrNull()
            val record = CrashRecord(
                modelPath = obj?.optString("modelPath").orEmpty(),
                modelSize = obj?.optLong("modelSize", 0L) ?: 0L,
                modelModified = obj?.optLong("modelModified", 0L) ?: 0L,
                appVersionCode = obj?.optLong("appVersionCode", appVersionCode) ?: appVersionCode,
                reason = DEFAULT_CRASH_MESSAGE,
                crashedAtMs = System.currentTimeMillis(),
            )
            writeCrashRecord(record)
            runCatching { probeFlagFile.delete() }
            return record
        }
    }

    fun blockedReasonFor(modelFile: File): String? {
        synchronized(lock) {
            recoverStaleProbeIfNeeded()
            val rec = readCrashRecord() ?: return null
            if (rec.appVersionCode != appVersionCode) {
                runCatching { crashGuardFile.delete() }
                return null
            }
            if (rec.modelPath.isNotBlank() &&
                (rec.modelPath != modelFile.absolutePath ||
                    rec.modelSize != modelFile.length() ||
                    rec.modelModified != modelFile.lastModified())
            ) {
                runCatching { crashGuardFile.delete() }
                return null
            }
            return rec.reason
        }
    }

    fun activeCrashReason(): String? {
        synchronized(lock) {
            recoverStaleProbeIfNeeded()
            val rec = readCrashRecord() ?: return null
            if (rec.appVersionCode != appVersionCode) {
                runCatching { crashGuardFile.delete() }
                return null
            }
            return rec.reason
        }
    }

    fun isProbeInProgress(): Boolean = synchronized(lock) { probeFlagFile.isFile }

    fun resetBlock() {
        synchronized(lock) {
            runCatching {
                if (probeFlagFile.exists()) probeFlagFile.delete()
                if (crashGuardFile.exists()) crashGuardFile.delete()
            }
        }
    }

    private fun writeCrashRecord(record: CrashRecord) {
        val json = JSONObject()
            .put("modelPath", record.modelPath)
            .put("modelSize", record.modelSize)
            .put("modelModified", record.modelModified)
            .put("appVersionCode", record.appVersionCode)
            .put("reason", record.reason)
            .put("crashedAtMs", record.crashedAtMs)
            .toString()
        writeSync(crashGuardFile, json)
    }

    private fun readCrashRecord(): CrashRecord? {
        if (!crashGuardFile.isFile) return null
        val obj = runCatching { JSONObject(crashGuardFile.readText()) }.getOrNull() ?: return null
        val reason = obj.optString("reason").trim().ifBlank { DEFAULT_CRASH_MESSAGE }
        return CrashRecord(
            modelPath = obj.optString("modelPath"),
            modelSize = obj.optLong("modelSize", 0L),
            modelModified = obj.optLong("modelModified", 0L),
            appVersionCode = obj.optLong("appVersionCode", 0L),
            reason = reason,
            crashedAtMs = obj.optLong("crashedAtMs", 0L),
        )
    }

    private fun writeSync(target: File, content: String) {
        runCatching {
            FileOutputStream(target, false).use { out ->
                out.write(content.toByteArray(StandardCharsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
        }
    }

    companion object {
        const val PROBE_FLAG_FILE_NAME = "litert_probe_in_progress.flag"
        const val CRASH_GUARD_FILE_NAME = "litert_crash_guard.json"
        const val DEFAULT_CRASH_MESSAGE =
            "Native NPU başlatılamadı (izole süreç durdu) — CPU/GPU veya VPS yedeğine geçildi"

        fun resolveAppVersionCode(context: Context): Long {
            return runCatching {
                val pm = context.packageManager
                val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(context.packageName, 0)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pkgInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    pkgInfo.versionCode.toLong()
                }
            }.getOrDefault(1L)
        }
    }
}
