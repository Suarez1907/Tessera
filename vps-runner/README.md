# VPS Runner eşzamanlılık yapılandırması

VPS runner, işlerin ve LLM isteklerinin eşzamanlılığını iki ortam değişkeniyle sınırlar. Her iki değişken de **pozitif tam sayı** olarak okunur. Boş, geçersiz veya sıfırdan küçük/eşit bir değer verilirse ilgili varsayılan kullanılır.

## `TESSERA_MAX_CONCURRENT_JOBS`

Aynı anda çalışabilecek en fazla iş sayısını belirler. Varsayılan değer **3**'tür. Manuel `POST /v2/jobs` istekleriyle oluşturulan işler ve autopilot işleri aynı FIFO kuyruğunu ve sınırı kullanır.

- Slot hemen varsa iş doğrudan başlar ve ek bir `queued` olayı yayınlanmaz.
- Sınır doluysa iş `queued` durumunda bekler. Mevcut SSE altyapısı üzerinden `event=queued`, `jobId` ve **1 tabanlı** `queuePosition` alanlarını taşıyan bir olay yayınlanır. Kuyruk değiştiğinde kalan işlerin güncel konumları yeniden yayınlanır.
- Çalışan bir iş başarı, hata veya iptalle sona erdiğinde slot bırakılır ve sıradaki uygun iş başlatılır.
- Kuyruktayken iptal edilen iş kuyruktan kaldırılır ve çalıştırıcıya hiç gönderilmez.

Örnek:

```sh
export TESSERA_MAX_CONCURRENT_JOBS=3
```

## `TESSERA_MAX_CONCURRENT_PER_MODEL`

Aynı `(baseUrl, model)` çiftine gönderilebilecek eşzamanlı LLM isteği sayısını sınırlar. Varsayılan değer **4**'tür. Sınır süreç genelinde uygulanır; farklı `baseUrl` veya `model` değerlerine sahip istekler bağımsız semaforlar kullanır ve birbirini beklemez.

Permit bekleyen çağrılar watchdog'a ilerleme veya heartbeat olarak sayılmaz; ancak bu bekleme watchdog zaman aşımı kapsamında da değildir. Permit yalnızca gerçek LLM çağrısı sırasında tutulur ve çağrı hata veya iptalle sonuçlansa bile bırakılır.

Örnek:

```sh
export TESSERA_MAX_CONCURRENT_PER_MODEL=4
```

# Çalışma döngüsü ve katmanlar

Kodu yazan döngü sade tutulur: model araç çağırır, sonucunu görür ve işi `finish` ile bitirir. Konuşma geçmişine yalnızca ekleme yapılır; böylece sağlayıcının önbelleği işler. Geçmiş ancak 150 bin token'da kısaltılır (önbellekten okuması çok ucuz modellerde 240 bin, uzun istemi pahalı satan modellerde o sınırın hemen altında) ve son 20 mesaj olduğu gibi kalır. Geri kalan her şey bu döngünün üstünde bir katmandır. Hata veren katman o iş için kapanır, iş sürer.

