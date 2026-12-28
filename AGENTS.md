# StockSignal Agent Notes

Purpose: Architecture and workflow reference for contributors.

## Documentation
- **Current Design (comprehensive):** `docs/CURRENT_DESIGN.md` — full architecture, 8 Mermaid diagrams (signal pipeline, scheduling, evaluation engine, AI scoring, data fetch, queuing state machine, user interaction, boot recovery), Room schema, settings reference, class index, test coverage, and delta from initial design.
- **Stooq pacing investigation + fix:** `docs/CURRENT_DESIGN.md` §14.4-14.5 — March 31, 2026 findings on background Stooq blocking, duplicated traffic sources, and the implemented queueing/blocking fix.
- **Initial Design Spec:** `docs/INITIAL_DESIGN.md` — original product requirements and UI/UX specifications.
- **Data providers, paper trading, Gemma 4 E2B (planned 2026-12-16):** `docs/DATA_PROVIDERS.md` — the owner's decisions
  for replacing Stooq with Alpaca (prices, paper trading, autopilot) and Finnhub (company data, news, earnings,
  analysts, insiders), the Stooq-import fallback, symbol migration and the Gemma 4 E2B swap. The Gemma 4 E2B swap is
  built (see "Gemma 4 E2B swap (2026-12-16)" below); the rest is not built yet, and until it is `CURRENT_DESIGN.md`
  describes the Stooq app. Read-only key check: `python3 -I tools/provider_key_test.py`.
