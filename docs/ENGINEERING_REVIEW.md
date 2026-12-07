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

## 4. Üçüncü turda yapılanlar (Tam Kurumsal Modernizasyon — Tüm 5 Sütun)

| Alan | Önce | Sonra |
|---|---|---|
| Paket kimliği, SemVer & `targetSdk 35` | `com.example.crossup`, `1.N`, `targetSdk 34` | `io.github.perfectlypathetic.crossup`, SemVer `2.0.<buildNumber>`, `targetSdk 35` (`enableEdgeToEdge()`) |
| Sözlük ön-indeksleme | `tdk.txt` (3.8 MB, 57k satır) soğuk açılışta ayrıştırılıyordu | Gradle `GenerateTdkIndexTask` derleme sırasında ikili `tdk.bin` üretir; `TdkDb` doğrudan ikili indeksten yükler, kullanıcı dosyasında metne düşer |
| Kalıcılık & Senkronizasyon | JSON dosyaları; `CloudSync` her seferinde tüm dosyayı yeniden yazıyordu | **Room/SQLite** (`CrossUpDatabase` + WAL + `app/schemas/`), tek seferlik JSON→Room göçü (`*.json.migrated`), `sync_meta` sürüm sayacı + SHA-256 delta-farkındalıklı `CloudSync` |
| DI & Compose + ViewModel UI | Doğrudan `Activity` içinde koddan kurulmuş View hiyerarşisi + `Db.get(ctx)` | `AppContainer` + `GameController` constructor DI; `MainActivity` ve `ReviewActivity` **Jetpack Compose + Material 3 + `StateFlow` `ViewModel`** + `ActivityResultContracts` |
| Altın testler & Topluluk moderasyonu | Tahta regresyon seti yok; `merge-community.yml` her kelimeyi kabul ediyordu | `GoldenRegressionTest` (`boards/modern_5x7.json`, `classic_6x6.json` + uçtan uca boru hattı); `scripts/merge_community.py` (TDK, alfabe, uzunluk, oran sınırı, `community/quarantine/`) + Python birim testleri |
| Statik analiz, Lint & Süreç | `lintDebug` uyarıları engelleyici değil; Detekt/CODEOWNERS/PR şablonu yok | `detekt` (+ ktlint kuralları + `baseline.xml`), `lintDebug` (`abortOnError = true` + `lint-baseline.xml`), `verify` işinde engelleyici kalite kapıları, `CODEOWNERS`, `PULL_REQUEST_TEMPLATE.md` |

## 5. Dördüncü turda yapılanlar (Ürün Bütünlüğü, Güvenlik & Kurumsal UX)

| Alan | Önce | Sonra |
|---|---|---|
| Oyun sonu (`Son 4`) & Overlay | `EndgameSolver` ve `TurnTracker` yalnızca kodda vardı; overlay menüsünden tetiklenemiyordu (`CaptureService` paneli tek sınıftaydı) | `OverlayPanelController` ayrıldı; `⚙` menüsüne `Son4: Ben / Rakip`, `Sıra →`, `Son4 kapat` ve `Rakip değiş` eklendi; `< 12` boş hücrede yönlendirme |
| Öğrenilen Kelimeler & Bulut | Kaydedilen kelimeler incelenemiyor/düzenlenemiyordu; bağlı bulutta manuel eşitleme/bağlantı kesme yoktu | `DictionaryDialog` (arama, Metin/Görsel filtresi, düzenleme, tekil silme); `MainScreen`'de canlı servis durumu, 3'lü hazırlık rozetleri, bulut eşitle/bağlantı kes |
| Onay Ekranı (`ReviewScreen`) | TDK önerisi yoktu, bulmacalar arası geçiş yoktu, tam ekran görüntüde pinch-zoom yoktu ve `closeShot` bitmap'i recycle ediyordu | `TdkDb.matchPattern` ile canlı `SuggestionChip` önerileri, çoklu oturum `◀`/`▶` geçişi, tümünü seç/kaldır, pinch-to-zoom + çift dokunma, güvenli bitmap önbelleği |
| Oda/Veritabanı & İş Parçacığı | `CrossUpDatabase` `.allowMainThreadQueries()` açıktı; `CaptureService`/`ReviewViewModel` başlatmada ana iş parçacığına dokunabiliyordu | `.allowMainThreadQueries()` kaldırıldı; `CrossUpApp` + `CaptureService` + `ReviewViewModel` tamamen arka plan I/O üzerinden yüklenir |
| Senkronizasyon & Güvenlik | `GitHubSync` Keystore hatasında düz metin token yazıyordu ve yönlendirmelerde `Authorization` açıktı; `CloudSync` çekme-sonrası gereksiz tam yazım yapabiliyor ve bozuk JSON yakalamıyordu; yedekleme kuralları yoktu | `GitHubSync` düz metin geri dönüşünü kaldırdı, alan adı beyaz listesi + token'lı istekte yönlendirme engeli eklendi; `CloudSync` revizyon-öncesi kontrol ve bozuk JSON koruması; `data_extraction_rules.xml` & `backup_rules.xml` |