| Katman | Ne yapar | Ek maliyet |
|---|---|---|
| `map` | Görevde geçen adların koddaki yerini ilk mesajda gösterir. | yok |
| `start` | 8–12 yanıt boyunca hiç düzenleme yapılmazsa görevde yazıp kodda henüz olmayanları sayar. | yok |
| `batch` | Tek çağrılı yanıtlar art arda gelirse birkaç çağrıyı bir arada ister. | yok |
| `loop` | Aynı çağrı ya da aynı hata yinelenince uyarır. | yok |
| `stuck` | Aynı hata üç farklı düzenlemeden sağ çıkarsa başka bir neden aramasını ister. | yok |
| `wrapup` | İlk yeşil testte görevi ve açık kalanları yeniden gösterir. | yok |
| `landing` | Bütçenin ya da turların %65'i ve %88'i dolunca haber verir. | yok |
| `merge` | `finish` sırasında dosyalarda çakışma işareti ya da yarım kalmış bir rebase varsa işi bitirmez. | yok |
| `downloads` | İşin indirdiği şeyleri (5 MB ve üstü yeni dosya, proje içine klonlanan depo) bitişten önce söyler. Bunlar ve kurulan paketler (`node_modules`, Python ortamı) hiçbir commit'e girmez; kullanıcı dosyanın adını ya da yolunu yazarsa girer. | yalnızca indirme varsa bir tur |
| `contract` | `finish` sırasında görevde açıkça yazan dosya, bildirim ve beklentileri kodla karşılaştırır. | yok |
| `verify` | `finish` sırasında değişen türleri anan testleri koşar. | derleme süresi |
| `suite` | Modelin istediği bütün Android test takımını önce aynı testlere indirir. | yok |
| `checkpoint` | Sınıra takılan işin kodu derlenmiyorsa testten geçen son hâle döner. | yok |
| `architect` | Mimar rolündeki modele iki yerde danışır: işçi koda baktıktan sonra bir plan, işçi aynı hatada takılırsa en çok iki kez yol. Konuşmayı işçi yürütür. | danışma başına bir çağrı; kapalı. Ergo mimar, Qwen4-35B işçiyken beş görevde koşan yedi işin hiçbirinde sonucu değiştirmedi; beşi %38–75 yavaşladı, ikisi %18 hızlandı, maliyet yaklaşık dokuz katına ya da daha fazlasına çıktı. |
| `tests_first` | Görev bir hatayı anlatıyorsa önce başarısız bir test ister. | birkaç çağrı; yalnız ucuz modellerde |
| `think` | Modeli yüksek düşünme düzeyiyle çalıştırır. | daha uzun yanıtlar; yalnız ucuz modellerde |
| `think_cap` | 20 bin karakteri aşan düşünmeyi keser. Düşünce konuşmada kalır, sonraki yanıt düşük düşünme düzeyiyle işe geçer. | kesilen her düşüncede geçmişin bir kez önbelleksiz okunması |
| `review` | Bitmeden önce değişikliği bir kez inceletir. | bir çağrı; ölçülen 20 işte hiçbir şey bulmadığı için kapalı |
| `swarm` | Büyük görevi kendiliğinden kollara böler. | kol başına bir konuşma; kapalı. Uygulamadaki paralel sürü ayarı bundan bağımsız çalışır. |

## Araçlar

Model dosya okur, arar, düzenler ve komut çalıştırır. Bunların yanında:

- **İnternet:** `web_search` açık kaynaklara aynı anda sorar: DuckDuckGo, Stack Overflow, GitHub (kayıtlar ve depolar), MDN, Hacker News ve Wikipedia. DuckDuckGo sunucu adreslerinden çoğunlukla insan doğrulaması ister; o zaman altı saat boyunca sorulmaz ve öteki kaynaklar yanıtlar. Stack Overflow anahtarsız günde 300 aramayla sınırlıdır. `web_fetch` bir sayfayı metin olarak okur; iç ağ adresleri kapalıdır. Dışarıdan gelen metin modele talimat değil veri olarak verilir. Değerlendirme işlerinde (`evalOnly`) iki araç da yoktur.
- **Görsel dosya:** `read_file` bir ekran görüntüsünü ya da ikonu modele görsel olarak gösterir.
- **Sayfa:** `view_page` yaptığı sayfayı sunucudaki tarayıcıda açar, konsol hatalarını, bozuk istekleri ve taşmayı bildirir ve ilk ekranı modele gösterir. `serve` alanındaki komut yalnız bakış süresince çalışır. Tarayıcı kurulu değilse araç sunulmaz.

Modelin gördükleri istemcide de gösterilebilir: `tool_result` olayındaki `picture` sayısı, `GET /v2/jobs/{id}/pictures/{sayı}` ile alınan küçük bir JPEG'i gösterir. Son 100 işin görselleri, iş başına en çok 30 tane saklanır.

## Sohbet

`POST /v2/jobs` gövdesinde `conversation` alanı varsa iş, bir sohbetin mesajıdır: `{"id": "...", "message": "kullanıcının yazdığı", "history": [{"role": "user", "text": "..."}]}`. İstemci kullanıcının her mesajını ayrı iş olarak gönderir. Neyin gerektiğine model karar verir:

- **Sohbet ve soru:** Düz yanıtla biter. Derleme, commit ve PR olmaz. Bitiş olayında `answered: true` ve `answer` bulunur.
- **Kod işi:** Yukarıdaki döngü ve denetimlerle yürür, taslak PR ile biter. Sonraki mesaj aynı PR'a ekler; PR birleşmişse yeni PR açılır.
- **Kaldığı yerden sürme:** Konuşma `conversations/` klasöründe 13 gün saklanır (gizli değerler maskelenir). Sonraki mesaj önceki okumaları ve değişiklikleri bilerek, sağlayıcının önbelleğinden başlar. Durdurulan ya da teslim edilemeyen değişiklik çalışma kopyasına geri konur; arada değişen dosyalar modele söylenir.
- **Geri alma:** Kullanıcı vazgeçerse model dosyaları eski hâline getirir. Açık PR'ın getirdiği her şey geri alındıysa PR kapatılır ve bitiş olayında `prClosed: true` bulunur; bir bölümü geri alındıysa aynı PR'a eklenir.
- **Geri sarma:** İstemci sohbeti önceki bir mesajda kestiyse `conversation.wentBack: {"at": 4, "keepsCode": false}` gönderir (`at`: gönderilen geçmişte kesme yerinden önceki girdi sayısı). Kod da o ana döner. Açık PR'a, sohbetin sonradan eklediklerini geri alan bir commit eklenir; dal zorla itilmez. Sonradan açılan PR'lar kapatılır, teslim edilmemiş değişiklik o anki hâliyle geri gelir. Birleşmiş PR'a dokunulmaz; dala başkası da commit eklediyse dal olduğu gibi kalır. Ne olduğunu `code_back` olayı anlatır (`message`, `details`, `failed`). `POST /v2/jobs/go-back` aynı gövdeyle bunu hemen ve modelsiz yapar. `keepsCode: true` yalnız konuşmayı keser.
- **Çatallama:** `conversation.splitFrom` başka bir sohbetin kimliğidir. Yeni sohbet onun o ana kadarki konuşmasını ve kodunu, teslim edilmemiş bir değişiklik olarak devralır ve kendi PR'ını açar. Eski sohbet ve PR'ları değişmez.
- **CI ve çakışma:** Sonraki mesajda model, açık PR'ın hedef dalla çakışıp çakışmadığını ve CI'ın hangi adımda neden geçmediğini bilir. Başarısız adımın bütün çıktısı çalışma kopyasında `.tessera/tmp/ci-<ad>.log` dosyasında durur.
- **Değişen dallar:** Hedef dal iş sürerken ilerlediyse değişiklik üzerine taşınır. Çakışırsa hedef dal birleştirilir ve model çakışmayı dosyalarda çözer. İşin kendi dalına bu sırada başkasının gönderdiği commit'ler de birleştirilir; birleşmiyorsa iş hatayla biter ve üzerlerine yazılmaz.
- **Sıra:** Sohbet mesajı dolu sunucuda da hemen başlar, ancak dosya değiştirmeden ya da derlemeden önce sıradan yer alır.
- **İş sürerken yazılan mesaj:** `POST /v2/jobs/{id}/messages {"text": "...", "images": [...]}` çalışan işe ulaşır; model onu bir sonraki adımından önce okur. CI beklenirken gelen soru da yanıtlanır, istenen değişiklik aynı PR'a eklenir. İş bitmek üzereyse 409 döner ve okunmayan mesajlar bitiş olayındaki `unreadMessages` alanında geri gelir.
- **Görsel:** `conversation.images` ve mesajdaki `images` alanı en çok on görsel taşır: `{"mime": "image/jpeg", "data": "<base64>"}`. Görebilen model görselin kendisini alır. Göremeyen model (örneğin Ergo) için işin görebilen başka bir modeli, Bedrock'ta Nova 2 Lite, görselde ne olduğunu yazar; `pictures` olayı bu metni ve modeli gösterir. Görebilen model yoksa işçi bunu kullanıcıya söyler.
- **Canlı metin:** `GET /v2/jobs/{id}/events` isteğine `X-Tessera-Live: 1` başlığı eklenince yazılmakta olan yanıt da `live` olaylarıyla gelir (`offset` kadar karakter kalır, `text` eklenir). Bu olaylar saklanmaz.

Yerel testleri son beş PR'da CI ile aynı sonucu veren depolarda iş, CI'ı beklemeden biter (`ciStatus: "BACKGROUND"`). Sonuca göre davranan istemci, örneğin yeşil CI'da kendiliğinden birleştiren uygulama, `ciInBackground: false` gönderir; iş o zaman sonucu bekler.

`conversation` göndermeyen istemci ve `wheel`/`minimal` döngüleri eskisi gibi `prompt` ile çalışır.

## Claude modelleri ve düşünme düzeyi

`https://api.anthropic.com` adresindeki, Amazon Bedrock'taki (`bedrock-runtime`) ve `/anthropic` ile biten uyumlu adreslerdeki Claude modelleri Anthropic'in kendi Messages API'siyle çağrılır. Araçlar, kurallar ve konuşma önbelleğe alınır, modelin düşünceleri ona aynen geri verilir. Model isteği güvenlik kuralları gereği yanıtlamazsa iş nedenini söyleyerek biter.

