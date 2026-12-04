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

## 3. İkinci turda yapılanlar (Kurumsal Kalite & İşleyiş İyileştirmeleri)

| Alan | Önce | Sonra |
|---|---|---|
| CI & Güncelleyici güvenliği | `build.yml` eski `crossup.keystore.b64` + `crossup123` geçiş bloğunu taşıyordu; `Updater` URL alan adını doğrulamıyordu | Geçiş bloğu kaldırıldı (CI gizli anahtarları zorunlu). `Updater.isTrustedDownloadUrl` yalnızca HTTPS + güvenilir GitHub alan adlarına izin verir; APK `.part` dosyasına inip SHA-256 doğrulandıktan sonra atomik taşınır |
| Veri dayanıklılığı | `ClueDb`, `LetterDb` ve `PendingStore` dosya yazma ve bozuk dosya kurtarmayı ayrı ayrı kopyalıyordu (`LetterDb`'de `.bak` yoktu) | Ortak `AtomicJsonFile` (`.tmp` + `fd.sync()` + `.bak` yedeği + `Files.move(..., ATOMIC_MOVE)` + bozuk dosya karantinası) ile üç depo da çökme dayanıklı hale getirildi |
| `TdkMatcher` ayrıştırması | 1.276 satırlık `TdkMatcher` içinde OCR, metin birleştirme ve kural/TDK çözümü iç içe, `lastReason`/`lastJoins` paylaşılıyordu | Saf Kotlin, durumsuz `ClueTextJoiner` ve `ClueSolver` ayrıldı (`TdkMatcher` 797 satıra indi); eşzamanlı çağrılar için `MatchResult` ile iş parçacığı güvenli hale geldi |
| Açılış & analiz hızı | TDK sözlüğü ilk `Analiz` basışında yükleniyordu; `GameController` ipuçlarını tek tek çözüyordu | `CrossUpApp` (`Application`): süreç başlangıcında `GameLog` başlatır, debug'da `StrictMode` açar ve `TdkDb`'yi arka planda ön-ısıtır. `GameController.analyze()` ipucu çözümünü `Semaphore(4)` ile paralel yürütür |
| Ürün & Overlay UX | `res/` klasörü, uygulama ikonu ve bildirim ikonu yoktu; overlay konumu her açılışta sıfırlanıyordu | Uyarlanabilir + temalı (`monochrome`) uygulama ikonu, bildirim ikonu, `strings.xml`/`themes.xml`; sürüklenen overlay konumu kalıcı (`SharedPreferences`), tek dokunuşla daralt/genişlet (`▾`/`▴`) |
| Test kapsamı | 31 birim testi (`Planner` ve `TdkMatcher` çözücüleri 0 test) | **49 birim testi**: `PlannerTest` (5), `ClueSolverTest` (4), `ClueTextJoinerTest` (5), `AtomicJsonFileTest` (3) ve `UpdaterChecksumTest` URL testleri eklendi |

## 4. Yol haritası (kalan stratejik adımlar)

### P0 — Süreç & Git Hijyeni
- **Branch protection & PR akışı:** `main`'e doğrudan push yerine kısa ömürlü dal + PR; `verify` işi geçmeden merge kilidi.
- **Git geçmişi / kök temizliği (isteğe bağlı):** Eski `crossup.keystore.b64` ve `app/build/` geçmişini `git filter-repo` ile temizlemek; kök dizindeki izlenmeyen `perfectlypathetic-crossup-*.txt` dökümünü kaldırmak.

### P1 — Mimari & Kalite Kapıları
- **Büyük sınıfları daha da sadeleştir:** `CaptureService` içindeki ana overlay paneli (`OverlayPanelController`) ve `askLetter` diyaloğu; `GameController` içindeki `applyNotes` / analiz orkestrasyonu.
- **Singleton → Bağımlılık Enjeksiyonu:** `ClueDb.get(ctx)`, `LetterDb.get(ctx)`, `TdkDb.get(ctx)`, `PendingStore.get(ctx)` yerine arayüz + constructor injection (`AppContainer` veya Hilt).
- **Statik analiz & Lint kapısı:** `detekt` + `ktlint` Gradle eklentileri; lint baseline oluşturup `abortOnError = true` ile `verify` işini katılaştırmak.
- **Altın (golden) regresyon seti:** Gerçek ekran görüntülerinden `app/src/test/resources/boards/` regresyon testleri.

### P2 — Performans, Veri & UI Modernizasyonu
- **Sözlük ön-indeksleme:** `assets/tdk.txt` (4 MB, ~57k satır) yerine build zamanında üretilen ikili trie veya SQLite FTS.
- **Room / SQLite:** `ClueDb` / `LetterDb` / `PendingStore` için şema sürümleme, kısmi sorgu ve artan (delta) bulut eşitleme.
- **UI katmanı:** `MainActivity` ve `ReviewActivity` için Jetpack Compose + `ViewModel` + tam yerelleştirme (`strings.xml`).

### P3 — Ürün / Dağıtım
- **`applicationId` dönüşümü:** Play Store yayın hedefi varsa `com.example.crossup` → `io.github.perfectlypathetic.crossup` geçişi.
- **`targetSdk 35` uyumu:** Edge-to-edge zorunluluğu ve inset düzeltmeleri.
- **Telemetri & Topluluk moderasyonu:** Opt-in çökme/performans raporlama veya tek dokunuşla log paylaşımı; `community/submissions/*.json` için `merge-community.yml` tarafında kelime doğrulama/karantina.
- **Semantik sürümleme:** `versionName` = `MAJOR.MINOR.PATCH` + `versionCode` = CI run number.
