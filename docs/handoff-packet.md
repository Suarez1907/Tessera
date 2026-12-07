# ModelHandoffPacket — Structured Cross-Model Handoff

` :core` içindeki `com.suarez.coder.handoff.ModelHandoffPacket`, Planner → Worker →
Architect Escalation (`FailureChord`) → Adversarial Critic → Worker repair geçişlerinde
bağlam kaybını önleyen kompakt, deterministik devir paketidir. Hem `:vps-runner`
(`VpsWheelJobRunner`) hem `:app` aynı çekirdek paketi tüketir.

## Şema (tam 6 alan, sabit sıra)

| Alan | Tip | Açıklama |
| --- | --- | --- |
| `goal` | string | Görev hedefi |
| `lockedConstraints` | string[] | Kilitli kırmızı çizgiler (`allowAutoMerge=false`, `applicationId`, keystore…) |
| `touchedFiles` | `{path, summary}[]` | Dokunulan dosya + **tek satır** değişiklik özeti (path'e göre sıralı) |
| `verifiedFacts` | string[] | Doğrulanmış gerçekler (ör. yeşil Gradle, Critic PASS, mimar kararı) |
| `openFailures` | `{source, exactLine}[]` | Açık başarısızlıklar: **birebir** başarısız test/hata satırı |
| `nextAction` | string | Downstream modelin bir sonraki eylemi |

## Determinizm

- Kanonik JSON (`toJson()`): sabit alan sırası, kaçışlı string, LF/UTF-8.
- Zaman damgası / rastgele id **yok**; aynı girdi → bayt bayt aynı JSON.
- `touchedFiles` path'e göre sıralı; listeler tekilleştirilir; tüm alanlar tek satıra indirgenir.

## Sır maskeleme (`HandoffRedactor`)

Maskeleme **bütçe ölçümünden ve loglamadan önce** uygulanır. Bilinen kalıplar
(`ghp_`, `github_pat_`, `sk-`, `AKIA`, `AIza`, `Bearer`, özel anahtar blokları) ve
`key/password/secret/token/apiKey` atamaları `[REDACTED]` olur. `create(..., sensitiveValues)`
ile verilen birebir değerler (binding API anahtarları, GitHub token'ı) kalıba uymasa bile maskelenir.
Maskeleme idempotenttir.

## Bütçe (`HandoffBudget`) — 6.000 karakter

Kanonik JSON kesinlikle `MAX_CHARS = 6000` karakterle sınırlıdır. Aşımda deterministik
kısaltma merdiveni uygulanır (öğe başına karakter tavanları ve liste uzunlukları yarıya iner,
sığan ilk adım kazanır). Önem sırası: `goal` ve `nextAction` en geniş tavanı alır; liste
öğeleri eşit tavanla küçülür. Merdiven sonunda sığmazsa yalnızca `goal + nextAction` kalır.
Kesilen diziler `…` ile biter; surrogate çiftleri bölünmez (UTF-8 güvenliği).

## Render (`HandoffRenderer`)

`renderSummary()` aynı bütçe içinde insan/model okunur blok üretir (`[MODEL HANDOFF]` başlığı,
`GOAL / LOCKED / TOUCHED / VERIFIED / OPEN FAILURES / NEXT`). Downstream prompt'a blok olarak
enjekte edilir; system önekine dokunulmaz (KV-cache korunur).

## `:vps-runner` kablolaması (`HandoffLedger` + `VpsWheelJobRunner`)

`HandoffLedger` tur boyunca durumu biriktirir; başarısız düzenlemeleri kara listeye alır.
Dört devir noktasında paket üretilir ve downstream prompt'a enjekte edilir:

1. **Planner → Worker** — ilk işçi kullanıcı mesajına (`workerUser`).
2. **Worker → Architect (`FailureChord`)** — `consultArchitect` kullanıcı mesajına (watchdog devri dahil).
3. **Worker → Adversarial Critic** — `runAdversarialReview` bağlamının başına.
4. **Critic → Worker repair** — onarım kullanıcı mesajının başına.

Her devir ayrıca okunaklı bir `handoff` SSE olayı yayar (`from`, `to`, maskeli `packet` JSON, `chars`).

## Değişmezler

`allowAutoMerge=false`, `applicationId=com.suarez.coder` ve `app/coder.keystore` bu değişiklikle
**değişmez**. `main`/`master` hedeflenmez; yalnızca Draft PR.
