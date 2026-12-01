---
name: compose-shader-render-effect
description: Compose'da android.graphics.RenderEffect "type mismatch" hatasını asComposeRenderEffect ile çözer; AGSL shader dosyalarında RenderEffect/uniform hatalarını ve test derleme kırıklarını tarar. Shader kodun derlenmediğinde kullan.
triggers: [RenderEffect, asComposeRenderEffect, RuntimeShader, AGSL, graphicsLayer, shader, type mismatch]
---

# Compose shader: RenderEffect tip hatası ve çevresi

## 1. Hata sınıfını tanı
`Modifier.graphicsLayer { renderEffect = ... }` içindeki `renderEffect`, **`androidx.compose.ui.graphics.RenderEffect`** ister.
`RenderEffect.createRuntimeShaderEffect(...)` ise **`android.graphics.RenderEffect`** döner.
CI hatası şuna benzer: `Type mismatch: inferred type is android.graphics.RenderEffect? but androidx.compose.ui.graphics.RenderEffect? was expected`.

## 2. Düzeltme (tek satır)
`app/src/main/java/com/suarez/coder/ui/shader/*.kt` dosyasında:

- import ekle: `import androidx.compose.ui.graphics.asComposeRenderEffect`
- çağrıyı sarmala:

```kotlin
runCatching {
    RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
}.getOrNull()
```

Zincir varsa (blur + shader) sadece **en dıştaki** sonuca uygula; `LiquidGlassRefraction.kt` bunun doğru örneğidir.

## 3. Diğer dosyaları tara
`ui/shader/` altındaki 5 dosyayı tek `github_read_files` çağrısıyla oku ve kontrol et:

- `StreamingTypeReveal.kt`, `LiquidGlassRefraction.kt`, `ConicAuraBorder.kt`, `ObsidianNebulaMesh.kt`, `TouchCausticRipple.kt`
- `renderEffect =` kullanan her dosyada `asComposeRenderEffect()` var mı?
- `RenderEffect` kullanmayanlar (ShaderBrush ile `drawRect`) düzeltme gerektirmez — gereksiz import ekleme.

## 4. Test/derleme kırıklarını ayıkla
Shader testleri genelde saf JVM testidir; CI kırmızıysa çoğu zaman shader değil test dosyası bozuktur:

- `app/src/test/java/com/suarez/coder/**` içinde `Settings` gibi proje sembolleri için **import** eksik olabilir (`com.suarez.coder.data.Settings`).
- Refleksiyonla çağrılan fonksiyonlarda (`ClockPolicy.shouldRun`) parametre sırası tahmini hatalıdır; mümkünse **doğrudan çağrıya** çevir (refleksiyon yerine derleyiciye güven).

## 5. Doğrula
`ci_wait` ile `testDebugUnitTest` yeşil olana kadar bekle; hedef dal senin dalınsa PR'ı o dalı `base` vererek aç.

Bitirmeden önce kontrol et:

- [ ] `asComposeRenderEffect()` import'u ve çağrısı aynı dosyada
- [ ] `ui/shader/` altında `renderEffect =` atayan başka dosya kalmadı
- [ ] `./gradlew testDebugUnitTest` BUILD SUCCESSFUL (test sayısı düşmedi)
- [ ] PR base dalı kullanıcının istediği dal
