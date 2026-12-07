# PREFIX_AUDIT — Deterministic KV-Cache Prefix (feat/deterministic-kv-cache-prefix-npu)

Amaç: `:vps-runner` ve `:app` genelinde sunucu tarafı KV-cache isabet oranını ~%45'ten %75+'a
çıkarmak. Yöntem: statik sistem öneki içindeki dinamik/deterministik olmayan tokenları (zaman
damgası, tur sayacı, sırasız map/set, kayan tool tanımları) ortadan kaldırmak ve sıkı 2 katmanlı
prompt düzeni uygulamak.

## Sözleşme katmanı (yeni, `:core` `com.suarez.coder.prompt`)
- `CanonicalJson.kt` — nesne anahtarları özyinelemeli alfabetik sıralı, bayt-kararlı JSON; SHA-256.
- `ImmutablePrefix.kt` — dondurulmuş önek: sıralı tool şemaları + sistem metni + parmak izi.
- `JobStartSnapshot.kt` — iş başında BİR KEZ yakalanan staticPrefix/toolkit/NPU görüntüsü.
- `AppendOnlyTail.kt` — yalnızca sona eklenen mesaj kuyruğu; önek bayt denetimi (`verify`).
- `PrefixInvariants.kt` — append-only/önek denetim raporu + güvenli `cacheRatio`/`cachePercent`.

## Bulgular ve kararlar

| # | Dosya:Satır (orijinal) | Bulgu | Katman | Karar |
|---|------------------------|-------|--------|-------|
| 1 | `VpsWheelJobRunner.kt:2385` `effectiveStaticPrefix()` | Her rolde yeniden çağrılıyor; toolkit probe süreç-önbellekli olsa da önek iş başında dondurulmuyordu | Prefix | `jobStaticPrefix` iş başında tek kez yakalanır; plan/işçi/mimar/critic aynı baytı kullanır. **DÜZELTİLDİ** |
| 2 | `VpsWheelJobRunner.kt:2775` `workerToolDefinitions()` | Tool şemaları ekleme sırasındaydı (ada göre sırasız); gövde `JSONObject.toString()` ile HashMap anahtar sırasıyla serileştiriliyordu | Prefix | Ada göre ASC sıralama + `CanonicalJson.write(body)` ile tüm gövde kanonik. **DÜZELTİLDİ** |
| 3 | `VpsJobModels.kt:167` `renderNpuHintsBlock()` | `topFiles` giriş sırasındaydı (sırasız dosya ipuçları); `matchedLineRanges` sırasız | Prefix | Yol adına göre ASC + tekilleştirme; aralıklar başlangıca göre sıralı. `latencyMs` iş-başı snapshot alanı (dondurulmuş). **DÜZELTİLDİ** |
| 4 | `VpsWheelJobRunner.kt:425` `workerMessages` | Zaten append-only idi ama değişmezlik denetimi yoktu | Tail | `AppendOnlyTail.of(...)` ile sarıldı; her tur `verify()` + `prefix`/`cache` SSE olayları. **GÜÇLENDİRİLDİ** |
| 5 | `VpsWheelJobRunner.kt:2194` `planUser()` | NPU bloğu her çağrıda yeniden render ediliyordu | Prefix | Dondurulmuş `npuHintsBlock` parametre olarak geçirilir. **DÜZELTİLDİ** |
| 6 | `VpsWheelJobRunner.kt:2503/2533` telemetri | `cachedTokens/inputTokens` oranı `input>0` korumalıydı; tur bazlı olay yoktu | Rapor | `PrefixInvariants.cacheRatio/cachePercent` (input<=0 → 0.0, NaN yok, clamp) + tur bazlı `cache` olayı. **DÜZELTİLDİ** |
| 7 | `PersistentVpsRunnerClient.kt:615` `installedToolkitNote()` | `tools.joinToString` sunucu sırasındaydı (sırasız); `AgentPrompts.header()` içine giriyor | Prefix | `tools.sorted()` ASC. **DÜZELTİLDİ** |
| 8 | `AgentPrompts.kt:18` `header()` | Zaman damgası/tur sayacı yok (testle doğrulandı); toolkit notu sıralı hale getirildi | Prefix | Bayt-kararlı; Turn 1/5/10 testi eklendi. **DOĞRULANDI** |
| 9 | `LiveCouncilOrchestrator.kt:1112` `seatSystemPrompt()` | Statik (zaman damgası/tur yok); tur numaraları kullanıcı kuyruğunda; geçmiş append-only | Prefix/Tail | Zaten uyumlu. `KonseyRoundsAndKvCacheTest` Tur 1..4 bayt değişmezliğini kanıtlıyor. **UYUMLU** |

## 2 katmanlı düzen
- **Immutable Prefix (iş boyunca bayt-özdeş):** sıralı tool şemaları + `STATIC_PREFIX` + sıralı
  `INSTALLED_TOOLKIT_SUMMARY` + iş başında dondurulmuş sıralı `npuSemanticHints`.
- **Append-Only Dynamic Tail:** tur numarası, canlı hatalar, yeni tool sonuçları yalnızca mesaj
  listesinin sonuna eklenir; önceki mesajlar asla değiştirilmez (`AppendOnlyTail.verify`).

## Testler
- `:core` `ImmutablePrefixContractTest` — kanonik JSON, sıralı şemalar, append-only, cacheRatio uç durumlar.
- `:vps-runner` `VpsKvCachePrefixInvarianceTest` — Turn 1/5/10 sistem+ilk kullanıcı bayt-özdeş, sıralı tool, cache olayları.
- `:app` `AgentPromptsPrefixInvarianceTest` — agentSystem/architectSystem/questionSystem Turn 1/5/10 bayt-özdeş, sıralı toolkit notu.
- `:core` `KonseyRoundsAndKvCacheTest` (mevcut) — Konsey seat öneki Tur 1..4 bayt-özdeş + append-only.

## Kırmızı çizgiler (değişmedi)
`allowAutoMerge=false`, `applicationId com.suarez.coder`, `app/coder.keystore`, `main`/`master` push yasağı.
