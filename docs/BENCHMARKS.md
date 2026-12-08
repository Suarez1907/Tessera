# Session Benchmarks

Bu dosya **Session Benchmark & Savings Ledger**'ın yapıştırma hedefidir. Tablolar Tessera
Kokpit'indeki **Benchmark & A/B** bölümünden **"Markdown Kopyala"** ile üretilir; biçim
deterministiktir (sabit alan sırası, `Locale.ROOT`, LF, tek son newline).

## Kayıt sözleşmesi

Her VPS işi bitiminde (başarı veya `HARD_STOP`) `:vps-runner` bir `benchmark_summary` SSE olayı
yayar. Gövde `com.suarez.coder.benchmark.SessionBenchmarkRecord` alanlarını birebir taşır:

`jobId`, `timestampIso`, `repo`, `branch`, `executionMode`
(`SINGLE_MODEL` / `FULL_STACK_DAG_NPU` / `COUNCIL`), `npuEnabled`, `dagEnabled`,
`architectEnabled`, `primaryModel`, `elapsedMs`, `totalSteps`, `firstGreenTestTurn`,
`inputTokens`, `cachedInputTokens`, `outputTokens`, `kvCacheHitPct`, `rtkBytesSaved`,
`dedupHits`, `actualCostUsd`, `uncachedBaselineUsd`, `costSavingsPct`, `prUrl`,
`outcome` (`PR_OPENED` / `HARD_STOP` / `FAILED`).

- `kvCacheHitPct = cachedInputTokens / inputTokens × 100` (0..100 kenetli).
- `uncachedBaselineUsd`: tüm giriş token'ları tam fiyattan sayılmış taban çizgisi.
- `costSavingsPct = (uncachedBaselineUsd − actualCostUsd) / uncachedBaselineUsd × 100`.
- `rtkBytesSaved`: RTK çıktı azaltma katmanının modele **göndermediği** gerçek UTF-8 bayt.
- `dedupHits`: oturum okuma/arama tekilleştirme katmanının tespit ettiği tekrar çağrılar.
- İş başındaki değişmez KV-cache öneki asla değiştirilmez; benchmark yalnızca telemetri okur.

## A/B delta kuralı

`Δ % = (B − A) / |A| × 100`

- `A = 0, B = 0` → `0.00%`
- `A = 0, B ≠ 0` → `N/A` (sonsuz/NaN üretilmez)
- Negatif delta = iyileşme (daha kısa süre, daha az token, daha düşük maliyet).

## Koşu defteri

Aşağıdaki tablo `BenchmarkMarkdownExporter.renderLedger(...)` çıktısıdır (en yeni önce,
eşit zaman damgasında `jobId` artan). Kokpit'te hiçbir kayıt seçilmeden kopyalanır.

| Job | Timestamp (ISO) | Repo | Branch | Mode | Elapsed (ms) | Steps | KV % | Cost (USD) | Savings % | Outcome |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

_No benchmark runs recorded._

## Tek koşu ve A/B tabloları

- Tek koşu: Kokpit'te 1 kayıt seçip **Markdown Kopyala** → `# Session Benchmark — <jobId>`.
- A/B: Kokpit'te 2 kayıt seç (A = ilk seçilen) → `# Session Benchmark — A vs B` ve 5 metriklik
  delta tablosu (`Elapsed (ms)`, `Steps`, `Input tokens`, `Output tokens`, `Cost (USD)`).

JSON dışa aktarımı `BenchmarkMarkdownExporter.toJson(record)` / `toJson(records)` ile alınır;
alan sırası alfabetik ve sabittir, sayılar kayıpsızdır.