## 6. Beşinci turda yapılanlar (Tablet Telemetrisi, Çözücü Zekâsı & Overlay UX)

| Alan | Önce | Sonra |
|---|---|---|
| `GridParser` kenar sütun kapanması | Sağ/sol kenar sütunu turuncu taslak karolarla kapandığında medyan `rs` 1 sütun içeri kayıp 9×7 tahtayı `11x7, 4 yuva` diye çökertiyordu (`34_analiz.jpg`) | `findGridBoundsByBorders` ekran simetrisini (`symTol`) ve dış dikey kenarlık doğrulamasını (`hasVerticalBorder`) kullanarak tam 7 sütun genişliğini korur |
| `GameLog` çift dosya | MediaStore `crossup_log (1..5).txt` adları üretince her açılışta yeni kopya açılıyordu | `RELATIVE_PATH` filtresi + `findOwnLogEntry()` ile mevcut `crossup_log` / `crossup_log (N).txt` dosyasının sonuna eklenmeye devam edilir |
| `ReviewViewModel` çifte yükleme | `onCreate()` ve `onResume()` art arda `load()` tetikliyordu | `loadJob` iptali + `loadJob?.isActive` koruması ile eşzamanlı çift yükleme engellendi |
| İpucu çözücü & Resimli Ekler | `"MARTTAN SONRAKİ"`, `"100'Ü 1 LİRA"`, `"UTANMA"` (4.7), düşen `_` (`AYGI`/`AYI`) ve resimli ekler (`ma-[martı]-tı`) çözülemiyordu | Ay sırası, para/birim kısaltması, 2 harfli tek-kök net fark eşiği (`4.2`), örtük boşluk doldurma ve `ClueDb` anahtarını bozmayan `picAffix` çözücüsü eklendi |
| Otomatik `Son 4` & Telemetri | `EndgameSolver` yalnızca `⚙` menüsünden açılıyordu; aşama süreleri ölçülmüyordu | `pool == 0 && emptyCount <= 12` olduğunda otomatik Son 4 minimax devralır; `Perf` etiketiyle `ızgara/harf/skor/ipucu/plan/toplam` ms süreleri loglanır |
| Güncelleyici APK önbelleği | Kurulum iptal edilip tekrar güncelle denince aynı APK sıfırdan indiriliyordu | `update_v<build>.apk` + SHA-256 önbelleği: iptalde korunur, tekrarda SHA-256 doğrulamalı olarak doğrudan kurulur (`"Kur (hazır)"`), kurulum sonrası / açılışta eski önbellekler temizlenir |
| Not klavyesi & `Onayla` | Klavye yalnızca üst şeritten ve dikey sürükleniyordu; tam ekran `MarkerView` oyundaki `Onayla` ve rafı kilitliyordu | `MarkerView` kalıcı `FLAG_NOT_TOUCHABLE`; dokunuş yakalayıcı (`boardTouchView`) yalnızca tahta sınırını kapsar, `"✏ Tahta"` / `"🎮 Oyun"` geçişi ve tüm gövdeden serbest sürükleme + kalıcı `(kb_x, kb_y)` eklendi |

## 7. Altıncı turda yapılanlar (Yol Haritası + Gelişmiş Log & Telemetri Altyapısı)

