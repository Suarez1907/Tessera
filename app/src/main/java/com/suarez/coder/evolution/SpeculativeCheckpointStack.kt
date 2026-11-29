package com.suarez.coder.evolution

import com.suarez.coder.tools.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * Monotonik Hata Rollback Yığını (Speculative Checkpoint Stack).
 *
 * Küçük/ücretsiz modelin her düzenlemesi ÖNCESİNDE:
 *   - Dokunulan dosyaların anlık kopyasını (path -> content)
 *   - Mevcut derleme/hata sayısını (errorsBefore)
 * kaydeder.
 *
 * Düzenleme SONRASI ön-kontrol veya derleme hatası sayısı arttıysa
 * (errorsAfter > errorsBefore), dosyaları otomatik son temiz noktaya
 * geri alır (rollback) ve modele hangi değişikliğin hatayı artırdığını
 * tek satırda bildirir.
 *
 * Bu mekanizma "ölüm sarmalını" (death spiral) engeller: model aynı
 * hatayı tekrar tekrar üretip dosyayı bozamaz, çünkü her bozma anında
 * otomatik geri alınır.
 */
class SpeculativeCheckpointStack(
    private val repoRoot: File,
    private val toolRegistry: ToolRegistry? = null,
) {
    /** Tek bir checkpoint kaydı. */
    data class Checkpoint(
        val id: Int,
        val timestamp: Long,
        val fileSnapshots: Map<String, String>,  // path -> content before edit
        val errorsBefore: Int,
        val changedPaths: List<String>,
    )

    /** Rollback sonucu. */
    data class RollbackResult(
        val rolledBack: Boolean,
        val message: String,
        val restoredFiles: List<String> = emptyList(),
    )

    private val checkpoints = mutableListOf<Checkpoint>()
    private var nextId = 1
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Yeni bir checkpoint oluşturur: verilen dosyaların mevcut içeriklerini
     * ve şu anki hata sayısını kaydeder.
     *
     * @param changedPaths Düzenlenecek dosya yolları
     * @param errorsBefore Mevcut derleme/hata sayısı
     * @return Oluşturulan checkpoint ID'si
     */
    suspend fun push(changedPaths: List<String>, errorsBefore: Int): Int {
        val snapshots = mutableMapOf<String, String>()
        for (path in changedPaths) {
            val file = File(repoRoot, path)
            if (file.exists()) {
                snapshots[path] = file.readText()
            }
        }
        val cp = Checkpoint(
            id = nextId++,
            timestamp = System.currentTimeMillis(),
            fileSnapshots = snapshots.toMap(),
            errorsBefore = errorsBefore,
            changedPaths = changedPaths.toList(),
        )
        checkpoints.add(cp)
        // Yığın büyümesini sınırla (son 50 checkpoint yeterli)
        if (checkpoints.size > 50) checkpoints.removeAt(0)
        return cp.id
    }

    /**
     * Düzenleme sonrası kontrol: errorsAfter > errorsBefore ise rollback yapar.
     *
     * @param checkpointId push() dönen ID
     * @param errorsAfter Düzenleme sonrası hata sayısı
     * @return RollbackResult: rolledBack=true ise dosyalar geri alındı
     */
    suspend fun checkAndRollback(checkpointId: Int, errorsAfter: Int): RollbackResult {
        val cp = checkpoints.firstOrNull { it.id == checkpointId }
            ?: return RollbackResult(false, "Checkpoint bulunamadı: $checkpointId")

        if (errorsAfter <= cp.errorsBefore) {
            // Hata artmadıysa checkpoint'i temizle (başarılı düzenleme)
            checkpoints.remove(cp)
            return RollbackResult(false, "Hata artmadı (${cp.errorsBefore} -> $errorsAfter), checkpoint serbest.")
        }

        // Hata arttı: rollback yap
        val restored = mutableListOf<String>()
        for ((path, content) in cp.fileSnapshots) {
            val file = File(repoRoot, path)
            file.writeText(content)
            restored.add(path)
        }

        // Hangi dosya değişikliği hatayı artırdığını tek satırda belirle
        val culprit = identifyCulprit(cp, errorsAfter)
        val msg = "ROLLBACK: hata ${cp.errorsBefore} -> $errorsAfter arttığı için ${restored.size} dosya geri alındı. $culprit"

        // Checkpoint'i yığından çıkar (eski durum geri yüklendi)
        checkpoints.remove(cp)

        return RollbackResult(true, msg, restored)
    }

    /**
     * Hangi dosya değişikliğinin hatayı artırdığını tek satırda tahmin eder.
     * Basit heuristik: snapshot'tan sonraki içerik ile önceki içerik arasındaki
     * diff büyüklüğüne (satır sayısı) bakar.
     */
    private fun identifyCulprit(cp: Checkpoint, errorsAfter: Int): String {
        var maxDiff = 0
        var culpritPath = cp.changedPaths.firstOrNull() ?: "?"
        for (path in cp.changedPaths) {
            val before = cp.fileSnapshots[path] ?: ""
            val file = File(repoRoot, path)
            val after = if (file.exists()) file.readText() else ""
            val diffLines = after.lines().size - before.lines().size
            if (diffLines > maxDiff) {
                maxDiff = diffLines
                culpritPath = path
            }
        }
        return "Şüpheli: $culpritPath (diff ~$maxDiff satır, hata +${errorsAfter - cp.errorsBefore})"
    }

    /** Mevcut checkpoint sayısını döndürür. */
    fun size(): Int = checkpoints.size

    /** Tüm checkpoint'leri temizler. */
    fun clear() { checkpoints.clear() }

    /** En son checkpoint'i döndürür (debug için). */
    fun peek(): Checkpoint? = checkpoints.lastOrNull()

    companion object {
        /** Hata sayısını hızlıca hesaplamak için yardımcı. */
        suspend fun countErrors(toolRegistry: ToolRegistry, repo: String, branch: String): Int {
            // QuickCheck veya SandboxPreflightGate kullanarak hata sayısını al
            // Basit implementasyon: toolRegistry'ye bağlı olarak
            return try {
                // Gerçek implementasyonda QuickCheck çalıştırıp hata sayısını sayarız
                // Şimdilik 0 döndürüyoruz, çağrı yeri override edebilir
                0
            } catch (e: Exception) {
                0
            }
        }
    }
}
