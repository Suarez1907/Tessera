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
| Aynısı, istek "hangi dosyalar değişmeli?" diye sorulunca | 11 | 25–28 | Çeviri istemi düzelmeden önce 19'du: model soruyu cevaplıyordu |

Satırlar Python denemesinden. Uygulamadaki Kotlin kodu, daha zayıf bir toplu çeviriyle 13 ve 24 buldu; aynı çeviriyle deneme 27 bulmuştu. Yöntem bu 42 istekle seçildiği için yeni isteklerde sonuç biraz daha düşük olabilir.

**Ne kazandırıyor?** Aynı sunucu kodu ve Ergo ile "bu istek için hangi dosyalar değişmeli?" sorusu: 12 istek, aynı anda aramalı ve aramasız (24 Aralık 2026). Yalnızca yer bulmayı ölçer; bitmiş kodla baştan sona işler ölçülmedi.

| Dizin hazırken, üç tur, 36 çift | Süre | Maliyet | Doğru |
|---|---|---|---|
| Arama açık | 38,5 sn | 0,073 $ | 35 |
| Arama kapalı | 48,0 sn | 0,107 $ | 32 |

Arama 36 çiftin 30'unda daha hızlı, 32'sinde daha ucuzdu. Kazanç, aranan dosyanın listede olmasına bağlı: listedeyken (29 çift) 44,6 sn ve 0,099 $ yerine 30,8 sn ve 0,054 $, değilken (7 çift) 62,1 sn ve 0,143 $ yerine 70,7 sn ve 0,154 $.

Denenip bırakılanlar:

- Dizin daha okunurken (1. tur, 11 çift) kazanç azdı: 41,8 sn ve 0,080 $, aramasız 42,9 sn ve 0,089 $.
- Aynı arama, işçinin çağırdığı bir araç olarak: 46,8 sn, 0,094 $, 12 sorudan 10'u. Bu yüzden arama işin başında yapılıyor.
- Listenin başında "bu bir cevap değil, önce kodu oku" demek: 40,0 sn ve 0,086 $, aramasız 45,2 sn ve 0,103 $ (12 çift). Daha çok okuttu, doğruluğu artırmadı.
- Çeviriye "hangi dosyalar" sözünü dışarıda bıraktırmak: ilk beşte 30 ve 26, şimdiki istemle 25 ve 27.

**Eski sohbeti başka sözlerle bulma** (`ChatRecall`, telefon). Aramaları elle, isteğin kelimelerinden kaçınarak yazdık.

| Yöntem | İlk 1 | İlk 5 |
|---|---|---|
| Yalnızca kelimeler | 10 | 15 |
| MiniLM ve kelimeler | 12 | 21 |
| multilingual-e5-small ve kelimeler | 14 | 31 |
| EmbeddingGemma 2 | 22 | 36 |