| Alan | Önce | Sonra |
|---|---|---|
| Tablet altın test seti | Yalnızca sentetik `modern_5x7` ve `classic_6x6` fikstürleri | `tablet_9x7_draft_edge.json` (`34_analiz` kenar taslak taşları), `tablet_9x7_opp_balloon.json` (`35_analiz` rakip balonu + rozet), `tablet_9x7_picture_clues.json` + log/ekran görüntüsünden fikstür çıkaran `scripts/extract_golden_board.py` eklendi |
| Kare kararsızlık & örtme koruması | Tek ekran karesi üzerinden okuma; animasyon veya rakip balonu kalıcı hataya yol açabiliyordu | `FrameStabilizer` + `ScreenCapturer.captureStable` (çoklu-kare fark kontrolü), `reconcileScores` çift-kare skor uzlaşması, `LetterFp.balloonOcclusionMask` ve geçici örtülü hücrelerin kalıcı `letterCache`'e alınmaması |
| Resimli ipucu sınıflandırıcı | Öğrenilmemiş resimli ipuçlarında sıfır tahmin | Cihaz içi 48-boyutlu görsel öznitelik çıkarıcı (`IconFeatureExtractor`), 49 Türkçe prototipli `assets/icon_prototypes.json`, `IconClassifier` (few-shot + prototip + harici gömücü kancası) ve `GameController` entegrasyonu |
| Loglama sistemi & Teşhis paketi | Ham tek seviye metin logu, 60 MB'ta durma, sadece dosya paylaşımı | `LogRedactor` (token/header maskeleme), 300 olaylık dairesel bellek tamponu (`LogRingBuffer`), `AnalysisTrace` (`A#N`), 15 MB'ta otomatik log döndürme (`crossup_log.prev.txt`), her durumda çökme ekmek kırıntısı (`last_crash.txt`), seviye filtresi (`Detaylı`/`Bilgi`/`Uyarı`), Compose `LogViewerDialog` ve tek tıkla `.zip` `DiagnosticBundle` |
| Opt-in telemetri, Bütünlük & R8 | Yerel P50/P95/çökme metriği ve R8 mapping arşivi yoktu | Varsayılan kapalı opt-in `TelemetryStore` (P50/P95/max + çökme özeti), `AppIntegrityChecker` (imza SHA-256 + yükleyici + `PLAY_INTEGRITY_PROJECT_NUMBER` kancası), CI'da 90 günlük özel R8 mapping artefaktı + `scripts/upload_play_mapping.py` |

## 8. Yedinci turda yapılanlar (Tablet Adli Analizi, Planlayıcı, Çözücü & Kurumsal Gözlemlenebilirlik)

_Tarih: 2026-12-06 · Kaynak: 2026-12-05 SM-X520 tablet oturumu (v291, 5 tam maç, 11.265 log satırı, 46 ekran görüntüsü)_

