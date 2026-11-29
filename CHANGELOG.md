# Changelog

Sürüm numarası `versionName` = `1.1.<build no>`; `versionCode` her derlemede artar, bu yüzden yeni APK eskisinin üzerine güncelleme olarak kurulabilir.

## 1.1 (build 245+)

### Eklenenler
- **Sadece Ücretsiz Modeller ($0) modu:** Ayarlar'dan açılınca ajan yalnızca ücretsiz model kullandırır; ajan editör referansı tek kaynaktan yönetilir.
- **Yetenek (skill) kataloğu ajan istemine bağlandı:** `SkillCatalogPrompt` ajan bağlamına giriyor, `SkillsScreen`'de yıldızlı yetenekler senkronize ediliyor.
- **Öz-evolüsyon ekranı:** self-improvement motoru, evo günlüğü ve bekleyen self-PR'lar uygulama içinden izleniyor.
- **Orkestratör / plan kartı:** karmaşık görevler plan adımlarına bölünüyor, sohbette plan kartı ve duraklatma var.
- **Bulut araçları:** GitHub tokenı ile dosya dönüştürme (markitdown) ve ek belge okuma.

### İyileştirmeler
- `AgentBilling` `Agent`'tan ayrıldı (daha küçük ve test edilebilir modül).
- Commit öncesi yerel ön kontroller (parantez dengesi, katı JSON/XML) ve commit guard'ları sıkılaştırıldı.
- CI akışı: hızlı ön kontrol sıcak VPS üzerinde çalışıp yalnızca erişilemezse GitHub Actions'a düşüyor; art arda commit'lerde sadece sonuncusu derleniyor.
- Maliyet takibi: token önizlemesi, önbellek isabet oranı ve istek anatomisi özetleri iyileştirildi.

### Düzeltmeler
- Gemini bağlam önbelleğinin süre dolmadan yenilenmesi.
- Ücretsiz model seçiminde ajan/summarizer referanslarının tutarsızlığı.
- Doküman ekleme ve görsel ekleme akışlarındaki hata mesajları.
