# CrossUp — Antigravity Token & Context Rules

## Token-Saving Rules (Always Follow)
- **Never** read, grep, or index `app/src/main/assets/tdk.txt` (57k-line dictionary), `crossup.keystore.b64`, or `scripts/auto-push.log`.
- **Never read large Kotlin files in full** (`CaptureService.kt`, `GameController.kt`, `Planner.kt`, `ClueDb.kt`, `GameLog.kt`, `MainActivity.kt`, `GridParser.kt`, `LetterReader.kt`, `ReviewActivity.kt`, `Updater.kt`). Locate symbols with `grep -rn` first, then read only the target line range (`StartLine`/`EndLine`, <= 120 lines).
- Batch independent `grep` / `read_file` calls in parallel to minimize multi-turn round-trips.
- Do not spawn subagents or run broad repo scans for targeted edits; use the file map below.
- Keep responses concise. Release APK builds run on GitHub Actions (`.github/workflows/build.yml`: `verify` → `release`); local builds use `./gradlew` (JDK 17). Only run local commands when explicitly requested.
- Never hardcode secrets (signing passwords, tokens) in code or build scripts; versions live only in `gradle/libs.versions.toml`.

## Project File Map (Multi-Module: `:core-parser`, `:core-game`, `:core-ai`, `:app`)
Folder == Kotlin package (e.g. `game/Planner.kt` → `com.example.crossup.game`). Keep it that way for new files.
- `:core-parser` (`kotlin("jvm")`): `logging/CoreLog.kt` (`CoreLog`, `CoreLogSink`), `parser/GridParser.kt` (`GridParser`, `ParsedBoard`, `WordSlot`, `PixelSource`), `parser/FrameStabilizer.kt`, `parser/MatchSummaryReader.kt`.
- `:core-game` (`kotlin("jvm")`): `game/GameState.kt`, `game/PlanModels.kt`, `game/EndgameSolver.kt`, `game/Inference.kt`, `game/Planner.kt`, `game/GameModels.kt`, `game/ScoreTracker.kt`, `game/BoardNoteManager.kt`, `game/AnalysisErrors.kt`, `game/MatchHistoryEngine.kt`.
- `:core-ai` (`kotlin("jvm")`): `ai/AtomicJsonFile.kt`, `ai/TdkDb.kt`, `ai/ClueTextJoiner.kt`, `ai/ClueSolver.kt`, `ai/IconFeatureExtractor.kt`, `ai/IconClassifier.kt` (`ExternalIconEmbedder`, `LearnableIconEmbedder`), `ai/VectorIconIndex.kt` (`ICN1` & cosine vector search).
- `:app` (`com.android.application` + Hilt DI):
  - root: `CrossUpApp.kt` (`@HiltAndroidApp`, `CoreLog` → `GameLog`, debug StrictMode & TDK/TFLite pre-warm), `MainActivity.kt`, `ReviewActivity.kt`, `AppScope.kt`, `GameLog.kt`, `Updater.kt`.
  - `di/`: `AppModule.kt` (`@Module`, `GameControllerFactory`), `AppContainer.kt` (`@EntryPoint` facade).
  - `data/`: `CrossUpDatabase.kt`, `CrossUpEntities.kt`, `CrossUpDaos.kt` (Room SQLite + WAL + reactive `Flow<Int>` count streams + `app/schemas/`).
  - `ui/`: `MainViewModel.kt`, `MainScreen.kt`, `DictionaryDialog.kt`, `LogViewerDialog.kt`, `ReviewViewModel.kt`, `ReviewScreen.kt`, `CalibrationBarView.kt`, `theme/CrossUpTheme.kt` (`@HiltViewModel` + Compose Material 3).
  - `logging/`: `LogSupport.kt`, `TelemetryStore.kt`, `DiagnosticBundle.kt`.
  - `security/`: `AppIntegrityChecker.kt`.
  - `service/`: `CaptureService.kt` (`@AndroidEntryPoint`), `OverlayPanelController.kt`, `ScreenCapturer.kt`, `StartupFilterChecker.kt`, `NoteOverlayController.kt`, `MarkerView.kt`.
  - `game/`: `GameController.kt`, `AnalysisFrameHelper.kt`, `MatchHistoryStore.kt` (atomik JSON + reactive `StateFlow<MatchHistorySnapshot?>`).
  - `parser/`: `BitmapPixelSource.kt`.
  - `ai/`: `AndroidTdkDb.kt`, `AndroidIconClassifier.kt`, `TfliteIconEmbedder.kt` (`org.tensorflow.lite.Interpreter` + `VectorIconIndex`), `LetterReader.kt`, `LetterDb.kt`, `ClueDb.kt`, `PendingStore.kt`, `CloudSync.kt`, `GitHubSync.kt`, `TdkMatcher.kt`.
- Unit & golden tests: per-module pure JVM tests in `core-{parser,game,ai}/src/test/` + `app/src/test/` (`GoldenRegressionTest.kt` + 7 `boards/*.json` fixtures), plus `scripts/` (`merge_community.py`, `extract_golden_board.py`, `build_icon_embeddings.py`, `upload_play_mapping.py`, `test_*.py`).
- Quality gates: `config/detekt/detekt.yml`, `config/detekt/baseline*.xml`, `app/lint-baseline.xml`.
- Docs: `README.md` (architecture, build, release, security), `docs/` (engineering notes).