`modelBindings` satırlarındaki `effort` alanı o modelin ne kadar düşüneceğini seçer: `low`, `medium`, `high`, modeli destekliyorsa `xhigh` ve `max`. Boş bırakılırsa döngü seçer. Claude'da düzey iş boyunca değişmez, çünkü değişince konuşma önbelleğe yeniden yazılır.

## Ayarlar

Bir katmanı runner'ın tümünde açıp kapatmak için `TESSERA_CORE_<KATMAN>` değişkeni (`0` ya da `1`), tek bir işte `harnessFlags` alanı kullanılır: `{"TESSERA_CORE_MAP": false}`. Evrim `map`, `start`, `batch`, `wrapup`, `tests_first` ve `review` katmanlarını tekrar koşularında açıp kapatarak ölçer.

| Değişken | Anlamı |
|---|---|
| `TESSERA_CORE_HARNESS` | `1` (varsayılan): döngü adı vermeyen işler bu döngüde koşar. `0`: eski çark döngüsünde koşar. Tek bir iş kendi döngüsünü `harness` alanıyla seçer (`core`, `wheel`, `minimal`). |
| `TESSERA_EVAL_NETWORK` | `1`: değerlendirme işlerinde (`evalOnly`) ajanın komutları tüm ağa çıkabilir. Varsayılanda yalnızca paket depolarına çıkarlar, çünkü herkese açık bir depoda yanıt GitHub'dan indirilebilir. |
| `TESSERA_GITHUB_API` | GitHub yerine konuşulacak adres; gerçek PR açmadan deneme yapmak için. Boşsa `https://api.github.com`. |
| `VPS_RUNNER_DATA_DIR`, `VPS_RUNNER_WORKTREES_DIR` | İş geçmişi ve çalışma kopyalarının klasörleri. Aynı makinedeki ikinci bir runner ikisini de ayrı almalıdır. |

# Godot projeleri

Repoda Gradle sarmalayıcısı yoksa ve bir `project.godot` varsa (kökte ya da iki klasör derinliğe kadar), runner Godot kontrollerini yerelde çalıştırır:

- **Sürüm ve kontroller CI'dan okunur.** `.github/workflows/*.yml` içinde indirilen Godot zip'i (`godotengine/godot` ya da `godot-builds` sürümleri) ve o işteki `--headless` komutları alınır. Örneğin `"$GODOT_BIN" --headless -- --check` ya da `godot --headless --path godot --script res://tests/x.gd`. İçe aktarma, dışa aktarma ve sürüm komutları atlanır; kabuk değişkeni isteyen argümanlar da atlanır.
- **CI'da Godot komutu yoksa** `project.godot` içindeki sürümün kararlı yayını kullanılır ve ana sahne kısa bir süre koşturulur. Çıktıda `SCRIPT ERROR` ya da `Parse Error` geçerse kontrol başarısız sayılır.
- **Motor bir kez indirilir** ve `~/.tessera/godot/<sürüm>/godot` altında kalır. Her projenin `.godot` içe aktarma önbelleği de oraya kaydedilir; sonraki işler içe aktarmayı baştan yapmaz.
- **İçe aktarma 30 dakikada bitmezse** iş başarısız sayılmaz: içe aktarılan kısım önbelleğe alınır, kontroller o işte atlanır ve doğrulama CI'da kalır.
- **Motorun yazdığı dosyalar geri alınır.** Kontrollerden sonra motorun değiştirdiği `.import` ve yeni `.uid` gibi dosyalar eski haline döner; PR'a yalnızca ajanın değişiklikleri girer.
- Ajan `run_gradle` çağırdığında bu kontroller çalışır. `run_shell` içinde `godot` ve `$GODOT_BIN` hazırdır; işçi bunu ve teslimden önce koşacak kontrolleri baştan bilir. Kendi koşuları da önceki işin içe aktarmasından başlar.

| Değişken | Anlamı |
|---|---|
| `TESSERA_GODOT_HOME` | Motor ve içe aktarma önbelleğinin klasörü (varsayılan `~/.tessera/godot`). |
| `TESSERA_GODOT_BIN` | VPS'te zaten kurulu bir Godot. Verilirse indirme yapılmaz ve tüm projeler bunu kullanır. |

# Rust projeleri

`Cargo.toml` kökte ya da `backend/` altındaysa ve makinede cargo varsa Rust kodu yerelde, Docker'sız denetlenir. Bir değişiklik hem Rust'a hem Gradle'a dokunuyorsa ikisi de koşar, yalnız birine dokunuyorsa öteki koşmaz.

