# CrossUp — Antigravity Token & Context Rules

## Token-Saving Rules (Always Follow)
- **Never** read, grep, or index `app/src/main/assets/tdk.txt` (57k-line dictionary), `crossup.keystore.b64`, or `scripts/auto-push.log`.
- **Never read large Kotlin files in full** (`CaptureService.kt`, `GameController.kt`, `Planner.kt`, `ClueDb.kt`, `GameLog.kt`, `MainActivity.kt`, `GridParser.kt`, `LetterReader.kt`, `ReviewActivity.kt`, `Updater.kt`). Locate symbols with `grep -rn` first, then read only the target line range (`StartLine`/`EndLine`, <= 120 lines).
- Batch independent `grep` / `read_file` calls in parallel to minimize multi-turn round-trips.
- Do not spawn subagents or run broad repo scans for targeted edits; use the file map below.
- Keep responses concise. Release APK builds run on GitHub Actions (`.github/workflows/build.yml`: `verify` → `release`); local builds use `./gradlew` (JDK 17). Only run local commands when explicitly requested.
- Never hardcode secrets (signing passwords, tokens) in code or build scripts; versions live only in `gradle/libs.versions.toml`.

## Project File Map (`app/src/main/java/com/example/crossup/`)
Folder == Kotlin package (e.g. `game/Planner.kt` → `com.example.crossup.game`). Keep it that way for new files.
- root: `CrossUpApp.kt` (`AppContainer` DI, debug StrictMode & TDK pre-warm), `MainActivity.kt` (Compose host & `ActivityResultContracts`), `ReviewActivity.kt` (Compose host), `AppScope.kt` (shared IO coroutine scope), `GameLog.kt` (`GameLog`), `Updater.kt` (`Updater`, `UpdateService`, receivers, URL allowlist & SHA-256 verification).
- `di/`: `AppContainer.kt` (manual DI container for Room DB, stores, and controllers).
- `data/`: `CrossUpDatabase.kt`, `CrossUpEntities.kt`, `CrossUpDaos.kt` (Room SQLite + WAL + `app/schemas/`).
- `ui/`: `MainViewModel.kt`, `MainScreen.kt`, `DictionaryDialog.kt`, `LogViewerDialog.kt`, `ReviewViewModel.kt`, `ReviewScreen.kt`, `CalibrationBarView.kt`, `theme/CrossUpTheme.kt` (Jetpack Compose + Material 3 + edge-to-edge).
- `logging/`: `LogSupport.kt` (`LogLevel`, `LogRedactor`, `LogRingBuffer`, `AnalysisTrace`), `TelemetryStore.kt` (opt-in `TelemetryEngine` + P50/P95/çökme kalıcılığı), `DiagnosticBundle.kt` (`.zip` teşhis paketi).
- `security/`: `AppIntegrityChecker.kt` (imza SHA-256, yükleyici, Play Integrity hazırlık raporu).
- `service/`: `CaptureService.kt` (foreground overlay & lifecycle), `OverlayPanelController.kt` (floating panel, drag, endgame controls), `ScreenCapturer.kt` (MediaProjection + `captureStable` çoklu-kare koruması), `StartupFilterChecker.kt` (screen filter check), `NoteOverlayController.kt` (note-mode QWERTY overlay), `MarkerView.kt`.
- `game/`: `GameController.kt` (turn orchestration, constructor DI), `AnalysisFrameHelper.kt` (örtme koruması, çift-kare skor uzlaşması, telemetri kaydı), `ScoreTracker.kt` (score & opponent rack tracking), `MatchHistoryStore.kt` (maç geçmişi & sıra paritesi istatistikleri), `BoardNoteManager.kt` (notes, dismissed & wrong placements), `GameModels.kt` (`NoteBook`, `TurnTracker`, `Analysis`), `Planner.kt`, `EndgameSolver.kt`, `PlanModels.kt`, `Inference.kt`, `GameState.kt`.
- `parser/`: `GridParser.kt` (`GridParser`, `ParsedBoard`, `WordSlot`, `PixelSource`), `BitmapPixelSource.kt`, `FrameStabilizer.kt` (kare farkı, skor uzlaşması, balon/rozet örtme tespiti).
- `ai/`: `AtomicJsonFile.kt`, `LetterReader.kt`, `LetterDb.kt` (Room + legacy JSON migration + balon/rozet maskesi), `ClueDb.kt` (Room + legacy JSON migration), `PendingStore.kt` (Room + legacy JSON migration), `CloudSync.kt` (revision + SHA-256 delta-aware SAF sync), `GitHubSync.kt`, `TdkDb.kt` (`tdk.bin` binary index + `assets/tdk.txt` fallback), `TdkMatcher.kt` (OCR & Bitmap), `ClueTextJoiner.kt` (pure OCR line joining), `ClueSolver.kt` (pure offline clue solver), `IconFeatureExtractor.kt` (48-float görsel öznitelik çıkarıcı), `IconClassifier.kt` (prototip + few-shot ikon sınıflandırıcı).
- Unit & golden tests: `app/src/test/java/com/example/crossup/` (`GoldenRegressionTest.kt`, `app/src/test/resources/boards/*.json`), plus `scripts/merge_community.py`, `scripts/extract_golden_board.py`, `scripts/upload_play_mapping.py` & `scripts/test_*.py`.
- Quality gates: `config/detekt/detekt.yml`, `config/detekt/baseline.xml`, `app/lint-baseline.xml`.
- Docs: `README.md` (architecture, build, release, security), `docs/` (engineering notes).
