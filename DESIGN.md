# DESIGN.md — Tessera Spatial (Özgün Pastel & Cam Mimarisi)

Bu belge, **Tessera** (`Suarez1907/Tessera`) Android istemcisinin Jetpack Compose + mevcut AGSL / `RenderEffect` katmanları üzerine kurulu **Tessera Spatial — Özgün Pastel & Cam Mimarisi** tasarım dilini, görsel token'larını, bileşen kurallarını ve 5 ana ekran mimarisini tanımlar.

---

## 1. Temel İlkeler & Mimari Sınırlar

1. **Teknoloji Yığını**: Yalnızca **Jetpack Compose + Canvas + mevcut AGSL (`RuntimeShader`) / Android `RenderEffect`**. Harici 3D/NDK motoru (Filament vb.) kesinlikle eklenmez.
2. **Güvenlik Kırmızı Çizgileri**:
   - `allowAutoMerge = false` (otonom PR'lar insan onayı olmadan asla birleştirilmez).
   - Kilitli `architectModel` kimliği ve `ImmutableCoreGuard` değişmezleri korunur.
   - `applicationId = "com.suarez.coder"` değiştirilmez.
   - `main` dalına dokunulmaz (`ccr-cb1cf617-73w6ci` hedef daldır).
3. **Sıfır Pil İsrafı (`0 FPS IDLE`)**: Tüm arka plan aurora nefes alma, dalga eşitlikçisi, sinir ağı veri çizgisi ve NPU yörünge animasyonları `ShaderTelemetryState` + `ClockPolicy.shouldRun` ile kapılanır; aktif iş yokken veya `POWER_SAVE_0FPS` modunda saat tamamen durur (`0 FPS`).
4. **Ön Plan Metin Keskinliği**: `RenderEffect.createBlurEffect` yalnızca arka plan buzlu cam katmanına (`Modifier.matchParentSize()`) uygulanır; üstteki ikon ve metinler asla bulanıklaştırılmaz.

---

## 2. Renk Token'ları ve Yüzey Hiyerarşisi

### Tuval & Mekanik Aurora
- **Gruplanmış Ferah Tuval (Light Spatial Varsayılan)**: `#F2F2F7` (`TesseraSpatialPalette.CanvasGrouped`)
- **Mekansal Aurora Katmanı**: Tuvalin üstünde çok hafif nefes alan iki radial gradient:
  - Birincil Aurora: `#0071E3` (`%10` opaklık — sol üst)
  - İkincil Aurora: `#BF5AF2` (`%7` opaklık — sağ alt)
- **OLED Koyu Mod Desteği**: Kullanıcı `OLED` veya `Koyu` temasını seçerse `SapphirePalette.Obsidian` (`#06080D`) + `ObsidianNebulaMesh` korunur.

### Kartlar & Vurgu Renkleri
- **Standart Kart Yüzeyi**: `#FFFFFF` (`TesseraSpatialPalette.CardSurface`), `22dp` köşe yuvarlaklığı (`TesseraSpatialShapes.CardCorner`), yumuşak ortam gölgesi (`4dp` elevation) ve ince `0.5dp` kenar (`#120F172A`).
- **Ana Vurgu**: `#2563EB` (`PrimaryBlue`) / `#0071E3` (`AccentAzure`)
- **Başarı / Canlı Durum**: `#0F8A5F` (`SuccessEmerald`)
- **Koyu Safir Vurgu Kartları** *(Otonom Sinir Ağı Akışı, Sabah Brifingi, NPU Çekirdek Yörüngesi)*:
  - Dikey/çapraz gradient: `#0B132B` → `#1C2541` → `#0071E3`
  - Üstünde Canvas geometrik mozaik ızgara dokusu (`#FFFFFF` @ `%5.5`)

---

## 3. Emoji Yasağı & Pastel Duotone Vektör İkon Sistemi

Arayüz kromunda **emoji kullanılmaz**; bunun yerine `10dp` köşe yuvarlaklıklı pastel kutular (`TesseraDuotoneIcon`) içinde keskin çizgili Jetpack Compose `ImageVector` ikonları kullanılır:

| Modül / Bağlam | Pastel Kutu Arka Planı | Keskin İkon Rengi | Kullanım |
| :--- | :--- | :--- | :--- |
| **Sohbet & DAG** | `#E8F0FE` | `#2563EB` | Sohbet sekmesi, Mimar rolü, Otonom Çözüm |
| **Botlar & Evrim** | `#E6F6EF` | `#0F8A5F` | Botlar sekmesi, Uygulayıcı rolü, Playbook |
| **Kokpit & FinOps** | `#F1EAFF` | `#6D28D9` | Kokpit sekmesi, Genel Ajan, Bütçe & Önbellek |
| **Cihaz-İçi NPU** | `#FFF2E2` | `#D97706` | NPU sekmesi, Doğrulayıcı rolü, ONNX benchmark |
| **Ayarlar & API** | `#FCE8F1` | `#BE185D` | Ayarlar sekmesi, Evrim rolü, Sağlayıcı & kilitler |
| **VPS / Bulut** | `#E6F4FF` | `#0284C7` | Sıcak VPS Sandbox, LSP daemonları, Planlayıcı |

---

## 4. Özgün Bileşenler

### `TesseraFacetSwitch` (Klasik iOS Hap Switch Yasak)
Klasik yuvarlak yeşil iOS/Material hap anahtar kullanılmaz. Tüm Bot / VPS / Rol Kilidi / Ayar anahtarlarında **`TesseraFacetSwitch`** kullanılır:
- **Kanal (Track)**: `46dp × 24dp`, `9dp` köşe yuvarlaklıklı dikdörtgen kanal.
- **Kaydırıcı (Thumb)**: `18dp × 16dp`, `5dp` köşe yuvarlaklıklı squircle kaydırıcı (açık `#FFFFFF` yüzey, `SapphireMotion.snappy` yay animasyonu ile `3dp ↔ 25dp` kayma).
- **Merkez Durum Noktası**: Squircle kaydırıcının tam ortasında `4dp` dairesel durum noktası (aktifken rol/tema vurgu rengi, pasifken `#94A3B8`).

### Üst Başlık & Canlı Durum Hapı (`TesseraScreenHeader` + `TesseraLiveStatusPill`)
- Büyük **`26sp–28sp`** `Plus Jakarta Sans` (`SemiBold`, `-0.5sp` tracking) ekran başlığı.
- Sağında aktif DAG görevini (veya çalışan ajan durumunu) ve oturum/plan maliyetini (`$x.xxxx`) gösteren **Canlı Durum Hapı**.
- İş çalışırken hap içinde **3 çubuklu dalga animasyonu** oynar (`clockRunning` ile senkron).
- Tıklandığında **Duraklat** / **Sürdür** / **İptal** hızlı kontrol menüsünü açar.

### Yüzen Buzlu Cam Alt Dock (`TesseraFrostedFloatingDock`)
- Yatayda `16dp` kenar boşluklu, **`22dp` yumuşak köşeli** (tam kapsül `CircleShape` olmayan) yüzen alt çubuk.
- Arka plan katmanında `RenderEffect` bulanıklaştırma (`blurRadius = 18px`) + yarı saydam cam dolgu.
- 5 sekme (`Sohbet`, `Botlar`, `Kokpit`, `NPU`, `Ayarlar`): her sekmede `10dp` pastel duotone vektör ikon ve seçili durumda ilgili sekmenin pastel arka plan vurgusu.

---

## 5. 5 Ekran Mimarisi

1. **Sohbet & DAG (`ChatScreen`)**:
   - Tek konuşma: soru da kod isteği de aynı kutuya yazılır. Ekranda önce söz durur; iş kendini kısa tutar.
   - **Yanıt** kartsız, tuvalin üstünde durur. Altında kopyalama, model, süre ve maliyet; kod, tablo, liste ve bağlantılar biçimlidir.
   - **İşin öyküsü (`WorkStoryView`)**: iş sürerken son 7 adım (bakılan dosya, düzenleme, komut ve sonucu), bitince tek satır: "18 adım · 4 dosya değişti · 49 sn · $0.060". Dokununca adımlar ve farkları açılır.
   - **Teslim kartı (`DeliveryCard`)**: PR, CI durumu, değişen dosyalar, çalışan kontroller. Fark sohbetten çıkmadan okunur. Birleştirme her zaman ayrı bir onay ister ve CI'ın o anki durumunu açıkça söyler.
   - **Yazma alanı** tek karttır; model, `@tessera` ve ek seçenekleri mikrofonla gönder düğmesi arasındaki satırda durur.
   - Yukarıyı okuyan biri yeni satır geldi diye aşağı çekilmez; "En sona git" düğmesi onu geri götürür.
   - **Otonom Sinir Ağı Akışı** (`Plan → İşçi → Gate → PR ✓`) ile **Bento Widget** satırı (DAG halkası + KV-Cache) yalnız gösterecek bir plan ya da ölçüm varken görünür.
2. **Botlar & Evrim (`BotsScreen` + `BotsDataTabs`)**:
   - Üstte 2'li Segmented Control: **`Paralel Botlar`** / **`Evrim Adayları`**.
   - Koyu safir mozaik ızgaralı **Sabah Brifingi** kartı (`ProactiveBriefingCard`).
   - Pastel duotone ikonlu + `TesseraFacetSwitch`'li bot listesi ve `Selection vs Held-Out` + `allowAutoMerge=false` Evrim Diff/Onay kartları.
3. **Kokpit & FinOps (`CockpitScreen` + `FinOpsSavingsCard`)**:
   - Üstte 2'li Segmented Control: **`Kredi Havuzu`** / **`Maliyet & CI`**.
   - Dairesel KV-Cache İsabeti ve Aylık Bütçe halkaları + Canvas ile çizilen **7 Günlük Maliyet & Önbellek Alan Grafiği** + VPS/LSP Kokpit + API Bakiyeleri + **Otomasyon** (paralel çalışma, otomatik birleştirme, gece bahçıvanı).
4. **Cihaz-İçi NPU (`OnDeviceNpuScreen`)**:
   - Koyu safir mozaik kart: canlı `ms` + benzerlik göstergesi, `"Canlı Test (ms)"`, Motor Teşhisi ve modelin seçili modda işe katılıp katılmadığını söyleyen tek cümle.
   - 3 ONNX modelinden seçim (`all-MiniLM-L6-v2`, `multilingual-e5-small`, `EmbeddingGemma 2`) ve `TesseraFacetSwitch` + indirme/dosya seçimi kontrolleri. Ölçülmemiş hız ya da kalite yüzdesi gösterilmez.
5. **Ayarlar & API (`SettingsScreen`)**:
   - Tema (`Spatial`, `OLED`, `Koyu`, `Sistem`) ve AGSL kalite kontrolü + pastel duotone ikonlu gruplanmış ayar listesi.
   - Rol Bazlı API & Model Yönlendirme ekranında her rol kilidi için role özel renkli `TesseraFacetSwitch`.
   - Sağlayıcılar sayfasında tüm sağlayıcılar için tek tıkla API bağlantı testi (`testProviderConnection` / `testConnections`).
