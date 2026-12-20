package com.suarez.coder.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.edge.OnDeviceGuardsCoordinator
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.ui.vps.VpsJobFilter
import com.suarez.coder.vps.VpsJobDetail
import com.suarez.coder.vps.VpsJobStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun PersistentVpsRunnerClient.FailureSummary.toVpsFailureSummary(): VpsFailureSummary =
    VpsFailureSummary(
        paragraph = paragraph,
        nextStep = nextStep,
        category = category,
        resumable = resumable,
    )

/**
 * "VPS İşleri" durumu: VPS koşucusundaki aktif + yakın zamanda sonlanmış işler
 * (telefon dışında — MCP/bot — başlatılanlar dahil). Bir işe dokunulunca canlı
 * `/v2/jobs/{id}/events` SSE akışına bağlanır ve `pause` / `resume` / `cancel` komutlarını yollar.
 *
 * Eski bir koşucu `GET /v2/jobs` için 404 dönerse [unsupported] işaretlenir; uygulamanın
 * geri kalan davranışı %100 korunur (hiçbir mevcut akış bu denetleyiciye bağlı değildir).
 */
class VpsJobsController(
    private val scope: CoroutineScope,
    private val client: () -> PersistentVpsRunnerClient?,
    private val guards: () -> OnDeviceGuardsCoordinator = { OnDeviceGuardsCoordinator() },
) {
    var jobs by mutableStateOf<List<PersistentVpsRunnerClient.JobSummary>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set

    /** Sunucu `GET /v2/jobs` desteklemiyor (404): eski koşucu sürümü. */
    var unsupported by mutableStateOf(false)
        private set
    var notice by mutableStateOf("")
        private set

    /** Dokunularak canlı akışa bağlanılan iş. */
    var attachedJobId by mutableStateOf<String?>(null)
        private set
    var attachedStatus by mutableStateOf("")
        private set
    var attachedLive by mutableStateOf("")
        private set

    /** Cihaz-içi özet (1–3 satır) ve onu besleyen son olay penceresi. Yalnızca ana iş parçacığında değişir. */
    var attachedDigest by mutableStateOf<List<String>>(emptyList())
        private set
    private val attachedEvents = ArrayDeque<String>()

    /** P6: hızlı durum filtresi (Tümü / Çalışan / Tamamlanan / İptal-Hata). */
    var filter by mutableStateOf(VpsJobFilter.ALL)

    /** P6: seçilen işin detay/rapor görünümü durumu. */
    var selectedJobId by mutableStateOf<String?>(null)
        private set
    var detail by mutableStateOf<VpsJobDetail?>(null)
        private set
    var detailLoading by mutableStateOf(false)
        private set
    var detailNotice by mutableStateOf("")
        private set

    /** İş bazlı yapılandırılmış Türkçe başarısızlık özeti (`job_summary` / `failureSummary`). */
    var failureSummaries by mutableStateOf<Map<String, VpsFailureSummary>>(emptyMap())
        private set

    private var streamJob: Job? = null
    private var detailJob: Job? = null
    private var failureSummaryJob: Job? = null

    /** Belirli bir işin yapılandırılmış başarısızlık özetini bellek içi haritaya yazar. */
    fun recordFailureSummary(
        jobId: String,
        summary: PersistentVpsRunnerClient.FailureSummary?,
    ) {
        val id = jobId.trim()
        val ui = summary?.toVpsFailureSummary()?.takeIf { it.hasContent } ?: return
        if (id.isBlank()) return
        failureSummaries = failureSummaries + (id to ui)
    }

    /** Haritada veya `JobSummary` üzerinde varsa bu işin başarısızlık özetini döner. */
    fun failureSummaryFor(
        jobId: String,
        summary: PersistentVpsRunnerClient.JobSummary? = null,
    ): VpsFailureSummary? =
        failureSummaries[jobId]
            ?: summary?.failureSummary?.toVpsFailureSummary()?.takeIf { it.hasContent }

    /** İş listesini arka planda yeniler; 404 → [unsupported], diğer hatalar kısa [notice]. */
    fun refresh() {
        val c = client()
        if (c == null) {
            notice = "VPS bağlı değil."
            return
        }
        if (loading) return
        loading = true
        scope.launch(Dispatchers.IO) {
            // P6: limit=0 → sunucudaki TAM kalıcı geçmiş (hard cap yok, 3'lük sınır yok).
            val result = runCatching { c.listJobs(limit = 0) }
            withContext(Dispatchers.Main) {
                loading = false
                result
                    .onSuccess { list ->
                        if (list == null) {
                            unsupported = true
                            notice = "Bu koşucu sürümü iş listesini henüz desteklemiyor (GET /v2/jobs → 404)."
                        } else {
                            unsupported = false
                            jobs = list
                            val fromList =
                                buildMap {
                                    list.forEach { item ->
                                        item.failureSummary
                                            ?.toVpsFailureSummary()
                                            ?.takeIf { it.hasContent }
                                            ?.let { put(item.jobId, it) }
                                    }
                                }
                            if (fromList.isNotEmpty()) {
                                failureSummaries = failureSummaries + fromList
                            }
                            notice = ""
                            attachedJobId?.let { id ->
                                attachedStatus = list.firstOrNull { it.jobId == id }?.status.orEmpty()
                            }
                        }
                    }.onFailure { t ->
                        notice = "İş listesi alınamadı: ${t.message?.take(160).orEmpty()}"
                    }
            }
        }
    }

    /**
     * P6: herhangi bir işe dokunma (RUNNING / COMPLETED / CANCELLED / FAILED) → detay & rapor
     * görünümü açılır. Terminal olmayan işler için canlı SSE akışı da bağlanır.
     */
    fun openJob(jobId: String) {
        val c = client()
        if (c == null) {
            notice = "VPS bağlı değil."
            return
        }
        if (selectedJobId != jobId) detail = null
        selectedJobId = jobId
        detailNotice = ""
        detailLoading = true
        val summary = jobs.firstOrNull { it.jobId == jobId }
        val terminal = summary?.isTerminalState ?: false
        if (!terminal && attachedJobId != jobId) attach(jobId)
        detailJob?.cancel()
        failureSummaryJob?.cancel()
        detailJob =
            scope.launch(Dispatchers.IO) {
                val result = runCatching { c.fetchJobDetail(jobId) }
                withContext(Dispatchers.Main) {
                    detailLoading = false
                    if (selectedJobId != jobId) return@withContext
                    result
                        .onSuccess { d ->
                            if (d == null) {
                                detail = null
                                detailNotice = "Bu koşucu sürümü iş detayını desteklemiyor (GET /v2/jobs/{id} → 404)."
                            } else {
                                detail = d
                                if (d.isTerminal && d.status != VpsJobStatus.COMPLETED &&
                                    failureSummaryFor(jobId, summary) == null
                                ) {
                                    fetchFailureSummaryAsync(c, jobId)
                                }
                            }
                        }.onFailure { t ->
                            detailNotice = "Detay alınamadı: ${t.message?.take(160).orEmpty()}"
                        }
                }
            }
        val summaryStatus = summary?.let { VpsJobStatus.from(it.status, it.isTerminalState) }
        if (terminal && summaryStatus != VpsJobStatus.COMPLETED && failureSummaryFor(jobId, summary) == null) {
            fetchFailureSummaryAsync(c, jobId)
        }
    }

    private fun fetchFailureSummaryAsync(
        c: PersistentVpsRunnerClient,
        jobId: String,
    ) {
        if (failureSummaryJob?.isActive == true) return
        failureSummaryJob =
            scope.launch(Dispatchers.IO) {
                val parsed =
                    try {
                        c.fetchJobFailureSummary(jobId)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        null
                    } ?: return@launch
                if (!parsed.hasContent) return@launch
                withContext(Dispatchers.Main) {
                    recordFailureSummary(jobId, parsed)
                }
            }
    }

    /** Detay görünümünü kapatır; canlı akış bağlantısını da keser. */
    fun closeDetail() {
        detailJob?.cancel()
        detailJob = null
        failureSummaryJob?.cancel()
        failureSummaryJob = null
        selectedJobId = null
        detail = null
        detailLoading = false
        detailNotice = ""
        detach()
    }

    /** Bir işe dokunma: canlı SSE akışına bağlanır; aynı işe tekrar dokunma bağlantıyı keser. */
    fun attach(jobId: String) {
        val c = client()
        if (c == null) {
            notice = "VPS bağlı değil."
            return
        }
        if (attachedJobId == jobId) {
            detach()
            return
        }
        streamJob?.cancel()
        attachedJobId = jobId
        attachedLive = "Canlı akışa bağlanılıyor…"
        attachedEvents.clear()
        attachedDigest = emptyList()
        attachedStatus = jobs.firstOrNull { it.jobId == jobId }?.status.orEmpty()
        notice = ""
        streamJob =
            scope.launch(Dispatchers.IO) {
                val outcome =
                    runCatching {
                        c.streamEvents(jobId, onEvent = { evt ->
                            val line =
                                evt.message
                                    .replace(Regex("\\s+"), " ")
                                    .trim()
                                    .take(240)
                            withContext(Dispatchers.Main) {
                                if (attachedJobId != jobId) return@withContext
                                val status = evt.json?.optString("status")?.takeIf { it.isNotBlank() }
                                    ?: if (evt.isTerminal) evt.type else null
                                if (status != null) {
                                    attachedStatus = status
                                    jobs = jobs.map {
                                        if (it.jobId == jobId) it.copy(status = status, terminal = evt.isTerminal || it.terminal) else it
                                    }
                                }
                                evt.failureSummary?.let { recordFailureSummary(jobId, it) }
                                if (line.isNotBlank()) {
                                    attachedLive = line
                                    appendDigestEvent(jobId, line)
                                }
                            }
                        }, onReconnect = { attempt, _, _ ->
                            withContext(Dispatchers.Main) {
                                if (attachedJobId == jobId) {
                                    attachedLive = "Canlı akış yeniden bağlanıyor ($attempt)…"
                                }
                            }
                        }, onReconnected = {
                            withContext(Dispatchers.Main) {
                                if (attachedJobId == jobId) {
                                    attachedLive = "Canlı akış yeniden bağlandı."
                                    refresh()
                                    if (selectedJobId == jobId) openJob(jobId)
                                }
                            }
                        })
                    }
                withContext(Dispatchers.Main) {
                    if (attachedJobId == jobId) {
                        outcome
                            .onSuccess { terminal ->
                                attachedLive =
                                    terminal?.let { "İş sonlandı: ${it.type}" } ?: "Akış sunucu tarafında kapandı."
                                attachedStatus = terminal?.json?.optString("status")?.takeIf { it.isNotBlank() } ?: attachedStatus
                                if (terminal != null && selectedJobId == jobId) openJob(jobId)
                            }.onFailure { t ->
                                if (t is PersistentVpsRunnerClient.PersistentRunnerException && t.code == 404) {
                                    attachedStatus = ""
                                    if (selectedJobId == jobId) detail = null
                                }
                                attachedLive = "Akış hatası: ${t.message?.take(160).orEmpty()}"
                            }
                    }
                }
                refresh()
            }
    }

    /** Canlı akış bağlantısını keser (dialog kapanışında da çağrılır). */
    fun detach() {
        streamJob?.cancel()
        streamJob = null
        attachedJobId = null
        attachedStatus = ""
        attachedLive = ""
        attachedEvents.clear()
        attachedDigest = emptyList()
    }

    /** Son [DIGEST_WINDOW] olayı tutar ve cihaz-içi özeti yeniler. Eski akıştan gelen olayları yok sayar. */
    private fun appendDigestEvent(jobId: String, line: String) {
        if (attachedJobId != jobId) return
        attachedEvents.addLast(line)
        while (attachedEvents.size > DIGEST_WINDOW) attachedEvents.removeFirst()
        attachedDigest =
            guards().digest(attachedEvents.joinToString("\n"))?.lines().orEmpty()
    }

    private companion object {
        const val DIGEST_WINDOW = 120
    }

    /** `pause` / `resume` / `cancel`: mevcut `/v2/jobs/{id}/control` sözleşmesi, yeni protokol yok. */

    fun resumeJob(jobId: String) {
        val c = client()
        if (c == null) {
            notice = "VPS bağlı değil."
            return
        }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.resumeJob(jobId) }.getOrNull()
            withContext(Dispatchers.Main) {
                when {
                    result == null -> {
                        notice = "Komut gönderilemedi."
                    }
                    result.ok -> {
                        attachedStatus = result.status
                        notice = "Devam Et komutu gönderildi · ${result.status}"
                    }
                    else -> {
                        notice = result.message.take(160).ifBlank { "Komut reddedildi." }
                    }
                }
            }
            refresh()
        }
    }

    fun control(
        jobId: String,
        action: PersistentVpsRunnerClient.JobControlAction,
    ) {
        val c = client()
        if (c == null) {
            notice = "VPS bağlı değil."
            return
        }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.control(jobId, action) }.getOrNull()
            withContext(Dispatchers.Main) {
                when {
                    result == null -> {
                        notice = "Komut gönderilemedi."
                    }

                    result.ok -> {
                        attachedStatus = result.status
                        notice = "${actionLabel(action)} komutu gönderildi · ${result.status}"
                    }

                    else -> {
                        notice = result.message.take(160).ifBlank { "Komut reddedildi." }
                    }
                }
            }
            refresh()
        }
    }

    private fun actionLabel(action: PersistentVpsRunnerClient.JobControlAction): String =
        when (action) {
            PersistentVpsRunnerClient.JobControlAction.PAUSE -> "Duraklat"
            PersistentVpsRunnerClient.JobControlAction.RESUME -> "Sürdür"
            PersistentVpsRunnerClient.JobControlAction.CANCEL -> "İptal"
        }

}
