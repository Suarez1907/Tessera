<!-- coder-scoped-rules -->
## Proje kuralları
- [*] AGSL shaders in `ui/shader/` must use `half4 main(float2 fragCoord)` with `uniform float2 iResolution` and `uniform shader content` + `content.eval(...)` syntax
- [*] Android 13+ (API 33+) is required for `RuntimeShader` + `RenderEffect`; no Filament or native libraries allowed
<!-- /coder-scoped-rules -->

## AGSL Sapphire Studio
AGSL Sapphire Studio: ui/shader (5 shader, RuntimeShader runCatching + Brush fallback, SDK>=33), ShaderTelemetryState/ClockPolicy (0 FPS kilidi: IDLE/powerSave/animatorScale==0), Settings.agslQualityMode kalıcılığı, ui/theme/SapphireTheme (OLED palet + SapphireMotion). Filament/native bağımlılık YOK, APK +0 MB.