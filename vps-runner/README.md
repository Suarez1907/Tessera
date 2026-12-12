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
