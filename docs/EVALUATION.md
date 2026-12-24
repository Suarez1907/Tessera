# Değerlendirme katmanları

Tessera'da "eval" adını taşıyan dokuz sınıf var. Kopya değiller; her biri bir soruya cevap veriyor.

| Sınıf | Soru | Girdi | Kim kullanır |
|---|---|---|---|
| `EvalSuite` / `EvalStore` (+ `Stats`) | Bu sürüm sabit görev setinde ne kadar iyi? Güven aralığıyla. | Donmuş görev seti, koşu geçmişi | Ayarlar > Değerlendirme, haftalık döngü |
| `GoldenEvalSuite` | Hangi gerçek görevler ölçüm çubuğu olmalı? | Hata almış, regresyon vermiş veya pahalı izler (anonim) | Evrim motoru, Pareto kapısı, MAP-Elites |
| `RegularizedHeldOutEvaluator` | Aday, görmediği vakalarda da iyi mi? | `GoldenEvalSuite`'in %30 kör bölmesi, karmaşıklık cezası | Evrim motoru, meta-evrim |
| `AdversarialEvalGenerator` | Set kolaylaştı mı? | `passAt1` %90'ı aşınca daha zor vakalar üretir | Evrim motoru, meta-evrim |
| `GoldenEvalHarness` | Taban ile aday iz grubu arasındaki fark ne? | `SessionTrace` grupları; geçme, ilk turda başarı, yeşile maliyet | Maliyet ekranı karnesi |
| `GoldenEvalRunner` | Altın fikstürler hâlâ geçiyor mu? | Repo içi fikstürler, ağsız | `EvalGate` |
| `EvalGate` | Kendi PR'ını açmadan önce eski bir hata geri geldi mi? | Hata kümesi yeni altın vaka olur | Öz-PR akışı |
| `EvolutionBenchmarkGate` | Antikor kuralı, refleks veya istem mutasyonu yanlış pozitif üretiyor mu? | Geçmiş izler ve temiz örnekler | REM rüya, haftalık döngü |
| `FailureReplayBench` | Kurallar geçmiş hataları önlerdi mi, ne kadar tasarruf ederdi? | Geçmiş izler, derlenmiş koruma kuralları | Evrim deposu |

Kural: yeni bir ölçüm gerekiyorsa önce bu tabloda bir satırın sorusuna uyup uymadığına bak. Uyuyorsa o sınıfı genişlet.

## Arama ölçümleri (23 Aralık 2026)

42 gerçek commit'ten çıkarılan 42 Türkçe istek. Kod ve geçmiş, her commit'ten önceki haliyle arandı.

**İsteğin koddaki yeri** (`PlaceSearch`, sunucu). Değişmesi gereken bir dosya ilk beşte mi?

| Yöntem | İlk 1 | İlk 5 | Not |
|---|---|---|---|
| Telefonun eski 40 dosyalık dizini | 0 | 0 | Aranan dosya o 40 dosyanın içinde hiç yoktu. Kaldırıldı. |
| EmbeddingGemma 2, Türkçe istekle | – | 13 | Parça başına yaklaşık 1 sn |
| Nova 2 Lite çevirir, kelime ve commit geçmişi | 7 | 19 | 1,2 sn |
| Ergo çevirir, kelime ve commit geçmişi | 8 | 22 | 2,0 sn, çalışma kopyası hazırlanırken |
| Ergo çevirir, üstüne MiniLM | 11 | 26 | Kullanılan |
| Aynısı, istek "hangi dosyalar değişmeli?" diye sorulunca | 11 | 28 | Çeviri istemi düzelmeden önce 19'du: model soruyu cevaplıyordu |

Satırlar Python denemesinden. Uygulamadaki Kotlin kodu, daha zayıf bir toplu çeviriyle 13 ve 24 buldu; aynı çeviriyle deneme 27 bulmuştu. Yöntem bu 42 istekle seçildiği için yeni isteklerde sonuç biraz daha düşük olabilir.

**Ne kazandırıyor?** Aynı sunucu kodu ve Ergo ile "bu istek için hangi dosyalar değişmeli?" sorusu: 12 istek, üç tur, aynı anda aramalı ve aramasız (24 Aralık 2026). Yalnızca yer bulmayı ölçer; bitmiş kodla baştan sona işler ölçülmedi.

| Tur | Arama | Süre | Maliyet | Doğru |
|---|---|---|---|---|
| Dizin hazırken (2. ve 3. tur, 24 çift) | açık | 36,7 sn | 0,065 $ | 23 |
| | kapalı | 50,2 sn | 0,109 $ | 21 |
| Dizin okunurken (1. tur, 11 çift) | açık | 41,8 sn | 0,080 $ | 10 |
| | kapalı | 42,9 sn | 0,089 $ | 10 |

Arama, 35 çiftin 27'sinde daha hızlı, 29'unda daha ucuzdu. Aynı aramayı işçinin çağırdığı bir araç olarak da denedik (3. tur: 46,8 sn, 0,094 $, 12 sorudan 10'u; o turda baştan arama 38,6 sn, 0,064 $, 12'si, aramasız 49,7 sn, 0,105 $, 10'u). Bu yüzden arama işin başında yapılıyor.

**Eski sohbeti başka sözlerle bulma** (`ChatRecall`, telefon). Aramaları elle, isteğin kelimelerinden kaçınarak yazdık.

| Yöntem | İlk 1 | İlk 5 |
|---|---|---|
| Yalnızca kelimeler | 10 | 15 |
| MiniLM ve kelimeler | 12 | 21 |
| multilingual-e5-small ve kelimeler | 14 | 31 |
| EmbeddingGemma 2 | 22 | 36 |