- **`finish` sırasında** yalnız değişikliğin ilgilendirdiği testler koşar: değişen modüllerin birim testleri, aynı crate'te ve onu kullanan crate'lerde değişen adları anan testler. Böyle bir testi olmayan crate yalnızca derlenir.
- **Teslimden önce** `cargo fmt` ve `cargo clippy --all-targets` koşar. Biçim, reponun öteki dosyaları da biçimliyse düzeltilir. Derleme hatası her dosyada, uyarı ise yalnız değişen dosyada ve öteki dosyalar uyarısızsa engeldir.
- **Derleme klasörü işten işe geçer** (`/opt/workspaces/cargo-build/<repo>`; en çok üç depo, depo başına 6 GB, 14 gün). Aynı anda tek işin olur. Taşınan klasörde projenin kendi kodu her zaman yeniden derlenir, yalnız kütüphaneler hazır gelir: cargo yalnızca dosya saatlerine baktığından, eski saatli bir çalışma kopyasında başka işin kodunu "geçti" diye gösterebilir.
- **Hata ayıklama bilgisi kapalıdır** (`CARGO_PROFILE_DEV_DEBUG=0`, ortamda başka bir değer yoksa). TaktikX'in backend'inde, dört çekirdekli bir makinede ölçüldü: ilk derleme 101 s yerine 84 s, klasör 7,6 GB yerine 2,1 GB; devralınan klasörle sonraki işin ilk derlemesi 35–41 s.
- Makinede cargo yoksa eskisi gibi Docker'da `cargo fmt --check`, `clippy` ve `test` koşar.

`~/.cargo/bin`, `~/go/bin`, `~/.bun/bin`, `~/.deno/bin` ve `~/.dotnet` klasörlerindeki araçları, servis onları `PATH`'inde görmese de ajanın komutları bulur. Makinede olmayan bir araç yüzünden başlamayan denetim (örneğin kurulu olmayan pytest) başarısız test sayılmaz ve işi durdurmaz.

# Büyük değişikliklerde eleştirmen

Değişikliğin diff'i tek eleştirmen bağlamına (48.000 karakter) sığmazsa diff dosya ve hunk sınırlarından en fazla 8 parçaya bölünür. Her parça ayrı incelenir, sonuçlar birleştirilir: herhangi bir parçada engelleyici bulgu varsa düzeltme istenir, incelenemeyen bir parça varsa sonuç "tamamlanamadı" olur, asla "geçti" sayılmaz. Her parçanın kendi zaman aşımı vardır. Diff 400.000 karakteri aşarsa inceleme tamamlanamadı olarak raporlanır.

# CI'ı beklememek (ölçülerek)

Bir iş PR'ı açtıktan sonra eskiden GitHub CI'ın bitmesini 25 dakikaya kadar bekliyordu. Artık bu bekleme ölçüme bağlı:

- **Ölçüm (gölge mod).** Her iş CI'ı bekler ve ilk push'un CI sonucunu `/opt/workspaces/ci-parity-worktrees.jsonl` dosyasına yazar: yerel doğrulama geçti mi, CI ne dedi. Yerel doğrulamanın çalışmadığı işler (Gradle'sız, Godot'suz ya da içe aktarması bitmemiş) kanıt sayılmaz.
- **Güven.** Bir repoda yerel doğrulamanın geçtiği son 5 ölçümün hepsinde CI da yeşilse repo güvenilir sayılır. Bundan sonra işler CI'ı beklemeden biter. PR gövdesine `<!-- tessera:local-verified -->` işareti konur. İş akışları bu işareti tanıyorsa taslakta ağır işleri atlar ve PR incelemeye hazır (`ready_for_review`) işaretlenince çalıştırır.
- **Arka plan takibi.** CI, PR hazır işaretlendikten sonra başlayan koşulardan okunur (en fazla 72 saat). Kırmızıysa bu bir "yerel kaçırdı" ölçümü olur ve repo hemen gölge moda döner. Aynı dalda bir onarım işi açılır; PR başına en fazla 2 onarım işi açılır.
- **Denetim.** Güvenilir repoda da her 10. iş CI'ı bekler, böylece ölçüm hiç durmaz.
- **İş içi CI onarımı** en fazla 2 tur (`maxCiRepairCycles` 0–2).
- Sonuçlar `GET /v2/jobs/ci-parity` ile okunur ve uygulamanın tanılama paketine girer.

Takip bellekte tutulur. Koşucu yeniden başlatılırsa o anda izlenen PR'ların sonucu ölçülmez; repo güveni dosyadan okunduğu için korunur.
