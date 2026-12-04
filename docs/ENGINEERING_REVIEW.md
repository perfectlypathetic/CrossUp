# CrossUp — Mühendislik Değerlendirmesi ve Yol Haritası

_Tarih: 2026-12-04 · Kapsam: tüm repo (kod, build, CI/CD, güvenlik, süreç)_

## 1. Özet

Çekirdek algoritmalar (grid parser, çıkarım, planlayıcı, endgame solver) iyi ayrıştırılmış ve kısmen test edilmiş; `PixelSource` soyutlaması ve GCM/AndroidKeyStore ile token saklama gibi olgun kararlar var. Zayıf noktalar **kodun kendisinden çok etrafındaki mühendislik altyapısındaydı**: repo hijyeni, imzalama güvenliği, build tekrarlanabilirliği, süreç.

## 2. Bu turda yapılanlar

| Alan | Önce | Sonra |
|---|---|---|
| Repo hijyeni | `app/build/` (2.651 dosya), `.gradle/`, 346 KB repo dökümü Git'te izleniyordu; `.git` 81 MB | Hepsi izlemeden çıkarıldı; `.gitignore` genişletildi; `.gitattributes` (LF, binary, `-diff` büyük sözlük) + `.editorconfig` |
| Kod düzeni | 23 dosya tek klasörde, `package` bildirimleri ise `ai/game/parser/service` | Klasör = paket (Kotlin resmi konvansiyonu); IDE gezinmesi ve sahiplik netleşti |
| Build | Gradle wrapper yok, CI `gradle-version` ile kuruyordu; sürümler dağınık | Doğrulanmış (SHA-256) Gradle 8.11.1 wrapper, `gradle/libs.versions.toml` sürüm kataloğu, build cache + paralel |
| İmzalama | Parola `crossup123` build betiğinde sabit kodlu | Kodda parola yok; env → gradle property; CI'da anahtar yoksa net hata; yerelde debug key'e düşer |
| CI/CD | Tek iş: test + release her push'ta; PR desteği yok | `verify` (test + lint raporu, PR'larda da) → `release` (sadece `main`); concurrency iptali, timeout, artefakt, APK SHA-256, otomatik sürüm notları, anahtar dosyası iş sonunda silinir |
| Bağımlılık yönetimi | Manuel | Dependabot (Gradle haftalık, Actions aylık) |
| Push betiği | `git add -A` + "Auto: Update X and 1741 more" | Derleme çıktısı / anahtar / >10 MB dosya engeli, özel mesaj parametresi, Conventional Commit önekleri, commit gövdesinde dosya istatistiği |
| Kod | `CloudSync` yazma mantığı iki kez kopyalanmıştı; `CaptureService` (1.114 satır) ve `GameController` (1.356 satır) çok sorumlulukluydu | `CloudSync` tek `writeSnapshot()` ile birleştirildi; `CaptureService` → 607 satır (`ScreenCapturer`, `StartupFilterChecker`, `NoteOverlayController`), `GameController` → 884 satır (`ScoreTracker`, `BoardNoteManager`) ayrıştırıldı |
| Eşzamanlılık | `MainActivity`, `ReviewActivity`, `CaptureService`, `UpdateService` içinde ham `Thread {}` kullanımları vardı | Tümü `AppScope` / lifecycle-aware `uiScope` / `UpdateService` coroutine kapsamına geçirildi (0 ham `Thread {}`) |
| Güncelleyici güvenliği | `Updater` APK bütünlüğünü yalnızca boyutla kontrol ediyordu | Release'teki `.apk.sha256` dosyasını indirip indirilen APK'nın SHA-256 özetini doğrular; uyuşmazlıkta dosyayı silip kurulumu reddeder |
| Test & doğrulama | 16 test (`TdkDbTest` hata veriyordu); yerelde JDK kurulu değildi | `TdkDbTest` kök fikstürü düzeltildi; `UpdaterChecksumTest`, `GridParserTest`, `LetterFpAndDbTest`, `ScoreTrackerTest`, `BoardNoteManagerTest` eklendi (**31 test**); yerelde JDK 17 ile `testDebugUnitTest`, `assembleDebug`, `lintDebug` doğrulandı |
| Dokümantasyon | Yok | `README.md` (mimari diyagram, build, release, güvenlik), bu belge |

