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

# Godot projeleri

Repoda Gradle sarmalayıcısı yoksa ve bir `project.godot` varsa (kökte ya da iki klasör derinliğe kadar), runner Godot kontrollerini yerelde çalıştırır:

- **Sürüm ve kontroller CI'dan okunur.** `.github/workflows/*.yml` içinde indirilen Godot zip'i (`godotengine/godot` ya da `godot-builds` sürümleri) ve o işteki `--headless` komutları alınır. Örneğin `"$GODOT_BIN" --headless -- --check` ya da `godot --headless --path godot --script res://tests/x.gd`. İçe aktarma, dışa aktarma ve sürüm komutları atlanır; kabuk değişkeni isteyen argümanlar da atlanır.
- **CI'da Godot komutu yoksa** `project.godot` içindeki sürümün kararlı yayını kullanılır ve ana sahne kısa bir süre koşturulur. Çıktıda `SCRIPT ERROR` ya da `Parse Error` geçerse kontrol başarısız sayılır.
- **Motor bir kez indirilir** ve `~/.tessera/godot/<sürüm>/godot` altında kalır. Her projenin `.godot` içe aktarma önbelleği de oraya kaydedilir; sonraki işler içe aktarmayı baştan yapmaz.
- **İçe aktarma 30 dakikada bitmezse** iş başarısız sayılmaz: içe aktarılan kısım önbelleğe alınır, kontroller o işte atlanır ve doğrulama CI'da kalır.
- **Motorun yazdığı dosyalar geri alınır.** Kontrollerden sonra motorun değiştirdiği `.import` ve yeni `.uid` gibi dosyalar eski haline döner; PR'a yalnızca ajanın değişiklikleri girer.
- Ajan `run_gradle` çağırdığında bu kontroller çalışır. `run_shell` içinde `godot` ve `$GODOT_BIN` hazırdır.

| Değişken | Anlamı |
|---|---|
| `TESSERA_GODOT_HOME` | Motor ve içe aktarma önbelleğinin klasörü (varsayılan `~/.tessera/godot`). |
| `TESSERA_GODOT_BIN` | VPS'te zaten kurulu bir Godot. Verilirse indirme yapılmaz ve tüm projeler bunu kullanır. |

# Büyük değişikliklerde eleştirmen

Değişikliğin diff'i tek eleştirmen bağlamına (48.000 karakter) sığmazsa diff dosya ve hunk sınırlarından en fazla 8 parçaya bölünür. Her parça ayrı incelenir, sonuçlar birleştirilir: herhangi bir parçada engelleyici bulgu varsa düzeltme istenir, incelenemeyen bir parça varsa sonuç "tamamlanamadı" olur, asla "geçti" sayılmaz. Her parçanın kendi zaman aşımı vardır. Diff 400.000 karakteri aşarsa inceleme tamamlanamadı olarak raporlanır.
