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
- root: `CrossUpApp.kt` (process init, debug StrictMode & TDK pre-warm), `MainActivity.kt`, `ReviewActivity.kt` (UI & pending-word review), `AppScope.kt` (shared IO coroutine scope), `GameLog.kt` (`GameLog`), `Updater.kt` (`Updater`, `UpdateService`, receivers, URL allowlist & SHA-256 verification).
- `service/`: `CaptureService.kt` (foreground overlay & lifecycle), `ScreenCapturer.kt` (MediaProjection/VirtualDisplay), `StartupFilterChecker.kt` (screen filter check), `NoteOverlayController.kt` (note-mode QWERTY overlay), `MarkerView.kt`.
- `game/`: `GameController.kt` (turn orchestration), `ScoreTracker.kt` (score & opponent rack tracking), `BoardNoteManager.kt` (notes, dismissed & wrong placements), `GameModels.kt` (`NoteBook`, `TurnTracker`, `Analysis`), `Planner.kt`, `EndgameSolver.kt`, `PlanModels.kt`, `Inference.kt`, `GameState.kt`.
- `parser/`: `GridParser.kt` (`GridParser`, `ParsedBoard`, `WordSlot`, `PixelSource`), `BitmapPixelSource.kt`.
- `ai/`: `AtomicJsonFile.kt` (crash-safe `.tmp`+`fsync`+`.bak` store), `LetterReader.kt`, `LetterDb.kt` (OCR & fingerprints), `ClueDb.kt`, `PendingStore.kt`, `CloudSync.kt`, `GitHubSync.kt`, `TdkDb.kt`, `TdkMatcher.kt` (OCR & Bitmap), `ClueTextJoiner.kt` (pure OCR line joining), `ClueSolver.kt` (pure offline clue solver) (`assets/tdk.txt`).
- Unit tests: `app/src/test/java/com/example/crossup/<package>/` (run in CI before every release).
- Docs: `README.md` (architecture, build, release, security), `docs/` (engineering notes).
