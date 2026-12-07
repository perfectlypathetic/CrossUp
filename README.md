# CrossUp

Kelime/bulmaca oyunlarında ekranı okuyup (ML Kit OCR + parmak izi), tahtayı çözümleyip (grid parser + çıkarım) en iyi hamleyi planlayan ve dokunma otomasyonuyla uygulayan Android uygulaması.

| | |
|---|---|
| **Platform** | Android 11+ (`minSdk 30`, `targetSdk 35` edge-to-edge), `applicationId`: `io.github.perfectlypathetic.crossup`, yalnızca `arm64-v8a` |
| **Dil / Araçlar** | Kotlin 2.0, Jetpack Compose + Material 3, Room/SQLite (KSP), Coroutines, ML Kit OCR, Detekt + Android Lint |
| **Sürümleme** | SemVer `2.0.<BUILD_NUMBER>`, build-time ikili sözlük indeksi (`tdk.bin`) |
| **Dağıtım** | GitHub Actions (`verify` engelleyici kalite kapısı → `release` imzalı APK + SHA-256) → uygulama içi güncelleyici |

## Mimari

```mermaid
flowchart LR
    UI["Compose UI + ViewModel<br/>(MainActivity / ReviewActivity)"] -->|başlat| SVC["service/CaptureService<br/>(MediaProjection + overlay)"]
    UI --> DI["di/AppContainer"]
    DI --> DB["data/CrossUpDatabase (Room)"]
    SVC -->|ekran karesi| PARSER["parser/GridParser<br/>BitmapPixelSource"]
    PARSER -->|ParsedBoard| GC["game/GameController"]
    GC --> READ["ai/LetterReader<br/>LetterDb (Room)"]
    GC --> PLAN["game/Planner<br/>EndgameSolver, Inference"]
    PLAN --> DICT["ai/TdkDb (tdk.bin), TdkMatcher<br/>ClueTextJoiner, ClueSolver, ClueDb"]
    GC -->|hamle| SVC
    DICT <--> SYNC["ai/CloudSync (delta SAF)<br/>ai/GitHubSync (community)"]
    UI --> UPD["Updater<br/>(GitHub Releases)"]
```

Klasör yapısı **Kotlin paketleriyle birebir aynıdır**:

```
app/src/main/
├── res/       # uyarlanabilir/monokrom ikon, bildirim ikonu, Material 3 tema ve metinler
└── java/com/example/crossup/
    ├── CrossUpApp.kt, MainActivity.kt, ReviewActivity.kt, GameLog.kt, Updater.kt   # uygulama kabuğu
    ├── di/        # AppContainer (manuel bağımlılık enjeksiyonu)
    ├── data/      # Room veritabanı, DAO'lar ve entity'ler (app/schemas/)
    ├── logging/   # LogSupport ([M#k A#n], 4 MB Downloads arşivleme), TelemetryStore, DiagnosticBundle
    ├── security/  # AppIntegrityChecker (imza SHA-256 ve Play Integrity hazırlığı)
    ├── ui/        # Jetpack Compose ekranları, ViewModel'ler, tema, CalibrationBarView
    ├── service/   # foreground servis, ekran yakalama, kalıcı konumlu overlay
    ├── parser/    # tahta geometrisi, MatchSummaryReader ve hücre çözümleme (saf Kotlin, test edilebilir)
    ├── game/      # tur döngüsü, planlama, çıkarım, maç geçmişi (saf Kotlin, test edilebilir)
    └── ai/        # Room destekli veri depoları, tdk.bin indeks okuyucu, OCR, eşitleme
```

## Geliştirme

```bash
./gradlew testDebugUnitTest      # birim ve altın (golden) regresyon testleri
./gradlew detekt                 # statik analiz + ktlint biçimlendirme
./gradlew lintDebug              # Android lint (abortOnError = true)
./gradlew assembleDebug          # debug APK + build-time tdk.bin üretimi
python3 -m unittest discover -s scripts -p "test_*.py" -v   # topluluk moderasyon testleri
```

Yerel makinede JDK 17 gerekir (`brew install --cask temurin@17`). Gradle kurmaya gerek yoktur; wrapper (`./gradlew`) doğru sürümü indirir.

## Sürüm / Release süreci

1. `main`'e push veya PR → **verify** işi (`testDebugUnitTest`, `detekt`, `lintDebug`, Python moderasyon testleri — hepsi engelleyici kalite kapısı) çalışır.
2. Tüm kapılar geçerse **release** işi (`main` üzerinde) imzalı APK'yı üretir, SHA-256 özetiyle birlikte `vN` (`2.0.N`) GitHub Release'i olarak yayınlar (sürüm notları commit'lerden otomatik).
3. Uygulama içi `Updater` en son release'i bulur, URL güvenliğini ve SHA-256 özetini doğrulayıp kurar.
4. Topluluk gönderimleri (`community/submissions/*.json`) [merge-community.yml](.github/workflows/merge-community.yml) üzerinden [scripts/merge_community.py](scripts/merge_community.py) ile TDK/alfabe/oran doğrulamasından geçirilerek birleştirilir; geçersizler `community/quarantine/` altına ayrılır.

> [!NOTE]
> `applicationId` Play Store uyumu için `io.github.perfectlypathetic.crossup` olarak güncellendi. Cihazda eski `com.example.crossup` kuruluysa önce *Veritabanını farklı kaydet* ile yedek alıp eski uygulamayı bir kez kaldırmak gerekir. GitHub üzerinde PR'ların `verify` olmadan birleştirilmemesi için *Settings → Branches → Branch protection rules (`main`)* etkinleştirilmelidir.

## Güvenlik / imzalama

İmza parolaları ve anahtar deposu **kodda veya repoda tutulmaz**; yalnızca GitHub Actions gizli anahtarlarından (`KEYSTORE_B64`, `KEYSTORE_PASS`, `KEY_ALIAS`, `KEY_PASS`) ya da yerel geliştirmede `~/.gradle/gradle.properties` üzerinden okunur. Gizli anahtarlar eksikse CI `release` işi başarısız olur; yerelde debug anahtarına düşülür.

Uygulama içi `Updater`, yalnızca HTTPS üzerinden güvenilir GitHub alan adlarından (`github.com`, `api.github.com`, `*.githubusercontent.com`) indirme kabul eder; APK'yı geçici dosyaya indirip `.apk.sha256` özetiyle doğruladıktan sonra kurulumu başlatır.

## Katkı kuralları

- Commit mesajları: [Conventional Commits](https://www.conventionalcommits.org/) (`feat:`, `fix:`, `refactor:`, `chore:` …). `scripts/auto-push.sh "feat: …"` mesaj parametresi alır.
- `scripts/auto-push.sh` derleme çıktılarını, imza dosyalarını ve 10 MB üstü dosyaları commit etmeyi reddeder.
- Yeni dosya eklerken klasör = paket kuralına uyun; saf mantığı (`parser/`, `game/`) Android API'lerinden bağımsız tutup birim testi yazın.
- Ayrıntılı teknik değerlendirme ve yol haritası: [docs/ENGINEERING_REVIEW.md](docs/ENGINEERING_REVIEW.md).
