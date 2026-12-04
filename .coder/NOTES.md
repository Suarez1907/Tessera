<!-- coder-scoped-rules -->
## Proje kuralları
- [*] AGSL shaders in `ui/shader/` must use `half4 main(float2 fragCoord)` with `uniform float2 iResolution` and `uniform shader content` + `content.eval(...)` syntax
- [*] Android 13+ (API 33+) is required for `RuntimeShader` + `RenderEffect`; no Filament or native libraries allowed
- [*] SEARCH/REPLACE yamalarında dosya yolu SEARCH satırının hemen üstünde olmalı (örn. `app/build.gradle.kts` satırı SEARCH'ten önce)
- [*] Wheel benchmark & FinOps module must be pure JVM — no android.* imports (target: Saf JVM).
- [*] Write each wheel/FinOps file with a separate github_write_files call and keep every file under 220 lines.
- [*] Reuse `core/src/main/java/com/suarez/coder/cost/Pricing.kt` for FinOps cost math and place benchmark classes under the existing `com.suarez.coder.wheel` package instead of duplicating pricing logic.
- [*] In app/src/main/java/com/suarez/coder/ui/ChatViewModel.kt, clear runError both when send/runPersistentVps starts a new task and when a task reaches completed/done, otherwise the stale pink alert persists.
<!-- /coder-scoped-rules -->