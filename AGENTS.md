# Dashboard TIM — Agent Guide

Native Android app (Kotlin, Jetpack Compose, OkHttp, SQLite, WorkManager, AppWidget).

## Commands

Use `./scripts/dev` for all Gradle operations: it auto-resolves JDK 17–21 (`JAVA_HOME`) and Android SDK (`ANDROID_HOME`, including in git worktrees without `local.properties`) and prints concise summaries on pass with full diagnostics on failure.

| Command | Scope | Speed tier | When to use |
|---|---|---|---|
| `./scripts/dev typecheck` | `compileDebugKotlin` + `compileDebugUnitTestKotlin` + invariants | Fastest (~1s warm) | Tight compile/type feedback while editing |
| `./scripts/dev test [filter]` | `testDebugUnitTest` + invariants (optional class/method filter, e.g. `SummaryBuilderTest`) | Very fast (~1–3s warm) | Inner edit-test loop |
| `./scripts/dev debug` | `assembleDebug` | Fast (~2–3s warm) | Verify debug APK packaging/resources |
| `./scripts/dev lint` | `lintDebug` + XML error/warning summary | Medium (~10–20s) | Check Android Lint issues |
| `./scripts/dev verify` | `assembleDebug lintDebug testDebugUnitTest` + invariants | Full gate (~10–20s) | Final verification before commit |
| `./scripts/dev check` | Static invariant checks (`scripts/check_invariants.py`) | Instant (<30ms) | Check project invariants on working-tree diff |
| `./scripts/dev release` | `assembleRelease` (R8 minification) | Slow (~35–55s) | Only for R8/ProGuard changes or release APK |
| `./scripts/dev env` | Print resolved `JAVA_HOME`, `ANDROID_HOME`, `ADB` | Instant | Environment diagnostics |
| `./scripts/dev gradle <args...>` | Passthrough to `./gradlew` with resolved JDK/SDK | — | Any other Gradle task |

## Fast-loop rules

- Do **not** run `assembleRelease`, bare `./gradlew check`, `--no-daemon`, or `clean` during iterative edits: the Gradle daemon, Build Cache, and Configuration Cache are tuned in `gradle.properties` for warm multi-agent reuse.
- Iterate with `./scripts/dev typecheck` or `./scripts/dev test <SuiteName>`, then run `./scripts/dev verify` once before committing.
- Do not search the filesystem for `java`/`javac`/`adb`—use `./scripts/dev env` or invoke `./scripts/dev` directly.

## Codebase invariants

- **Coroutines, I/O & State:** Run SQLite, KeyStore/session, settings disk I/O, and network calls on `Dispatchers.IO` (never Main Thread), wrapping critical `sessionStore`/`settingsStore` writes in `NonCancellable`. Never swallow `CancellationException` in `catch (e: Exception)` or `runCatching`—always catch and rethrow `CancellationException`. Mutate `DashboardViewModel._state` with `_state.update { ... }`, and reload fresh `settingsStore.load()` on `Dispatchers.IO` before changing a single setting so concurrent `SyncWorker` updates are not overwritten.
- **App ↔ Widget parity:** The Home Screen Widget (`widget/WidgetSnapshot.kt`, `widget/MonthlyUsageWidgetProvider.kt`, `widget/WidgetGraphicsRenderer.kt`) mirrors the app's consumption metrics, status labels, warning thresholds, and `TimPalette` colors. Any change to usage status, thresholds, or archive data must update both `ui/` and `widget/` (including `GaugeRenderKey`/`ChartRenderKey` if rendered graphics change, and refreshing the widget / clearing `widgetStatus.isSyncing` in `finally` on archive or sync actions).

## Layout

- `app/src/main/java/it/cartaz/dashboardtim/`
  - `core/` — date ranges, models, volume parsing, streaming JSON parser, summary builder
  - `data/` — MyTIM OAuth/WebView auth, HTTP client, sync orchestration, encrypted session/settings stores, SQLite storage
  - `sync/` — WorkManager periodic sync worker
  - `ui/` — `DashboardViewModel`, Compose screens (`ui/screens/`), components (`ui/components/`), theme (`ui/theme/`)
  - `widget/` — AppWidget provider, snapshot loader, bitmap graphics renderer
- `app/src/test/java/it/cartaz/dashboardtim/` — JVM unit tests (`core/`, `data/`, `widget/`)
- `app/src/main/res/` — drawables, widget layouts, strings, XML configs