- **Signals beyond price (2026-12-16):** `docs/SIGNAL_EVIDENCE.md` — research evidence, the forecast lab's pre-registered
  tests (lab `PREREGISTRATION.md` §13) and the rule that a signal enters the score only after passing them. None passed
  §13; earnings and revenue surprises then passed their own decision test as a separate half-weight part of the score
  (lab §15, 2026-12-17: +0.36% a year over today's badge on 2019–26), planned for P2.

## Architecture Overview
- UI: Jetpack Compose screens with ViewModels and Compose Navigation (single-activity).
- DI: Hilt modules provide repositories, DAOs, and network clients.
- Data: Room (v7, 9 entities) caches for market data + DataStore for settings + DataStore for diagnostics.
- Networking: Retrofit Stooq API + HTML/CSV/JS parsers + OkHttp interceptor chain (rate limiting, blocking, browser spoofing).
- Signals: 7-rule scoring engine (IndicatorCalculator → RuleBasedSignalModel → SignalEngine); MACD and Bollinger count the other way on daily bars. A Sell or Strong Sell needs at least 3 of the 7 rules pointing to Sell (otherwise Hold, −29). The badge always shows the rule score; an on-device model (Gemma 4 E2B, Bonsai 2 4B or Bonsai 2 2B, the user's choice; LiteRT-LM) adds a separate AI Score and reasoning. See "AI model choice (2026-12-28)" below. `RangeBandCalculator` adds a likely-range band (shared GARCH, EWMA fallback) and an unusual-move flag on the stock detail screen and watchlist cards; on daily bars the confidence's calm part uses the band's 1-day width instead of ATR. See "Signal Changes (2026-12-15)" below.
- Charts: Compose Canvas, drawn by hand, for the sparklines and the detail chart (Vico is declared in Gradle but not used).
- Notifications: AlarmManager-scheduled windows → `NotificationAlarmReceiver` (cache-only pre-notify bookkeeping, blocked/weekend skips) → `WindowRunService` / WorkManager workers → `BackgroundStooqExecutionGate` FIFO → signal evaluation → `NotificationQueueProcessor` (caps, quiet hours, active-notification blocking) → `NotificationPublisher` → Android system notifications. Series whose last candle is more than 7 days old are skipped (`NotificationWindowRunner.STALE_THRESHOLD`; there is no 10-minute data-age check), and cooldown duplicates (same ticker+tier within 24h) are suppressed.
- Premarket: 5-sample premarket quote pipeline (bid/ask data, 10-min intervals before market open).
- Compliance: Daily robots.txt check + request blocking (3-5s gaps, 5-timeout threshold on all Stooq endpoints, 24h blocks) plus blocked/weekend background skip policy. See `docs/CURRENT_DESIGN.md` §14.4-14.5 for the regression analysis and implemented fix.
- Diagnostics: 100+ counters tracking scheduling, API calls, AI generation, execution gate metrics.

## Data Flow
- Stooq API -> parsers -> repositories -> Room cache -> ViewModels/Workers -> Compose UI.
- Settings (DataStore) -> ViewModels/Workers.
- Notification windows -> signal evaluation -> suppression/queue -> notification publish.

## Caching Summary
- Price series: intraday TTL 10 minutes, daily TTL 24 hours; intraday history retained 1 year.
- Market movers: TTL 10 minutes.
- Overview/fundamentals: TTL 10 minutes (`StockRepository.isOverviewStale`; the owner chose to keep 10 minutes on 2026-12-16).

## Test Coverage Status (2026-12-28)

- **Unit tests:** 787 tests across 86 test files, **0 failures** (12 skipped: opt-in lab exports and live tests) — run with `./gradlew testDebugUnitTest`
- **Instrumented tests:** 77 tests in 18 androidTest files covering all navigable screens + Android-bound features (4 skipped unless an AI model is on the device; `LocalModelDownloadLiveTest` also needs `aiModelDownload`) — `./gradlew connectedDebugAndroidTest` on the `4GB_Ram` emulator started with `-memory 4096 -no-snapshot` (the 2.6 GB Gemma needs a bigger disk than its 6 GB; see "AI model choice")
- **Merged coverage (2026-12-28):** 79.8% of lines, 61.5% of branches (the 100% gate behind `check` still fails, as before)
- **Bug fixed:** `SettingsRepository.toAppSettings()` — `selectedChartRange` now correctly defaults to holding-period-appropriate range (was always defaulting to `ONE_DAY`)
- **Key new test files added this session:**
  - `StockRepositoryTest` — cache hit/stale/forceRefresh, intraday vs. daily routing, accumulateIntradayData branches
  - `PremarketQuoteRunnerTest` — all 8+ skip paths + 10 outcome scenarios
  - `NotificationWindowRunnerTest` — 3 early-exit skip paths + market movers + allowAiGeneration flag
  - `NotificationAlarmReceiverTest` (instrumented) — null/unknown type, blank windowId, skip-reason path
  - `NotificationActionReceiverTest` (instrumented) — dismiss, add-to-watchlist (new + duplicate), blank ticker
  - Thin repository tests: `IntradayDataCacheRepositoryTest`, `MarketMoversCacheRepositoryTest`, `StockDetailCacheRepositoryTest`
  - + 11 other new unit test files from previous session (WatchlistRepository, SearchHistoryRepository, etc.)

**Known testing patterns:**
- Flow property initializers: Repositories that call `dao.observeXxx()` in property initializers require a `repoWith()/repoWithFlowError()` factory helper that creates fresh DAO+repo combos per test.
- Static object mocking: Use `mockkObject(PremarketWindowUtils)` for singleton objects.
- Robolectric + Log: Always `mockkStatic(Log::class)` in `@Before` / unmock in `@After` for tests touching code that calls `Log.*`.
- Log mock completeness: When mocking `Log`, ensure ALL used overloads are mocked (e.g., `Log.w(String, String)` AND `Log.w(String, String, Throwable)` are different overloads). Missing overloads cause silent failures with `mockkStatic`.

**Known issues fixed:**
- Pre-notify notification: Commit `0a0632b` deleted `WindowPreNotifyService` and removed the visible "window scheduled" notification. The `TYPE_PRE_NOTIFY` alarm handler was reduced to diagnostics-only logging. Fixed by posting a notification directly from `NotificationAlarmReceiver` (no foreground service needed) and auto-dismissing it when the `TYPE_WINDOW` alarm fires.
- Premarket retry amplification (commit `d115bfc`): The per-ticker retry logic (3 attempts) for transient network errors caused a 3x request amplification when Stooq was throttling (gzip truncation, EOF errors). Additionally, `UnknownHostException` was incorrectly classified as transient/retryable. Fix: (1) reduced retry count to 2 (1 retry max), (2) moved `UnknownHostException` to terminal failures (DNS failure = stop batch immediately), (3) added `BatchErrorTracker` inner class that stops any batch after 2 consecutive tickers fail with transient errors (indicating Stooq throttling, not random glitches), (4) applied tracker to all three batch methods (`getData`, `getIntradayData`, `getPremarketQuotes`) for consistent protection.
- Stooq throttling signals: gzip truncation (`IOException` with "gzip") and `EOFException` from Stooq are now recognized as server-side throttling when they occur on consecutive tickers. A single occurrence is retried once; a pattern across tickers stops the batch.
- Blocked-request pacing bypass onging issue: `StooqBlockInterceptor.interceptSerialized()` skipped `enforceMinGap()` and `reserveNextGap()` when `blocker.isBlocked()` was true, causing `wait=0ms hold=1ms` in gate diagnostics and no pacing during/after block periods. Fix: moved `enforceMinGap()` before the block check so all requests (blocked or not) sleep 3-5s, added `reserveNextGap()` on the blocked path before throwing `StooqBlockedException`, and removed the `requestAttempted` guard from the `finally` block so gap reservation is unconditional.
  - **WARNING — wrong approaches tried first (DO NOT REPEAT):** When diagnosing `wait=0ms hold=1ms` in gate diagnostics, the following "fixes" are ALL WRONG and must not be attempted:
    1. Do NOT reduce the timeout block duration from 24 hours — it is intentionally 24 hours.
    2. Do NOT reduce `connectTimeout` from 120s — it is intentionally 120s.
    3. Do NOT call `resetTimeoutStreak()` at the start of each notification window or premarket run — the streak must persist across runs.
    4. Do NOT reset `PremarketQuoteRunner` state at the start of each run.
    5. Do NOT add staleness decay to the timeout counter.
    6. Do NOT modify `NotificationWindowRunner`, `PremarketQuoteRunner`, or `StooqModule` for this issue.
  - **The actual root cause** is always in `StooqBlockInterceptor.interceptSerialized()` — the pacing (`enforceMinGap` / `reserveNextGap`) code path. When `wait=0ms hold=1ms`, it means pacing is being skipped on some code path in the interceptor, not that timeouts/blocks/streaks are misconfigured.
- OkHttp connection-retry amplification (commit pending, 2026-04-17): Even with pacing correct, Stooq kept blocking the app. Diagnostics showed a single ticker fetch taking 6+ minutes (`watchlist_live_fetch=[KGH#1:07:37:19.728-07:43:36.860]`), a `robots.txt` worker holding the background gate for 18+ minutes, and interceptor `hold` times of 123s — all despite pacing logs showing consistent 3-5s gaps. Root cause: OkHttp's default `retryOnConnectionFailure=true` silently retries across every DNS-resolved route for `stooq.com`. A single app-level call fan-out to 2-3 HTTP attempts, each consuming the full 120s `connectTimeout`, each re-entering `StooqBlockInterceptor` and **each incrementing `consecutiveTimeouts` by one** — so one user-visible call could push the counter from 2 → 5 and trip the 24h block. Fix: added `.retryOnConnectionFailure(false)` in `StooqModule.provideOkHttpClient`, expanded `NotificationWindowRunner.isTerminalStooqFailure` to include `UnknownHostException`/`ConnectException`, added `warnOnAmplifiedHold` canary in `StooqBlockInterceptor` (logs when a single hold exceeds 300s), and two new tests (`StooqOkHttpClientConfigTest`, `incrementsTimeoutStreakExactlyOncePerChainProceedInvocation`). App-level retries still exist in `NotificationWindowRunner.fetchLiveSeriesWithRetries` and `BatchErrorTracker` — these are safe because they pace correctly and detect terminal failures. See `docs/CURRENT_DESIGN.md` §14.9.
  - **How to recognize this pattern in diagnostics:** `stooq_http` gate entries with `hold ≥ ~123000ms` (one 120s timeout) or `hold ≥ ~240000ms` (connect+read timeout combined), combined with a single `watchlist_live_fetch=[TICKER#1:...]` entry spanning multiples of 120s, and `robots_txt` or `premarket_quote` workers that hold the background gate far longer than the normal single-HTTP-call duration. If `hold ≥ 300s`, `warnOnAmplifiedHold` will log a warning and `retryOnConnectionFailure` may have been re-enabled somewhere.


## TODO List - Feature Enhancements

**Instructions for AI Agent:**
- Search the codebase thoroughly before starting each item.
- Ask follow-up questions if implementation details are unclear.
- Run unit tests (`./gradlew testDebugUnitTest`) after completing each item.
- Ensure the project builds successfully (`./gradlew assembleDebug`) after each item.
- Each item should be atomic and completable in one session.

---

### - [x] 1. Add Loading Indicators for AI Score Generation
**Goal:** Display visual feedback when AI scores are being computed or queued across all relevant screens.

**Details:**
- Show different visual indicators: pulsing dot for queued state, circular progress spinner for active generation
- Implement in StockDetailScreen, WatchlistScreen item cards, and SignalsFeedScreen items
- Add loading states to relevant ViewModels (StockDetailViewModel, WatchlistViewModel, SignalsFeedViewModel)
- Update UI state data classes to include AI generation status (idle, queued, generating, complete, error)
- Use Material3 CircularProgressIndicator for spinning animation
- Position indicators next to AI score/confidence labels

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/ui/stockdetail/StockDetailScreen.kt`
- `app/src/main/java/com/example/stocksignal/ui/stockdetail/StockDetailViewModel.kt`
- `app/src/main/java/com/example/stocksignal/ui/watchlist/WatchlistScreen.kt`
- `app/src/main/java/com/example/stocksignal/ui/watchlist/WatchlistViewModel.kt`
- `app/src/main/java/com/example/stocksignal/ui/signals/SignalsFeedScreen.kt`
- `app/src/main/java/com/example/stocksignal/ui/signals/SignalsFeedViewModel.kt`

**Unit Tests:**
- Test ViewModel state transitions: idle → queued → generating → complete
- Test ViewModel state transitions: idle → queued → generating → error
- Verify UI displays correct indicator based on state

**UI Tests:**
- Verify spinner appears when AI score is generating
- Verify pulsing indicator appears when queued
- Verify indicators disappear when complete

---

### - [x] 2. Implement LLM Download Onboarding Flow
**Goal:** Guide users through downloading Gemma3-1B-IT model on first launch.

**Details:**
- Create onboarding screen that explains LLM benefits (offline AI scoring, privacy)
- Show download size (584MB) and storage requirements
- Implement progress tracking during download using existing model download infrastructure
- Add download state to OnboardingViewModel (not_started, downloading, complete, error)
- Store onboarding completion flag in DataStore (settings.onboardingCompleted)
- Download target: gemma3-1b-it-int4.litertlm from appropriate source
- Handle download failures with retry option
- Skip onboarding if model already exists

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/ui/onboarding/OnboardingRoute.kt`
- `app/src/main/java/com/example/stocksignal/ui/onboarding/OnboardingViewModel.kt`
- `app/src/main/java/com/example/stocksignal/data/settings/SettingsRepository.kt`
- `app/src/main/java/com/example/stocksignal/data/translation/NewsTranslationService.kt` (if needed for model download)

**Unit Tests:**
- Test onboarding completion flag persistence
- Test download progress tracking
- Test error handling and retry logic
- Verify onboarding skipped if model exists

**UI Tests:**
- Verify onboarding shows on first launch
- Verify download progress updates correctly
- Verify navigation proceeds after successful download

---

### - [x] 3. Add LLM Re-download/Update Setting
**Goal:** Allow users to re-download or update the current LLM model from settings.

**Details:**
- Add "Re-download LLM Model" option in SettingsScreen
- Show current model name and file size
- Display confirmation dialog before re-download
- Reuse download progress UI from onboarding
- Show success/failure toast messages
- Update model file info after successful download
- Handle case where download fails mid-way

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/ui/settings/SettingsScreen.kt`
- `app/src/main/java/com/example/stocksignal/ui/settings/SettingsViewModel.kt`

**Unit Tests:**
- Test model file verification
- Test re-download triggers correctly
- Test failure handling

**UI Tests:**
- Verify confirmation dialog appears
- Verify progress updates during re-download
- Verify success toast appears

---

### - [x] 4. Add Notification Permission Setting
**Goal:** Add setting to request/manage notification permissions.

**Details:**
- Add "Enable Notifications" toggle in SettingsScreen under Notifications section
- Check current notification permission status using ActivityCompat.checkSelfPermission
- When toggled ON: request notification permission using ActivityResultContracts.RequestPermission
- When toggled OFF: direct user to app settings to disable (show dialog with instructions)
- Store permission request state in settings to avoid repeated prompts
- Update toggle state based on actual permission status on screen resume
- Handle Android 13+ (TIRAMISU) POST_NOTIFICATIONS permission specifically
- Show explanatory text about why notifications are useful

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/ui/settings/SettingsScreen.kt`
- `app/src/main/java/com/example/stocksignal/ui/settings/SettingsViewModel.kt`
- `app/src/main/java/com/example/stocksignal/data/settings/AppSettings.kt` (add notificationPermissionRequested field)
- `app/src/main/java/com/example/stocksignal/data/settings/SettingsRepository.kt`

**Unit Tests:**
- Test permission state tracking
- Test settings persistence

**UI Tests:**
- Verify permission request dialog appears
- Verify toggle reflects actual permission state
- Verify instructions dialog for disabling

---

### - [x] 5. Add Holding Period to AI Scoring Prompt
**Goal:** Include user's holding period preference in AI signal scoring prompt for better context.

**Details:**
- Modify buildPrompt function in AiSignalScorer to include holding period
- Add prompt section explaining user's investment timeframe (HOURS, DAYS, WEEKS, MONTHS, YEARS)
- Format: "User's holding period: MONTHS (typically holding positions for several months)"
- Include context about how this affects signal interpretation
- Holding period already available via settingsRepository.settingsFlow

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/data/ai/AiSignalScorer.kt` (buildPrompt function)

**Unit Tests:**
- Test prompt includes holding period for each enum value
- Test prompt formatting is correct
- Verify existing AI scoring tests still pass

---

### - [x] 6. Enhance Search Button Visibility
**Goal:** Make the search button more prominent and discoverable.

**Details:**
- Increase search button/icon size in SearchBar composable
- Apply accent color (MaterialTheme.colorScheme.primary) to search icon
- Add subtle elevation or shadow effect
- Ensure button meets minimum touch target size (48dp)
- Consider adding a "Search" text label alongside icon
- Maintain accessibility (content description)

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/ui/search/SearchScreen.kt`

**Unit Tests:**
- Test accessibility properties are maintained

**UI Tests:**
- Verify button is easily discoverable
- Verify touch target size meets Android guidelines
- Test search functionality still works

---

### - [x] 7. Add Info Pop-ups for Technical Metrics
**Goal:** Provide educational tooltips explaining each technical indicator/metric.

**Details:**
- Create InfoIconButton composable that shows dialog on click
- Add info icons next to each metric label in MetricsTab (StockDetailScreen)
- Create dialog content explaining: RSI 14, MACD, Signal, Histogram, SMA 50, SMA 200, ATR 14, Volume Z-Score, Return Z-Score, Bollinger Bands
- Include: what the metric measures, typical ranges, how to interpret values, trading implications
- Use Material3 AlertDialog with scrollable content
- Store explanations in strings.xml or separate constants file for easy maintenance

**Metrics to explain:**
- RSI 14: Relative Strength Index (0-100, >70 overbought, <30 oversold)
- MACD: Moving Average Convergence Divergence (trend and momentum)
- MACD Signal: Signal line for MACD
- MACD Histogram: Difference between MACD and Signal
- SMA 50: 50-period Simple Moving Average (medium-term trend)
- SMA 200: 200-period Simple Moving Average (long-term trend)
- ATR 14: Average True Range (volatility measure)
- Volume Z-Score: How unusual current volume is
- Return Z-Score: How unusual current returns are
- Bollinger Bands: Volatility bands around price

**Files to create:**
- `app/src/main/java/com/example/stocksignal/ui/components/InfoIconButton.kt`
- `app/src/main/java/com/example/stocksignal/ui/components/MetricExplanations.kt`

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/ui/stockdetail/StockDetailScreen.kt` (add info icons to each metric)

**Unit Tests:**
- Test all metric explanations are non-empty
- Test dialog shows correct explanation for each metric

**UI Tests:**
- Verify info icon appears next to each metric
- Verify clicking icon shows explanation dialog
- Verify dialog is scrollable if content is long

---

### - [x] 8. Add Info Pop-ups for Signal Tiers and Scores
**Goal:** Explain what each signal tier means and how scores are calculated.

**Details:**
- Add info icons next to signal tier labels (Strong Buy, Buy, Hold, Sell, Strong Sell)
- Add info icon next to overall score display
- Create explanations for:
  - Strong Buy (60-100): High confidence buy signal, multiple positive indicators
  - Buy (30-59): Moderate buy signal, some positive indicators
  - Hold (-29-29): Neutral signal, mixed indicators or low conviction
  - Sell (-59--30): Moderate sell signal, some negative indicators
  - Strong Sell (-100--60): High confidence sell signal, multiple negative indicators
  - Score calculation: Aggregate of technical indicators weighted by confidence
  - Confidence: Measure of indicator agreement and volatility
- Include info about AI vs rule-based scoring
- Show in StockDetailScreen and SignalsFeedScreen

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/ui/components/SignalChip.kt` (add info icon)
- `app/src/main/java/com/example/stocksignal/ui/components/SignalScoreRow.kt` (add info icon)
- `app/src/main/java/com/example/stocksignal/ui/components/MetricExplanations.kt` (add tier explanations)

**Unit Tests:**
- Test explanation content is comprehensive
- Test tier ranges are correctly documented

**UI Tests:**
- Verify info icons appear next to tier chips
- Verify clicking shows correct explanation
- Verify score explanation is clear

---

### - [x] 9. Fix Light Mode Tile Overlay Text Contrast
**Goal:** Improve text readability on tile overlays in light mode by adding semi-transparent dark backgrounds.

**Details:**
- Identify all tile overlay text (ticker symbols, market names, other text overlaid on the tiles in top-left of item cards)
- Add semi-transparent dark background (Color.Black.copy(alpha = 0.5f)) behind overlay text
- Apply to WatchlistScreen item cards, MarketMoversScreen cards, and SearchScreen results
- Use Box with background modifier or Surface with appropriate color
- Ensure padding around text for better visual appearance
- Keep text color white for all themes (as requested)
- Test in both light and dark modes to ensure contrast is good in both

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/ui/watchlist/WatchlistScreen.kt`
- `app/src/main/java/com/example/stocksignal/ui/marketmovers/MarketMoversScreen.kt`
- `app/src/main/java/com/example/stocksignal/ui/search/SearchScreen.kt`

**Unit Tests:**
- Test text color remains white in both themes
- Test background alpha is correct

**UI Tests:**
- Verify text is readable in light mode
- Verify text is readable in dark mode
- Verify semi-transparent background doesn't obscure too much content

---

### - [x] 10. Remove Campaign ID from Search API Calls if failure case
**Goal:** Simplify search API calls by removing campaign ID parameter.

**Details:**
- Modify StooqSearchRepository to call getCmp with empty campaign ID if failing to get the id
- Update error handling to remove campaign ID failure cases

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/data/stooq/repository/StooqSearchRepository.kt`

**UI Tests:**
- Verify search functionality works end-to-end
- Verify search results are displayed correctly

---

### - [x] 11. Implement Swipe-to-Dismiss for Signals
**Goal:** Allow users to dismiss signals with swipe gesture and undo option.

**Details:**
- Wrap signal items in SwipeToDismiss composable (Material3)
- Add "dismissed" boolean field to GlobalSignalEventEntity
- Update SignalEventDao with dismissSignal and undoDismissSignal functions
- Filter out dismissed signals in SignalsRepository.observeEvents query
- Show Snackbar with "Undo" action after swipe dismiss (5 second duration)
- If undo not clicked, permanently mark as dismissed in database
- Dismissed signals kept in DB but hidden from UI (as requested)
- Add background reveal during swipe showing delete icon
- Test swipe gesture on different screen sizes

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/ui/signals/SignalsFeedScreen.kt`
- `app/src/main/java/com/example/stocksignal/ui/signals/SignalsFeedViewModel.kt`
- `app/src/main/java/com/example/stocksignal/data/local/entity/GlobalSignalEventEntity.kt`
- `app/src/main/java/com/example/stocksignal/data/local/dao/SignalEventDao.kt`
- `app/src/main/java/com/example/stocksignal/data/repository/SignalsRepository.kt`
- `app/src/main/java/com/example/stocksignal/data/local/db/StockSignalDatabase.kt` (migration)

**Unit Tests:**
- Test signal dismissal persists to database
- Test undo restores signal visibility
- Test dismissed signals are filtered from query
- Test database migration for new dismissed field

**UI Tests:**
- Verify swipe gesture dismisses signal
- Verify undo action restores signal
- Verify dismissed signal disappears after timeout
- Test swipe in both directions

---

### - [x] 12. Rename and Enhance Rolling Return Z-Score
**Goal:** Rename `returnZScore` to `rollingReturnZScore`, adapt to holding period, and improve documentation.

**Details:**
- Rename function from `returnZScore` to `rollingReturnZScore` in IndicatorCalculator
- Update window parameter to adapt based on holding period (like other indicators):
  - HOURS: window = 10
  - DAYS: window = 15  
  - WEEKS: window = 20
  - MONTHS: window = 30
  - YEARS: window = 50
- Update all call sites to use new function name
- Add comprehensive KDoc explaining rolling window calculation
- Update IndicatorMetric enum: RETURN_ZSCORE_20 → ROLLING_RETURN_ZSCORE
- Update all references in SignalModels, IndicatorAlertEvaluator, and AiSignalScorer
- Add holding period parameter to indicator config and pass through

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/domain/signal/IndicatorCalculator.kt`
- `app/src/main/java/com/example/stocksignal/domain/signal/IndicatorConfig.kt` (add rollingReturnZScoreWindow)
- `app/src/main/java/com/example/stocksignal/domain/signal/SignalModels.kt`
- `app/src/main/java/com/example/stocksignal/domain/signal/IndicatorAlertEvaluator.kt`
- `app/src/main/java/com/example/stocksignal/data/ai/AiSignalScorer.kt`
- `app/src/main/java/com/example/stocksignal/domain/model/IndicatorAlert.kt`

**Unit Tests:**
- Test function rename doesn't break existing tests
- Test rolling window adapts correctly to each holding period
- Update all existing returnZScore tests to use new name
- Add tests for each holding period window size
- Verify calculation correctness for different windows

---

### - [x] 13. Display Price and Percent Change in Search Results
**Goal:** Show current price and percent change next to each stock in search results.

**Details:**
- Parse price (432.7500) and percent change (0.43%) from search API response
- Update SearchResult data class to include price and percentChange fields
- Modify CmpParser to extract these values from API response
- Display in SearchScreen results list: "TSLA.US - $432.75 (+0.43%)"
- Use green color for positive changes, red for negative
- Handle cases where price/percent data is missing (show ticker only)
- Format price with appropriate decimal places based on value
- Format percent with + or - sign

**API Response Example:**
```
TSLA.US~Tesla Inc~XNAS~432.7500~0.43%~4
```
Fields: ticker~name~exchange~price~percentChange~other

**Files to modify:**
- `app/src/main/java/com/example/stocksignal/data/stooq/model/SearchResult.kt`
- `app/src/main/java/com/example/stocksignal/data/stooq/parser/CmpParser.kt`
- `app/src/main/java/com/example/stocksignal/ui/search/SearchScreen.kt`

**Unit Tests:**
- Test CmpParser extracts price correctly
- Test CmpParser extracts percent change correctly
- Test CmpParser handles missing data gracefully
- Test price formatting for different magnitudes
- Test percent formatting with sign

**UI Tests:**
- Verify price displays in search results
- Verify percent change shows with correct color
- Verify formatting is consistent

---

### - [x] 14. Update App Icon with SS.jpeg
**Goal:** Replace current app icon with SS.jpeg using black background.

**Details:**
- Locate SS.jpeg in Downloads folder
- Generate all required mipmap density icons (mdpi, hdpi, xhdpi, xxhdpi, xxxhdpi)
- Create adaptive icon with:
  - Foreground: SS.jpeg content
  - Background: Solid black (#000000)
- Generate both regular (ic_launcher) and round (ic_launcher_round) variants
- Update mipmap resources in appropriate density folders
- Maintain vector drawable format where possible for scalability
- Ensure icon meets Android design guidelines (safe zones, size)
- Update monochrome variant for themed icons (Android 13+)

**Files to modify/create:**
- `app/src/main/res/mipmap-mdpi/ic_launcher.png`
- `app/src/main/res/mipmap-hdpi/ic_launcher.png`
- `app/src/main/res/mipmap-xhdpi/ic_launcher.png`
- `app/src/main/res/mipmap-xxhdpi/ic_launcher.png`
- `app/src/main/res/mipmap-xxxhdpi/ic_launcher.png`
- `app/src/main/res/mipmap-mdpi/ic_launcher_round.png` (and other densities)
- `app/src/main/res/mipmap-anydpi/ic_launcher.xml` (update background color)
- `app/src/main/res/mipmap-anydpi/ic_launcher_round.xml` (update background color)
- `app/src/main/res/drawable/ic_launcher_background.xml` (set to black)

**Process:**
1. Load SS.jpeg and validate format
2. Use Android Asset Studio or similar tool to generate icon set
3. Set background to #000000 (black)
4. Ensure foreground safe zone compliance
5. Generate all density variants
6. Test icon appearance on different launchers

**UI Tests:**
- Verify icon displays correctly on home screen
- Verify adaptive icon works on Android 8+
- Verify icon appears in app switcher
- Test on both light and dark launcher themes

---

### - [x] 15. Run Full Test Suite and Fix Any Failures
**Goal:** Ensure all changes integrate correctly and existing functionality is preserved.

**Details:**
- Run complete unit test suite: `./gradlew testDebugUnitTest`
- Run instrumentation tests: `./gradlew connectedDebugAndroidTest`
- Fix any test failures introduced by changes
- Update test mocks/stubs as needed for new functionality
- Ensure code coverage doesn't decrease significantly
- Run lint: `./gradlew lintDebug` and fix any critical issues
- Build release variant: `./gradlew assembleRelease`
- Manually test critical user flows on device/emulator

**Test Areas:**
- AI score generation with new holding period context
- Signal dismissal and undo
- Rolling return z-score calculation
- LLM download flow
- Notification permission flow
- All info dialogs display correctly
- Light/dark mode contrast on tiles

---

## Signal Changes (2026-12-15)

Branch `feature/range-band-rule-flips`. Evidence and test code live in `~/AndroidStudioProjects/forecast-lab`
(`REPORT.md` §3, `TESTS.md`); nothing there ships with the app.

- **Likely-range band** (`domain/signal/RangeBand.kt`): 10th–90th percentile of the price over the holding
  period (Hours/Days 5 trading days, Weeks 21, Months/Years 63), no drift, centred on the latest price.
  Shared GARCH(1,1) α 0.088 β 0.887 with ≥ 250 daily returns, reverting to the stock's own variance over its
  last ≤ 1,260 returns; EWMA λ 0.94 with 60–249 returns; no band below 60. Shown on the stock detail screen
  only: a "Likely range in …" line on the price card and a cone on the 6M/1Y/5Y charts. Data comes from
  `StockRepository.getDailyHistory()` (the 5Y chart cache, 24 h). In the lab this exact method held 84% of
  outcomes in its 80% band over 2005–2026 on 22 US tickers.
- **Unusual-move flag:** the latest price's move against the band's forecast of that day's size, flagged at
  ≥ 3× (about 3 times per stock per year). A chip on the stock detail screen and on watchlist cards
  (`ui/components/UnusualMoveChip`, testTags `stock_unusual_move` and `watchlist_unusual_move_<SYMBOL>`). Both
  read the same 5-year daily history (`getDailyHistory`, 24 h cache) and the same check
  (`RangeBandCalculator.unusualMove`; the watchlist calls `latestUnusualMove`, whose band sizes don't depend on
  the horizon), so they always agree. No separate alert: answer 28 put the move into the score.
- **MACD and Bollinger flipped on daily bars** (`RuleBasedSignalModel`, detected by `isDailyBars`, median gap
  ≥ 12 h). RSI and the other rules unchanged; 10-minute bars keep the textbook reading. Reason ids for the
  flipped readings: `macd_rising_fade`, `macd_falling_rebound`, `bb_above_upper_fade`, `bb_below_lower_rebound`.
  Honest caveat from the lab: this version scored about the same as the old one, and no version of the
  score beat simply holding the stocks when followed stock by stock.
- **Big-move rule faded on daily bars** (answer 28, lab round 3): today's move ÷ the band's usual daily size,
  ×20, capped at ±60, sign reversed (reason id `unusual_move_fade`; rolling z-score fallback with under 61
  daily closes). +0.7% a year vs the textbook rule when followed stock by stock on 598 fresh stocks, but only
  when trading at the close that produced the rating; a day later no better than the original app (−0.25% a
  year [−1.21, +0.63], lab `scripts/fade_timing_check.py`).
  The unusual-move chip stays on the detail screen beside the badge.
- **Badge uses the rule score:** `SignalResult.displayScore`/`displayConfidence` and `NotificationEvent`'s are
  the rule values; Gemma's score shows only in its own AI Score row.
- **Sell needs 3 of the 7 rules (answer 29B):** `SignalEngine.combine` holds a Sell-range score (≤ −30) at −29
  (Hold) unless at least `MIN_SELL_AGREEMENT` = 3 rules score below zero (`sellVotes`, `holdBackSell`), on every
  holding period. Because every tier comes from the score, badges, watchlist sort and filters, history,
  snapshots, alerts and the feed all agree. `SignalResult.sellHeldBack` marks it; the detail price card shows
  "Sell held back: only N of the 7 rules point to Sell, and a Sell needs 3." (testTag `stock_sell_held_back`);
  Avg and Mode keep the unadjusted values. Lab evidence (`forecast-lab/PREREGISTRATION.md` §6): on 598 stocks
  never used before, followed a day late, +0.93% a year vs the unfiltered rating [+0.37, +1.72], level with
  holding (+0.05% [−0.05, +0.15]), Sells 5.27 → 0.50 per stock per year. Before the filter, 78% of Sell days had
  one rule pointing to Sell, and 92.5% of those were the faded big-move rule alone. Tested on daily bars only;
  the owner chose to apply it to Hours/Days (10-minute bars) too.
- **Golden tests:** `RangeBandCalculatorTest` compares against `forecast-lab/scripts/app_band_reference.py`
  (synthetic series in `app/src/test/resources/range_band/`). If the constants or method change, regenerate
  with `.venv/bin/python -I scripts/app_band_reference.py` in the lab and paste the printed `Golden(...)` lines.
- **Daily bars for Weeks/Months/Years everywhere (11A):** `ScoringBars` picks the bars to score; the detail
  screen (from its 5-year history), watchlist cards (their 5-year daily history, cut to the window), background watchlist
  and mover alerts and indicator-alert scores all score the holding period's daily window, so the flips and
  the faded big-move rule apply on every screen. Hours/Days keep 10-minute bars. Background runs (watchlist,
  movers, indicator-alert scores) use the same 5-year daily history as the screens: the 24-hour cache read
  without a request (`getFreshCachedSeries(…, FIVE_YEAR)`), a paced `getDailyHistory` only when it is missing or
  stale, a fetched 5-year daily series as is; the window is cut from it. If it can't be had, the fetched series is
  scored alone (cut to the window when it covers it).
- **Confidence uses the band (answer 10B: "keep it, with band width in place of ATR"):** the calm part (10%)
  of `SignalEngine`'s confidence uses `dailyRange` = half the width of the next day's likely range as a fraction
  of the price (`bandHalfWidth`: from the 5-year history when the caller passes it, see "One band everywhere";
  otherwise from the scoring bars when they are daily, EWMA under a year, GARCH from a year).
  10-minute bars (Hours/Days) and daily histories under 61 closes keep ATR(14) ÷ close. The weights are
  unchanged: 50% score size, 40% agreement, 10% calm (range ÷ 5%, capped at 1); `MetricExplanations.CONFIDENCE`
  now describes exactly this.
- **Watchlist daily data:** cards read the 5-year daily history once per stock per day (24-hour cache shared
  with the detail screen) for the chip and for Weeks/Months/Years scoring; when today's intraday series is
  under 20 bars, its last 6 months stand in. The watchlist no longer requests the separate 6-month daily
  series, so Weeks/Months/Years make the same number of requests as before and Hours/Days add one cached
  daily request per stock per day. Since 2026-12-15 a refresh first paints every new card from the caches
  (today's 10-minute cache and the 5-year cache) with no request and no Gemma run, then fetches each stock's
  live bars and 5-year history one at a time (`paintFromCache`, then `fetchMarketData`).

## Review fixes (2026-12-15)

From the code review of `b2877c3` (the owner's answers 1A and 2A); lab evidence unchanged.
- **One band everywhere:** the big-move rule and the confidence's calm part take the band from the stock's
  5-year daily history whenever the caller has it and it ends on the scored bar (`bandHistory` through
  `SignalsRepository.computeSignal`/`checkCachedSignal` → `SignalEngine.computeSignal` →
  `RuleBasedSignalModel.compute`; `RuleBasedSignalModel.bandCloses`). Before, Weeks/Months scored 6 months of
  bars and so measured the move against an EWMA from those bars, while the chip and the lab test used GARCH on
  the full history: the reason's "N× usual" and the chip could disagree. The detail screen, watchlist cards and
  background runs all pass the history. `SignalsRepository.evaluateAndStoreSignal` (fetch-time events) would still use
  the fetched bars, but it never runs: every `StockRepository.getSeries` caller passes `eventType = null` (see "Review
  fixes (2026-12-18)").
- **No score from the wrong bars:** on Weeks/Months/Years the detail screen holds the score until the 5-year
  history has loaded or failed (`StockDetailUiState.scorePending`, "Scoring on daily bars…", testTag
  `stock_score_pending`), then scores once; before, it scored the chart's bars (e.g. 10-minute, textbook
  reading) and changed tier a moment later, starting Gemma twice. A failed or empty refresh keeps the bars
  already loaded. New watchlist cards painted from the caches without a cached 5-year history show "Scoring…"
  (`WatchlistCardState.scorePending`, testTag `watchlist_score_pending_<SYMBOL>`) until the live pass scores them.
- **Volatility scaling removed (2A):** `RuleBasedSignalModel` no longer computes ATR or scales its per-rule
  scores (×0.6 / ×0.8 for very calm bars); the badge never used those scaled values (`SignalEngine` reads the
  reasons' unscaled impacts), so nothing visible changes.
- **Test status (2026-12-15):** 694 unit tests pass. On the 4GB_Ram emulator all 72 instrumented tests pass (1 skipped,
  as before) except `SettingsFlowIsolationIntegrationTest.settingsChangeEmitsUpdatedValue`, which timed out (5 s) in 2
  of 3 runs and passed once (settings DataStore, untouched here). `mergedDebugCoverageVerification` (the 100% gate behind `check`) fails
  project-wide and did before: 75.1% of lines, 55.7% of branches, 61 classes never run. Of the 191 lines this change
  touched, 188 are covered (the other 3 are a suspend-function header and two older default values).
- **Done:** 10B and the watchlist chip (2026-12-15). The owner's answer 28 replaced the unusual-move-alerts
  plan (13A): the unusual move lives in the score, so score-based alerts carry it.
- **Band constants:** fixed. Refitting them every year was 0.4–0.5% better than never refitting over
  2011–2026 (forecast lab `scripts/refit_test.py`), under the 1% bar set beforehand.

## Gemma 4 E2B swap (2026-12-16)

The owner's answers 45, 74A, 77A/50B, 83C (thinking on; replaced by 104C, off) and 98–99 (`docs/DATA_PROVIDERS.md` §10).
- **Model:** `LocalModelSpec.GEMMA_4_E2B` (provided by `LlmRuntimeModule.provideLocalModelSpec`):
  `gemma-4-E2B-it.litertlm`, 2,588,147,712 bytes, Apache-2.0, Hugging Face `litert-community/gemma-4-E2B-it-litert-lm`
  pinned at commit `b3ca0d2f`, SHA-256 checked. It replaces Gemma 3 1B (`gemma3-1b-it-int4.litertlm`, 584 MB) and the
  270M model; their files and the runtime's cache are deleted after the new download.
- **Runtime:** LiteRT-LM 0.16.1 (the newest release built with Kotlin 2.2; 0.17 and later need Kotlin 2.4 metadata) and
  kotlinx-coroutines 1.9.0. Replaced on 2026-12-28 by our own build in `:litertlm` (see "AI model choice (2026-12-28)"). GPU unless the device looks like an emulator, has no OpenCL, or an earlier GPU start
  crashed the app (a `<file>.gpu-starting` mark left behind becomes `<file>.gpu-crashed`); a GPU start that throws falls
  back to the CPU. The manifest asks for `libOpenCL.so` and `libvndksupport.so` with `required="false"`.
- **Token budget:** 4,096 tokens for prompt plus answer (`LocalModelSpec.maxTokens`, answer 45). The answer gets 512
  tokens (`AiSignalScorer.ANSWER_OUTPUT_TOKENS`), or 1,536 with thinking (`THINKING_OUTPUT_TOKENS`), because the thinking
  counts toward the answer (with 600 the answer came back empty). The prompt is cut to fit the rest:
  `LocalModelService.maxInputChars` = (4,096 − answer tokens − 64) × 1.8 characters.
- **Thinking setting:** Settings → AI model → "Think before scoring" (testTag `settings_ai_thinking`,
  `AppSettings.aiThinkingEnabled`, DataStore key `ai_thinking_enabled`), off by default since 2026-12-17 (answer 104C;
  83C had it on): one score took 12.9 s without thinking and 40–78 s with it on the 4 GB emulator.
- **Download:** resumable: a `.part` file continued with an HTTP Range request; the finished file must match the pinned
  size and SHA-256 before it replaces anything. The check (size, last-modified time, hash) is remembered in the
  SharedPreferences file `local_model_check`, so the 2.6 GB file is hashed once (a file known to be wrong is not read
  again either). Leaving onboarding or Settings stops the download and keeps the `.part` file for the next one.
  Settings has "Delete AI model"; it waits for any AI score being generated before closing the model.
- **Download checks (answer 98, A and B):** onboarding and Settings call `LocalModelService.checkBeforeDownload()`
  first. Too little free space stops the download with "Not enough free space: the AI model needs 3.1 GB free."
  (`getLocalModelRequiredBytes`: what is left of the file after any partial `.part` download, plus 20% of the file).
  Off Wi-Fi a "Not on Wi-Fi" question asks first (`MobileDataDownloadDialog`, "Download anyway" / "Cancel"). An
  already-downloaded model skips both. Wording in `ui/components/AiModelDownload.kt` (`AiModelText`).
- **"Runs on" line (answer 99A):** Settings → AI model shows "Runs on: GPU" or "Runs on: CPU (slower)" (testTag
  `settings_ai_runs_on`). `LocalModelService.getBackendStatus()` returns the backend of the last start (remembered in
  `local_model_check` until the model is deleted) or, before any start, the one the next start will try, shown with
  "(expected)". It replaces the "GPU unavailable" toast, which only the removed translation prompt showed; that
  warning code is gone.
- **Translation removed (77A/50B):** headlines reach the News tab and the AI prompt ("News headlines:") as published.
  `NewsTranslationService` is now `LocalModelService` (package `data.translation` kept). Gone: `offlineTranslationEnabled`
  and its DataStore handling, the stock detail translation prompt and toast, `StockNewsItem.translatedTitle` and
  `translatedPublishedAtText`, and `StockRepository.updateOverviewNews` (it only saved translated headlines).
- **Build:** the Play Asset Delivery pack `gemma3_1b_model` is no longer built (`settings.gradle.kts`); its folder stays
  in git (the owner's answer 100B), and so does the `android-asset-pack` plugin alias its build file uses. The
  `asset-delivery` library and the unused `play-services-tflite` libraries were removed on 2026-12-18 (LiteRT-LM needs
  neither). To put the model on a test device without the app downloading it:
  `./gradlew pushAiModel -PaiModelPath=/path/to/gemma-4-E2B-it.litertlm`, or add `-PpushAiModel` to
  `connectedDebugAndroidTest` (the file defaults to the repo root, which git ignores).
- **74A measurement (2026-12-16, `AiScoreOnDeviceMeasurementTest`):** run on a temporary copy of `4GB_Ram` (same
  android-36 Google APIs arm64 image, 4 cores, 4 GB RAM; a 12 GB disk because `4GB_Ram`'s 6 GB disk had only 2.3 GB
  free beside other apps; the copy was deleted afterwards). Emulator = CPU backend. A typical prompt (20 of 120 daily
  bars, indicators, the rule summary, the overview, 10 headlines) is 4,270 characters, about 2,372 tokens by the
  app's 1.8-characters-a-token rule; the room is 6,336 characters with thinking off and 4,492 with thinking on, so
  thinking leaves 222 characters spare. Load and first answer 3.6 s; one AI score 12.9 s with thinking off; 77.5 s
  with thinking on (the first answer, 40.4 s, was cut off mid-JSON, probably out of its 1,536-token budget, and the
  retry took 37.1 s). Both completed answers gave score 68 and confidence 72, exactly the rule score and confidence
  in the prompt (the cut-off thinking answer had 65 and 80). Memory: the app went from 126 MB to a peak of 3,016 MB
  (PSS; 2,696 MB resident); the device's free memory fell to 1,285 MB of 3,921 MB and Android closed 47 background
  processes; the app survived. On the owner's phone (GPU) gemma-lab measured 1,860 MB peak.
- **Prompt bench (answer 103, 2026-12-17):** `AiPromptBenchExportTest` (unit test, skipped unless the environment
  variables `PROMPT_BENCH_CASES` and `PROMPT_BENCH_OUT` are set) writes the app's exact rule score and AI prompt for
  stock-days built by the forecast lab (`scripts/prompt_bench_cases.py`); `scripts/prompt_bench.py` runs them and edited
  versions through Gemma 4 E2B on the Mac (`AiSignalScorer.buildPrompt` is `internal` for this). On 60 stock-days of
  2015–2019 with today's prompt Gemma's AI score and confidence were the rule score and confidence in all 60: today's
  AI score adds nothing. Without those two lines it called 54 of 60 Buy; with the meaning of the numbers spelled out
  ("calibrated"/"lean") 50 of 60 Hold and 2 copies; "lean" (10 bars, 5 headlines) uses 1,421 tokens instead of 1,945.
  Real tokens: about 1.72 characters a token (the app assumes 1.8). Details: lab `results/prompt_bench/RESULTS.md`.
- **Lean prompt in the app (answer 106A, 2026-12-17):** `AiSignalScorer.buildPrompt` no longer hands Gemma the rule
  score and confidence, asks for reasons and summary before score and confidence, says what the numbers mean (most
  stocks have no clear edge; stay within −29..29 unless several pieces of evidence agree; don't copy a number) in place
  of the tier thresholds, and sends 10 bars and 5 headlines (`RECENT_CANDLE_COUNT`, `MAX_NEWS_ITEMS`). Checked: the app's
  new prompts equal the bench's "lean" text on all 150 bench stock-days.
- **Does the AI score predict? (lab §16, answer 107A, 2026-12-17):** on 1,500 stock-days of 2011–2020, its rank
  correlation with the next 63 trading days' excess return was +0.034 [−0.003, +0.079] (not clearly above zero), the
  rule score's −0.061 [−0.111, −0.015], AI minus rule +0.095 [+0.043, +0.152]: better than the badge, not proven on its
  own. Details: `docs/SIGNAL_EVIDENCE.md`, lab `results/predict16/RESULTS.md`.
- **Not done yet:** the same check on the phone; the 45A prompt with "all or most" of the stock's data (comes with
  the Finnhub data, P2); the cloud option (84).
- **Tests (2026-12-16):** 717 unit tests pass (11 skipped) and `assembleDebug` builds. That is 721 before this step
  minus 4 translation-only tests (the local-model translation test, the two `updateOverviewNews` tests, and two
  stock-detail translation tests replaced by one that checks headlines show as published). `deleting the ai model
  succeeds quietly` now waits up to 5 s for the delete, which runs on `Dispatchers.IO` (it failed once on a busy
  machine). Instrumented tests not run for this step.
- **Tests (2026-12-17):** 732 unit tests pass (12 skipped, including `AiPromptBenchExportTest`) after thinking was
  switched off by default (104C) and the prompt went lean (106A; a new `AiSignalScorerTest` case pins it).
- **Tests for 98/99 (2026-12-16):** 730 unit tests pass (11 skipped) and `assembleDebug` builds. The 13 new ones:
  `LocalModelServiceTest` 6 (backend remembered and expected, a GPU start in progress isn't a crash, space needed
  after a partial download, check order, the real checks), `SettingsViewModelTest` 3, `OnboardingViewModelTest` 2,
  `AiModelTextTest` 2. On the `4GB_Ram` emulator started with 4 GB (`-memory 4096 -no-snapshot`; its saved setting is
  2 GB) all 74 instrumented tests pass, 2 skipped (`LocalModelServiceLiveTest` and `AiScoreOnDeviceMeasurementTest`,
  which need the model on the device), including the new "Runs on" and "Not on Wi-Fi" checks.
- **Device-test fix:** `app/build.gradle.kts` hooked `pushAiModel` into `connectedDebugAndroidTest` with
  `hasProperty("pushAiModel")`, which was always true (Gradle exposes the task of that name as a project property), so
  every device run tried to push the model; it now checks `providers.gradleProperty("pushAiModel")`, so only
  `-PpushAiModel` adds the push (the old `-x pushLocalTranslationModel` workaround is not needed).

## Review fixes (2026-12-18)

From the review of the whole branch (`b2877c3`..`c2447f3`); the owner's answers: all A except 7B (keep
`LocalModelService`'s test-only methods) and 17B (commit and push once all tests and lint pass).
- **AI score kept across chart switches (1A):** `StockDetailViewModel` ties the AI score to the bars it scored
  (`AiSignalKey`: ticker, scored window, last bar, bar count), not to the chart range. On Weeks/Months/Years every chart
  range scores the same daily window, so a chart switch or a refresh with no new bar used to replace the AI score with
  the bare rule score and never bring it back, and an AI score finishing after a chart switch was dropped. Now the
  score already shown is kept (`aiSignalApplied`) and a finishing one is shown if its key is still current
  (`applyAiSignal`).
- **No card stuck on "Scoring…" (2A):** a watchlist card painted from the caches that waits for its daily bars scores
  its cached bars when the live pass gets nothing (both requests fail, or an unexpected error), with no request and no
  Gemma run (`WatchlistViewModel.scoreWithoutDailyHistory`).
- **Indicator alerts follow the run's AI switch (3A):** `NotificationWindowRunner.evaluateIndicatorAlerts` passes the
  run's `skipAiGeneration` (no AI when the window disallows it or uses premarket data); before, the score attached to
  an indicator alert could start Gemma in a run without AI.
- **Model closed only when idle (4A):** `LocalModelService` takes the runtime inside `localInferenceMutex` and closes it
  (`deleteLocalModel`, now `suspend`, and the end of a download) only while holding that lock, then `localRuntimeLock`.
- **No second read of a known file (5A), download stops with its screen (6A):** see "Gemma 4 E2B swap" → Download.
- **Kept (7B):** `isLocalModelAvailable`, `isLocalModelUsable`, `getLocalModelExpectedBytes`, `getLocalModelSha256` and
  `getLocalModelIncompatibilityMessage` have no caller in the app today, only tests.
- **Fetch-time events (10A):** `SignalsRepository.evaluateAndStoreSignal` and the `eventType` path in `StockRepository`
  are dead code: every caller of `getSeries`/`getSeriesForPremarket` passes `eventType = null`. Left in place; if it is
  ever used again, it must score the holding period's daily window with the band history like the other paths.
- **Smaller fixes:** decimal points in the big-move reason and the free-space message use `Locale.US` like the
  unusual-move chip (11A); `SharedPreferences` edits use `edit { }` (12A, lint `UseKtx`); the search trims what is typed
  before asking Stooq (a typed Enter went out as `q=AAPL%0A`, 14A).
- **Running the app:** on the emulator Stooq answers with its JavaScript "verify your browser" page, so live data
  can't be checked there; the device tests use test data, and the owner checks the APK on the phone (21A).

## AI model choice (2026-12-28)

The owner's answers 50A–65A (2026-12-28): StockSignal offers three on-device models for the AI score, recommends one for
the phone right now, and picks GPU or CPU by timing both. Bonsai's case is smaller phones, not better picks: in the
forecast lab its AI score did no better than Gemma's (lab §18, 2026-12-26: Bonsai 2 2B's Buys +0.89% over 63 days
[−0.78, +2.50], Gemma's +0.42%; its Sells went the wrong way).
- **Models** (`LocalModelSpec.ALL`, most accurate first; `LocalModelCatalog` from `LlmRuntimeModule`):
  | Model | File | Download | Peak memory, S21 FE (GPU / CPU) | Correct on our tests | Hosted |
  |---|---|---|---|---|---|
  | Gemma 4 E2B | `gemma-4-E2B-it.litertlm` | 2.6 GB | 1.86 GB / ~3.0 GB (CPU on the 4 GB emulator) | 93% | Hugging Face @ `b3ca0d2f` |
  | Bonsai 2 4B (Prism ML) | `bonsai2-4b-int2-cpu-4k.litertlm` | 1.2 GB | 2.04 GB / 1.92 GB | 90% | `ai_models/` (Git LFS) @ `48103da` |
  | Bonsai 2 2B (Prism ML) | `bonsai2-2b-int2-cpu-4k.litertlm` | 519 MB | 1.14 GB / 1.19 GB | 83% (71% thinking) | `ai_models/` @ `48103da` |
  "Correct on our tests" = share of 114 checks on gemma-lab's 30 app-shaped prompts, thinking off. The Bonsai files are
  Prism ML's ternary weights copied exactly into 2-bit `.litertlm` files (gemma-lab/bonsai2; `ai_models/README.md`).
  They are downloaded from the commit that added them (52B: Git LFS; GitHub Free gives 10 GiB of LFS downloads a
  month, about 19 of the 2B or 8 of the 4B).
- **Runtime (51A):** `:litertlm` vendors LiteRT-LM main `a1aec81f` (Kotlin API copied unchanged) and our Bazel build of
  `liblitertlm_jni.so` with YNNPACK and LiteRT's 2-bit GPU support, from Bonsai Bench 0.1.4; Google's releases can't run
  the 2-bit files fast. arm64 only (the x86 library is gone, APK 140.0 → 129.5 MB) and aligned for 4 KB pages, not 16 KB
  (lint `Aligned16KB`); a phone that can't load it gets "not usable on this device", no crash. `litertlm/VENDORED.md` has
  the details and how to switch back. YNNPACK is on for all three (`LocalModelSpec.enableYnnpack`): Bonsai needs it to
  be fast, and without it Gemma took XNNPACK's path, which died with SIGILL on the emulator (an M4 Mac's emulator reports
  SVE2 that the Mac can't run; YNNPACK on is also how Gemma was measured on the owner's phone). Gemma's drafter
  (speculative decoding) stays off, as measured.
- **One model at a time (59A):** `LocalModelService.downloadLocalModel(spec, …)` checks the new file (size, SHA-256), then
  deletes the other models' files, marks, partial downloads and the runtime cache (`activate`). The model on the phone
  is remembered (`local_model_check`: `active_model`; the remembered hash names its model in `model_id`); installs from
  before have no ids and are recognised by their file (and the pinned hash).
- **Recommendation (54A first step, 55A, 64):** `AiModelAdvisor.recommend(DeviceState)`. Tiers: working GPU and ≥ 5 GiB
  reported (a 6 GB phone) → Gemma on the GPU; no GPU and ≥ 7 GiB (8 GB) → Gemma on the CPU; no GPU and 5–7 GiB → Bonsai
  2 4B; under 5 GiB → Bonsai 2 2B. Then the pick must fit in free memory now + 15% of the total (`memoryBudgetMb`),
  else the most accurate smaller model that fits (`Fit.STEPPED_DOWN`), else the 2B anyway (`Fit.TOO_LITTLE_FREE`). The
  owner's S21 FE (5,365 MB, 1,677 MB free) gets Gemma on the GPU. Settings re-checks on every resume; onboarding
  downloads the recommended model. Wording: `AiModelText.recommendationTitle/Reason`.
- **Speed test (54A second step, 65A, no GPU/CPU control):** after a download (Settings and onboarding) and on "Test speed
  again", `LocalModelService.runSpeedTest()` runs LiteRT-LM's `benchmark` (256 prompt / 32 answer tokens) on the GPU (if
  usable; crash marks as for answers) then the CPU, sampling `/proc/self/status` VmRSS, and keeps the faster backend
  (`speed_choice`); the CPU is skipped when the GPU worked and the model's CPU peak doesn't fit `memoryBudgetMb`.
  `startSpeedTest()` runs it in the service's own scope; `speedTestState` follows it. "Runs on" reads
  "CPU (faster than the GPU on this phone)" when the test chose the CPU.
- **Settings card (57A):** `ui/settings/AiModelCard.kt` (built by `AiModelsState.build`): intro ("bigger is usually smarter
  but needs more memory; Gemma is the exception on a GPU"), the recommendation and why, each model's note (download,
  memory, time per stock, % correct; this phone's speed test for the model on it), Prism ML's attribution, the 2B's
  thinking warning (61A), Download / "Download and switch" with a confirm, progress, "Runs on", the speed test line,
  "Think before scoring", "Delete AI model". testTags: `settings_ai_recommendation`, `settings_ai_model_<id>`,
  `settings_ai_download_<id>`, `settings_ai_download_confirm`, `settings_ai_speed_test`, `settings_ai_speed_test_run`,
  `settings_ai_thinking_warning_<id>`, `settings_ai_delete`. The old "AI Model Management" card is gone.
- **Answers (60A):** `AiSignalScorer.normalizeRawJson` takes the first complete JSON object (string-aware), so Bonsai's
  "answer, stray `</think>`, answer again" reads; `mendMissingCommas` adds a comma before `"score"`/`"confidence"`/
  `"summary"`/`"reasons"` on a new line when the JSON doesn't parse (111 of the 123 retries in lab §18); anything else
  still gets the one retry.
- **Tests:** unit `LocalModelServiceTest` (switching, legacy prefs, speed test), `AiModelAdvisorTest`, `AiModelTextTest`,
  `AiModelsStateTest`, `AiSignalScorerTest` (answers), `SettingsViewModelTest`, `OnboardingViewModelTest`; device
  `UiScreenCoverageTest` (the card), `LocalModelServiceLiveTest` (answer and speed test with whatever model is on the
  device), `AiScoreOnDeviceMeasurementTest` (any model), and the opt-in `LocalModelDownloadLiveTest`
  (`-Pandroid.testInstrumentationRunnerArguments.aiModelDownload=<id>`: downloads that model from its real host).
  `./gradlew pushAiModel -PaiModelPath=…` (a full path) pushes any of the three files (one at a time).
  `LocalModelService.releaseRuntime()` frees a test's model: several test classes in one process each made a service,
  and three Gemma runtimes (about 3.8 GB) got the app killed on the 4 GB emulator.
- **Emulator runs (2026-12-28, temporary AVD: android-36 Google APIs arm64, 4 GB, 12 GB disk; CPU only, the emulator has
  no GPU; the emulator runs on the M4 Pro, so these speeds are far above a phone's CPU):**
  | Model | Speed test (tokens a second, prompt / answer) | App memory | One AI score, thinking off / on |
  |---|---|---|---|
  | Gemma 4 E2B (downloaded by the app from Hugging Face: 2.6 GB in 154 s, checked) | 173–220 / 66–67 | 2.2–2.3 GB | 8.7 s / 28.2 s |
  | Bonsai 2 4B | 51.0 / 14.3 | 2.7 GB | 55.7 s / over 5 min (hit the scorer's 5-minute limit: no score) |
  | Bonsai 2 2B | 131–135 / 33–34 | 1.6–1.7 GB | 14.0 s / 44.4 s |
  Each answered "Blue" to the sky question. After the push, the app downloaded both Bonsai files from their pinned
  Git LFS links (`LocalModelDownloadLiveTest`): the 2B (519 MB) in 22 s and the 4B (1.2 GB) in 46 s, both passing the
  size and SHA-256 check, then the speed test (CPU 134 / 34.8 and 47.1 / 13.8) and an answer. The temporary AVD was
  deleted afterwards. Found on the way: without YNNPACK, Gemma took XNNPACK's path and died with
  SIGILL (an M4 Mac's emulator reports SVE2 it can't run), so YNNPACK is now on for all three; saved speed-test figures
  were rounded and didn't read back equal (now full precision).

## Owner reminders
- **Each month, check Google's LiteRT-LM releases (answer 51A, 2026-12-28):** the app runs our own LiteRT-LM build
  (`litertlm/`) because Google's releases can't run Bonsai's 2-bit files fast. When a release can (2-bit weights on the
  GPU and YNNPACK on the CPU), switch back (`litertlm/VENDORED.md`); rebuild ours sooner only for a serious bug. Before
  a public release, ask the owner whether to rebuild it for 16 KB memory pages.
- **Cloud AI option (asked 2026-12-16, answer 84):** phones that can't run Gemma 4 E2B will get a cloud AI option later. Not built yet; remind the owner when the Gemma 4 E2B swap lands and at each phase review.

- **TODO, mid to late 2027 (asked 2026-12-18, answer 108B):** the paper autopilot buys on the AI score's Buy but sells
  only on the badge's 3-of-7 Sell, because the lab's §16 found the AI's Sells didn't help (33 Sells, +5.64% over 63 days
  vs the average stock [−8.32, +19.31]). In about 6 to 12 months, update the on-device AI model and re-run §16
  (`forecast-lab/scripts/predict16.py`) to see whether its Sells help; if so, let the autopilot sell on them. A frontier
  model did no better (lab §17, 2026-12-18: Claude Opus 5.5 +0.028 [−0.073, +0.138], its 27 Sells +4.90% over 63 days),
  but it recognized the company in 18 of 30 hidden prompts, so the clean version needs data from after its training.
  Inline: the TODO in `AiSignalScorer`.
- **TODO, once the Alpaca and Finnhub keys and P2's data are in (answer 109A, 2026-12-18):** a forward test free of
  hindsight: every trading day both models (Gemma on the phone's prompt, and a frontier model such as Claude Opus
  through `claude -p` with no tools) score a fixed list of about 100–200 stocks with news, the scores are saved, and
  each is checked once its 3 months have passed (first results about 3 months in), with the measures of lab §16–§17.

## Original Open TODOs
- Stock detail follow action placeholder in `app/src/main/java/com/example/stocksignal/ui/stockdetail/StockDetailScreen.kt`.
- Intraday API upgrade/backfill note in `app/src/main/java/com/example/stocksignal/data/repository/StockRepository.kt`.

## Key Class Reference (Quick Lookup)

### Notification Pipeline
- `NotificationScheduler` — AlarmManager alarm orchestration based on settings/frequency.
- `NotificationAlarmReceiver` → `WindowRunService` → `NotificationWindowRunner` — alarm → receiver-side skip/pre-notify handling → foreground service → signal evaluation.
- `BackgroundStooqExecutionGate` / `BackgroundStooqRunPolicy` — FIFO serialization and skip policy for background Stooq work.
- `NotificationQueueProcessor` — caps, quiet hours, active-notification blocking, queue management.
- `NotificationPublisher` — renders and posts Android system notifications.
- `NotificationActionReceiver` — handles dismiss + add-to-watchlist user actions.
- `NotificationBootReceiver` / `NotificationBootstrapWorker` / `NotificationReconcileWorker` — boot recovery + periodic state cleanup.

### Signal Evaluation
- `IndicatorCalculator` — RSI, MACD, SMA, Bollinger, ATR, Z-scores.
- `IndicatorConfig` — adaptive indicator windows per HoldingPeriod.
- `RuleBasedSignalModel` (SignalModels.kt) — 7-metric composite scoring.
- `SignalEngine` — orchestrates scoring + confidence calculation.
- `IndicatorAlertEvaluator` — 8-metric threshold crossover detection.
- `RangeBandCalculator` (RangeBand.kt) — likely-range band and unusual-move flag from up to 5 years of daily closes.
- `ScoringBars` — which bars the score uses (intraday for Hours/Days, the daily window for Weeks/Months/Years).
- `AiSignalScorer` — AI score prompt building, thinking budget, caching, response parsing (first JSON object, comma mend).
- `LocalModelService` / `LocalModelSpec` (package `data/translation`, name kept) — the three pinned on-device models: download (one at a time), check, speed test, GPU/CPU start, generation.
- `AiModelAdvisor` — which model to recommend for the phone right now; `AiModelsState` / `AiModelCard` — Settings' AI model card.

### Data
- `StockRepository` — data fetch, caching, intraday accumulation, premarket candles.
- `SignalsRepository` — signal computation, AI integration, cooldown, event management.
- `StooqRepository` / `StooqSearchRepository` / `MarketMoversRepository` — Stooq API data fetching.
- `StooqBlockInterceptor` / `StooqRequestBlocker` — rate limiting and 24h blocking.
- `StooqExecutionGate` — mutex serializing Stooq HTTP.
- `ExternalExecutionGate` — mutex serializing on-device LLM inference.
- `SettingsRepository` — DataStore preferences (holdingPeriod, frequency, sensitivity, etc.).

### Room Database (v7)
- 9 entities: WatchlistItem, GlobalSignalEvent, IntradayDataCache, StockDetailCache, StockOverviewCache, MarketMoversCache, NotificationState, Note, SearchHistory.
- Migrations 1→7 documented in `docs/CURRENT_DESIGN.md` §12.2.

## Workflow
- Make sure the project builds and passes tests after each todo item is done.

## Commands
Gradle 8.13 cannot run on Java 25 (the build fails with just "What went wrong: 25.0.4.1"). Use JDK 17–21, e.g.
`export JAVA_HOME=~/Library/Java/JavaVirtualMachines/corretto-21.0.6/Contents/Home`.

Build:
- `./gradlew assembleDebug`

Unit tests:
- `./gradlew testDebugUnitTest`

Instrumentation tests:
- `./gradlew connectedDebugAndroidTest`

Lint:
- `./gradlew lintDebug`

Run:
- Open Android Studio and run the `app` configuration.
