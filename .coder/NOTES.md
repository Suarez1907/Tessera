<!-- coder-scoped-rules -->
## Proje kuralları
- [*] AGSL shaders in `ui/shader/` must use `half4 main(float2 fragCoord)` with `uniform float2 iResolution` and `uniform shader content` + `content.eval(...)` syntax
- [*] Android 13+ (API 33+) is required for `RuntimeShader` + `RenderEffect`; no Filament or native libraries allowed
- [*] LiteRT-LM SDK entegrasyonu için `app/build.gradle.kts`'e `implementation("com.google.ai.litert:litert-lm:1.0.0")` ve `AndroidManifest.xml`'e `<uses-feature android:name="android.hardware.npu" android:required="false"/>`
- [*] MediaTek MT6993 NPU desteği için `LiteRtEmbeddingEngine.kt`'de `MediaTekNpuDelegate` kullanımı ve `OnDeviceEmbeddingManager.kt`'de model yolu `.litertlm` uzantılı olmalı
- [*] SEARCH/REPLACE yamalarında dosya yolu SEARCH satırının hemen üstünde olmalı (örn. `app/build.gradle.kts` satırı SEARCH'ten önce)
- [*] Otonom kurtarma: `repair/AutoRecoveryPolicy` (işçi 2 tur → kilitli Mimar) + `AutoRecoveryLedger` ("Ne oldu → Nasıl düzelttim → Sana etkisi ne"); MultiAgentOrchestrator engelde durmaz, geri besler
- [*] PlanJson dosyasız test/CI/PR görevlerini önceki göreve katlar (requires_ci + acceptance); OrchestratorPlanner 2 denemede ham şema basmadan tek-ajan moduna düşer
- [*] ChatViewModel çalışma istisnalarında `runError` kartı + "Sıkıştır & Tekrar Dene" (`compressAndRetry`); takılı isRunning temizlenir
- [*] Wheel benchmark & FinOps module must be pure JVM — no android.* imports (target: Saf JVM).
- [*] Write each wheel/FinOps file with a separate github_write_files call and keep every file under 220 lines.
- [*] Reuse `core/src/main/java/com/suarez/coder/cost/Pricing.kt` for FinOps cost math and place benchmark classes under the existing `com.suarez.coder.wheel` package instead of duplicating pricing logic.
- [*] In app/src/main/java/com/suarez/coder/ui/ChatViewModel.kt, clear runError both when send/runPersistentVps starts a new task and when a task reaches completed/done, otherwise the stale pink alert persists.
<!-- /coder-scoped-rules -->
