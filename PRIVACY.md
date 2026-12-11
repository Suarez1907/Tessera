# Gizlilik politikası

Tessera, kendi API anahtarlarınla ve kendi sunucunla çalışan bir kodlama ajanıdır. Uygulamanın geliştiricisi hiçbir sunucu işletmez ve senden veri toplamaz.

## Hangi veri nereye gider

| Veri | Nereye | Ne zaman |
|---|---|---|
| Mesajların, plan ve özetler | Ayarlarda anahtarını girdiğin yapay zeka servisleri: Google Gemini, DeepSeek, OpenRouter, Anthropic Claude, Qwen, NVIDIA NIM, AWS Bedrock, Azure AI | Bir görev çalıştırdığında |
| Depo kodu (okunan dosyalar, diff'ler) | Aynı servisler ve GitHub | Ajan dosya okuduğunda veya commit attığında |
| GitHub token'ı | Yalnızca GitHub API adresi | GitHub çağrılarında |
| Görev, depo adı, kısa ömürlü token | Ayarladığın VPS (kendi sunucun) | VPS modu açıkken |
| Çökme kayıtları, maliyet defteri, hafıza | Yalnızca cihazında | Her zaman |

Anahtarlar cihazda şifreli saklanır (EncryptedSharedPreferences). Gönderilen metinlerde gizli anahtar kalıpları maskelenir. Ayarlar ekranı ekran görüntüsüne kapalıdır (FLAG_SECURE).

## Onay

İlk mesaj cihazdan çıkmadan önce uygulama verilerin nereye gideceğini listeler ve onay ister. Onayı Ayarlar > "Veri paylaşımı onayı" ile geri alabilirsin.

## Silme

Uygulamayı kaldırmak cihazdaki her şeyi siler. Servislere gönderilen veriler o servislerin kendi politikalarına tabidir.

## Zararlı çıktı bildirme

Hatalı veya zararlı bir çıktıyı GitHub'da bir issue açarak bildirebilirsin: https://github.com/Suarez1907/Tessera/issues