## 3. Yol haritası (öncelik sırasıyla)

### P0 — Güvenlik (kullanıcı aksiyonu gerekli)
- **İmza anahtarını döndür.** Anahtar + parola herkese açık repoda. Adımlar README → "Güvenlik / imzalama". Sonra `crossup.keystore.b64` silinir ve CI'daki geçiş bloğu kaldırılır.
- **Git geçmişini temizle (isteğe bağlı).** `git filter-repo --path app/build --path .gradle --invert-paths` ile 81 MB → birkaç MB. Geçmişi yeniden yazar; diğer PC'lerde yeniden klonlama gerekir.

### P1 — Mimari
- **Büyük sınıfları daha da sadeleştir.**
  - `CaptureService` içindeki ana overlay paneli (`OverlayPanelController`) ve `askLetter` diyaloğu ayrılabilir.
  - `GameController` içindeki `localCands` / ipucu çözümleme zinciri (`ClueResolver`) ve analiz orkestrasyonu (`TurnLoop` / `sealed interface TurnState`) ayrılabilir.
- **Singleton → bağımlılık enjeksiyonu.** `ClueDb.get(ctx)`, `LetterDb.get(ctx)`, `TdkDb.get(ctx)`, `PendingStore.get(ctx)` gizli global durum; test edilmesi zor. İlk adım: arayüz + constructor injection (manuel DI, ör. `AppContainer`); büyüyünce Hilt.
- **UI katmanı.** Arayüz tamamen koddan kuruluyor (`res/` yok). Orta vadede Jetpack Compose + `ViewModel`; kısa vadede metinleri `strings.xml`'e taşıyıp (yerelleştirme), uygulama ikonu ve Material tema eklemek.

### P1 — Test & kalite
- `Planner` ve `EndgameSolver` için altın (golden) senaryo testleri; gerçek ekran görüntülerinden regresyon seti (`app/src/test/resources/boards/*.png` + beklenen `ParsedBoard` JSON'u).
- Statik analiz: `detekt` + `ktlint` Gradle eklentileri, CI'da `verify` işine.
- Lint baseline oluşturup `abortOnError = true`'ya geçmek.

### P2 — Performans & veri
- **Sözlük ön-indeksleme.** `assets/tdk.txt` (4 MB, ~57k satır) her soğuk açılışta satır satır ayrıştırılıyor. Build zamanında ikili/sıkıştırılmış trie veya SQLite (FTS) üretmek açılışı ve belleği ciddi düşürür.
- `ClueDb`/`LetterDb`/`PendingStore` JSON'dan **Room/SQLite**'a: atomik yazma, şema sürümleme, kısmi okuma.
- `CloudSync` tüm veritabanını her seferinde yeniden yazıyor; artan (delta) eşitleme veya sürüm vektörü.

### P2 — Ürün / platform
- `applicationId = com.example.crossup` Play Store'a kabul edilmez. Yayın hedefi varsa `io.github.perfectlypathetic.crossup` gibi bir kimliğe geçilmeli (yeni uygulama sayılır → anahtar döndürmeyle aynı anda yapmak mantıklı).
- `targetSdk 35`: edge-to-edge zorunlu olduğundan koddan kurulan arayüzde inset düzeltmeleri gerekir; ayrı PR.
- Çökme raporlama: şu an `GameLog` dosyaya yazıyor. Opt-in Crashlytics/Sentry veya en azından çökme logunu tek dokunuşla paylaşma.
- ProGuard: `-keep class com.google.mlkit.** { *; }` çok geniş (ML Kit kendi consumer kurallarını taşır); kaldırılırsa APK küçülür — cihazda doğrulanarak.

### P3 — Süreç
- `main`'e doğrudan push yerine kısa ömürlü dal + PR (verify işi zaten PR'da çalışıyor), branch protection: "verify geçmeden merge yok".
- Semantik sürüm (`versionName` = `1.N` yerine `MAJOR.MINOR.PATCH` + `versionCode` = run number).
