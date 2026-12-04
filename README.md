# CrossUp

Kelime/bulmaca oyunlarında ekranı okuyup (ML Kit OCR + parmak izi), tahtayı çözümleyip (grid parser + çıkarım) en iyi hamleyi planlayan ve dokunma otomasyonuyla uygulayan Android uygulaması.

| | |
|---|---|
| **Platform** | Android 11+ (minSdk 30, targetSdk 34), yalnızca `arm64-v8a` |
| **Dil / Araçlar** | Kotlin 2.0, AGP 8.7, Gradle 8.11 (wrapper), Coroutines, ML Kit Text Recognition |
| **Dağıtım** | GitHub Actions → imzalı APK → GitHub Releases → uygulama içi güncelleyici |

## Mimari

```mermaid
flowchart LR
    UI["CrossUpApp / Activities"] -->|başlat| SVC["service/CaptureService<br/>(MediaProjection + overlay)"]
    SVC -->|ekran karesi| PARSER["parser/GridParser<br/>BitmapPixelSource"]
    PARSER -->|ParsedBoard| GC["game/GameController"]
    GC --> READ["ai/LetterReader<br/>LetterDb (OCR + parmak izi)"]
    GC --> PLAN["game/Planner<br/>EndgameSolver, Inference"]
    PLAN --> DICT["ai/TdkDb, TdkMatcher<br/>ClueTextJoiner, ClueSolver, ClueDb"]
    GC -->|hamle| SVC
    DICT <--> SYNC["ai/CloudSync (SAF)<br/>ai/GitHubSync (community)"]
    UI --> UPD["Updater<br/>(GitHub Releases)"]
```

Klasör yapısı **Kotlin paketleriyle birebir aynıdır**:

```
app/src/main/
├── res/       # uyarlanabilir uygulama ikonu, bildirim ikonu, tema ve metinler
└── java/com/example/crossup/
    ├── CrossUpApp.kt, MainActivity.kt, ReviewActivity.kt, GameLog.kt, Updater.kt   # uygulama kabuğu
    ├── service/   # foreground servis, ekran yakalama, kalıcı konumlu overlay
    ├── parser/    # tahta geometrisi ve hücre çözümleme (saf Kotlin, test edilebilir)
    ├── game/      # tur döngüsü, planlama, çıkarım (saf Kotlin, test edilebilir)
    └── ai/        # atomik JSON depolama, OCR, ipucu birleştirme/çözme, sözlük, eşitleme
```

## Geliştirme

```bash
./gradlew testDebugUnitTest      # birim testleri
./gradlew lintDebug              # Android lint (rapor: app/build/reports/)
./gradlew assembleDebug          # debug APK (yerel imza anahtarı yoksa debug key ile)
```

Yerel makinede JDK 17 gerekir (`brew install --cask temurin@17`). Gradle kurmaya gerek yoktur; wrapper (`./gradlew`) doğru sürümü indirir.

## Sürüm / Release süreci

1. `main`'e push → **verify** işi (birim testleri + lint raporu) çalışır.
2. Testler geçerse **release** işi imzalı APK'yı üretir, SHA-256 özetiyle birlikte `vN` GitHub Release'i olarak yayınlar (sürüm notları commit'lerden otomatik).
3. Uygulama içi `Updater` en son release'i bulur ve kurar.

Pull request'lerde sadece **verify** çalışır; APK yayınlanmaz. Bağımlılık güncellemeleri Dependabot ile haftalık PR olarak gelir (`gradle/libs.versions.toml` tek sürüm kaynağıdır).

## Güvenlik / imzalama

İmza parolaları ve anahtar deposu **kodda veya repoda tutulmaz**; yalnızca GitHub Actions gizli anahtarlarından (`KEYSTORE_B64`, `KEYSTORE_PASS`, `KEY_ALIAS`, `KEY_PASS`) ya da yerel geliştirmede `~/.gradle/gradle.properties` üzerinden okunur. Gizli anahtarlar eksikse CI `release` işi başarısız olur; yerelde debug anahtarına düşülür.

Uygulama içi `Updater`, yalnızca HTTPS üzerinden güvenilir GitHub alan adlarından (`github.com`, `api.github.com`, `*.githubusercontent.com`) indirme kabul eder; APK'yı geçici dosyaya indirip `.apk.sha256` özetiyle doğruladıktan sonra kurulumu başlatır.

## Katkı kuralları

- Commit mesajları: [Conventional Commits](https://www.conventionalcommits.org/) (`feat:`, `fix:`, `refactor:`, `chore:` …). `scripts/auto-push.sh "feat: …"` mesaj parametresi alır.
- `scripts/auto-push.sh` derleme çıktılarını, imza dosyalarını ve 10 MB üstü dosyaları commit etmeyi reddeder.
- Yeni dosya eklerken klasör = paket kuralına uyun; saf mantığı (`parser/`, `game/`) Android API'lerinden bağımsız tutup birim testi yazın.
- Ayrıntılı teknik değerlendirme ve yol haritası: [docs/ENGINEERING_REVIEW.md](docs/ENGINEERING_REVIEW.md).