| Alan | Önce | Sonra |
|---|---|---|
| Otomatik `Son 4` tetiklemesi | `pool == 0` koşulu rakip eli 0 göründüğünde `boş=12, torba=6` durumunda (`A#14`, `A#19`, `A#5`) kesin hesabı kapatıyordu | `bagAfterOppDraw == 0` (`pool <= 6 - oppHeld`) koşuluyla rakibin sıradaki çekişinde torbanın boşalacağı tüm oyun sonlarında otomatik Son 4 minimax devreye girer; ekranda net kalan torba gösterilir |
| İlk tur 5 sn gecikmesi & DB önbelleği | `recordPending` 24 yuvanın OCR'ını `Semaphore(4)` bloğundan önce seri koşarak ~3,1 sn yiyordu; `localCands` `dbWords` önbelleğini baypas edip görsel kaçırmaları her tur yeniden tarıyordu | Paralel OCR sonrası `recordPending` (`pendingMs` ölçülür); `localCands` ve `knownCache` revizyon-farkındalıklı önbellek kullanır (~2,5× daha hızlı ilk tur) |
| İkon sınıflandırıcı & yanlış yerleştirmeler | Sabit kodlu renk-histogram prototipleri (`IconClassifier`) 0/13 isabetle `Inference`'ı zehirleyip yanlış harf öneriyordu | `includeBuiltInProtos = false` ile sezgisel prototip gürültüsü kapatıldı; `ReviewViewModel` ve `AutoLearn` yalnızca gerçek few-shot örneklerini (`sim >= 0.86`) biriktirir; `picSubClues` (`-A`, `-P`) korundu |
| Skor sahipliği & Planlayıcı | Aynı harfin torbadan tekrar çekildiği turlarda (`Game 5 A#3`) sahip karolar rakibe yazılabiliyordu; `Planner` bütün kelime tamamlama paketlerini tohumlamıyordu | `ScoreTracker.reconcileRedrawnMineCells` ekran skoru farkıyla redrawn harfleri uzlaştırır; `Planner.buildWordCompletionSeeds` 2–6 harfli tam kelime paketlerini beam aramasına tohumlar |
| İpucu çözücü & OCR | `"GÜN GİBİ"` / `"BULUNCA DENEN"` tek-kök gürültüsü; `"ORA KARŞITI"`, `"TAKMA KARŞITI"`, `"İKİNCİ ÜNLÜ"`, `"VİRAJ BİÇİMİ"`, `"YÜN BÜKER"`, `"ÇİZCİ"`, `"P PZ -AMA"` çözülemiyordu | Meta-durak kelimeler (`QUERY_META_STOP`), tek-kök belirsizlik eşiği, `KARŞITI`/`ZIDDI`/`TERSİ`, sıralı ünlü/özel kurallar, tek harf OCR karışması ve `P_AMA` öncelikli ek adayı eklendi |
| Maç geçmişi & Loglama | Maç sonu istatistiği yoktu; `GameLog` `crossup_log (1).txt` adını yanlış bildiriyor, panel metnini 3× basıyor ve JSONL olay akışı tutmuyordu | `MatchHistoryStore` (1./2. başlama kırılımlı W/L/D kartı), `events.jsonl` yapılandırılmış olay akışı, gerçek MediaStore adı, tek satır panel önizlemesi, `LogViewerDialog` etiket çipleri ve `Updater` ağ yeniden denemesi eklendi |

## 9. Sekizinci turda yapılanlar (v293 — Tablet Adli Analizi, Maç Özeti Okuma, Sıra Paritesi & Kurumsal Gözlemlenebilirlik)

_Tarih: 2026-12-07 · Kaynak: SM-X520 tablet oturumu (v292, 51.710 log satırı, 25 tamamlanmış maç, 226 ekran görüntüsü)_

| Alan | Önce | Sonra |
|---|---|---|
| **Maç Özeti skor & sıra okuma** | `TdkMatcher.readScreenScores` dar dikey/yatay bant nedeniyle 25/25 `Öğren` ekranında `sol="" sağ=""` dönüyor; son hamle puanları kaybedilip **5 maçın sonucu ters** (ör. `M11` 70-53 yerine `46-48`) kaydediliyordu | `y0 = top - 1.08·cw` ve genişletilmiş X penceresi + soluk gri kaybeden skoru için ikinci kontrast geçişi; yeni `MatchSummaryReader` alt tur çubuklarından kesin `wentFirst` ve `moveCount` okur |
| **`wentFirst` (sıra paritesi) & yarım maçlar** | İlk analiz boş tahtada yapıldığında `wentFirst = true` kilitleniyor, **8 adet 2. başlama** maçı yanlışlıkla `1. başlama` sayılıyor; `Yeni oyun` / servis kapanışında yarım maçlar siliniyordu | İlk analizdeki boş tahta geçici tutulur, sonraki turda `oppCellsNow > 0 && !lastIPlayed` görünürse `false` yapılır; yarım maçlar `complete = false` ile kaydedilir, kazanma oranını bozmaz |
| **`Son 4` kesin hesap eşiği** | `Inference.UNTRUSTED_SINGLE_CAP = 0.72` iken `Planner.planEndgame` `< 0.75` aradığı için 15 oyun sonunun 10'u (`%72 < %75`) minimax çalıştıramadan düşüyordu | `ENDGAME_MIN_GUESS_P = 0.70` ile tek yuvalı baskın TDK tahminleri kabul edilir; `evalFull` son turlarda rakibin `+6` bonus penceresini kapatmayı da modeller |
| **Tint & Bildirim örtmesi dayanıklılığı** | Tepede `"Harf havuzunda harf kalmadı"` banner'ı ve son turlarda azalan beyaz hücre `normalizeTint`'i yanıltıp ipucu yeşillerini yakıyor (`IZGARA BULUNAMADI`); sağ üst `"+12"` balonu `8x7` döndürüyordu | `normalizeTint` nane arka plan ve oyun sonu yeşil kontrolü gevşetildi + `GameController.parseWithRawFallback` ham görüntüye düşer; `GridParser` `outerEdgeLeft` korur; `BoardReadException` ile 1 kez otomatik 700ms yeniden yakalama |
| **Kurumsal UI & Gözlemlenebilirlik** | Maç geçmişi tek satır özet gösteriyordu; `crossup_log (1).txt` 5.8 MB'a şişmişti; maç kimliği ve oturum özeti yoktu | `MatchReportDialog` (1./2. başlama kırılımı + son 15 maç), `[M#k]` maç korelasyonu, maç sonu tur tablosu, Downloads 4 MB otomatik arşiv rotasyonu ve servis kapanış özeti |

