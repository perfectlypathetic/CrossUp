# CrossUp — Antigravity Token & Context Rules

## Token-Saving Rules (Always Follow)
- **Never** read, grep, or index `app/src/main/assets/tdk.txt` (57k-line dictionary), `crossup.keystore.b64`, or `scripts/auto-push.log`.
- **Never read large Kotlin files in full** (`CaptureService.kt`, `GameController.kt`, `Planner.kt`, `ClueDb.kt`, `GameLog.kt`, `MainActivity.kt`, `GridParser.kt`, `LetterReader.kt`, `ReviewActivity.kt`, `Updater.kt`). Locate symbols with `grep -rn` first, then read only the target line range (`StartLine`/`EndLine`, <= 120 lines).
- Batch independent `grep` / `read_file` calls in parallel to minimize multi-turn round-trips.
- Do not spawn subagents or run broad repo scans for targeted edits; use the file map below.
- Keep responses concise. Release APK builds run on GitHub Actions (`.github/workflows/build.yml`); only run local commands when explicitly requested.

## Project File Map (`app/src/main/java/com/example/crossup/`)
- `MainActivity.kt` (`MainActivity`), `ReviewActivity.kt` (`ReviewActivity`): UI & pending-word review.
- `CaptureService.kt` (`CaptureService`, `MarkerView`): foreground overlay, screen capture, tap automation.
- `GameController.kt` (`GameController`, `NoteBook`, `TurnTracker`): main turn loop & orchestration.
- `GridParser.kt` (`GridParser`, `ParsedBoard`, `WordSlot`), `BitmapPixelSource.kt`: board geometry & cell parsing.
- `BoardReader.kt` (`GeminiBoardReader`), `LetterReader.kt` (`LetterReader`), `LetterDb.kt` (`LetterDb`, `LetterFp`): OCR & letter fingerprinting.
- `ClueDb.kt` (`ClueDb`), `ClueSolver.kt` (`GeminiClueSolver`), `PendingStore.kt` (`PendingStore`), `CloudSync.kt`: clue cache, Gemini clue solver, pending queue & sync.
- `Planner.kt` (`Planner`, `EndgameSolver`), `Inference.kt`, `GameState.kt`: move planning & crossword inference.
- `ai/TdkDb.kt`, `ai/TdkMatcher.kt`: TDK word lookup & matching (`assets/tdk.txt`).
- `GeminiHttp.kt` (`GeminiHttp`, `Models`), `GameLog.kt` (`GameLog`), `Updater.kt` (`Updater`): Gemini HTTP client, logging, app updater.