## 10. Dokuzuncu turda yapılanlar (Çok Modüllü Mimari, Hilt DI, Reaktif Flow & TFLite Görsel Gömücü — P0/P1/P2)

| Öncelik | Alan | Yapılan Geliştirme |
|---|---|---|
| **P0** | **Cihaz içi TFLite / MobileCLIP `ExternalIconEmbedder`** | `:core-ai` içinde `VectorIconIndex` (`ICN1` ikili biçimi + L2 normalizasyon + kosinüs araması + `LearnableIconEmbedder`), `:app` içinde `TfliteIconEmbedder` (dinamik `FLOAT32`/`UINT8` tensör destekli `Interpreter`, `filesDir/models` & `assets` yükleme, kalıcı `learned_icon_embeddings.json`), `build_icon_embeddings.py` aracı |
| **P1** | **Çok modüllü Gradle + Hilt DI** | `:core-parser`, `:core-game`, `:core-ai`, `:app` ayrımı; `CoreLog` köprüsü; modül başına Detekt temel dosyaları; `@HiltAndroidApp`, `@Module AppModule`, `@HiltViewModel`, `@AndroidEntryPoint` ve KSP Hilt derleyicisi |
| **P1** | **Reaktif Room & Maç Geçmişi `Flow` akışları** | `ClueDao`, `LetterDao`, `PendingDao` için `Flow<Int>` sayaç sorguları ve `MatchHistoryStore.snapshotFlow` (`StateFlow`); `MainViewModel` otomatik abonelik |
| **P2** | **Gerçek tablet altın test seti (`54_analiz`, `19_analiz`)** | `extract_golden_board.py` v292 log ayrıştırması; `tablet_9x7_54_top_balloon.json` (sağ üst `+12` balonu) ve `tablet_9x7_19_endgame_banner.json` (üst oyun sonu bandı) regresyon testleri (`GoldenRegressionTest` toplam **7 tahta**) |

## 11. İleriye dönük kurumsal yol haritası

| Öncelik | İyileştirme Önerisi | Durum | Notlar |
|---|---|---|---|
| **P0** | **Cihaz içi TFLite / MobileCLIP resimli ipucu gömücüsü** | ✅ Tamamlandı | `VectorIconIndex` + `TfliteIconEmbedder` + `build_icon_embeddings.py` |
| **P1** | **Çok modüllü yapı + Hilt DI** (`:core-parser`, `:core-ai`, `:core-game`, `:app`) | ✅ Tamamlandı | Saf JVM testleri + Hilt 2.52 (KSP) + `CoreLog` |
| **P1** | **Eşzamansız `Room` geçişi / Reaktif Flow** | ✅ Tamamlandı | `ClueDao`/`LetterDao`/`PendingDao` `Flow<Int>` + `MatchHistoryStore.snapshotFlow` |
| **P2** | **Gerçek tablet görsellerinden otomatik altın test üretimi** | ✅ Tamamlandı | `54_analiz` & `19_analiz` `GoldenRegressionTest` setine eklendi |
| **P2** | **Aday kelime / İpucu paylaşımında anonim telemetri** | Beklemede | Kullanıcı onayıyla `match_end` olaylarının (Kişisel Veri olmadan) bulut istatistiğe eklenmesi |
