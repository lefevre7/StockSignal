# StockSignal — Current Design Document

> **Generated:** 2026-03-31  
> **App Version:** Room DB v7  
> **Based on:** Exhaustive codebase analysis + [INITIAL_DESIGN.md](INITIAL_DESIGN.md) + git history

---

## Table of Contents

1. [Product Overview](#1--product-overview)
2. [Architecture Overview](#2--architecture-overview)
3. [Navigation & Screen Map](#3--navigation--screen-map)
4. [End-to-End Signal Pipeline](#4--end-to-end-signal-pipeline)
5. [Notification Scheduling & Delivery](#5--notification-scheduling--delivery)
6. [Signal Evaluation Engine](#6--signal-evaluation-engine)
7. [AI Scoring Layer](#7--ai-scoring-layer)
8. [Data Fetch & Caching](#8--data-fetch--caching)
9. [Notification Queuing & Throttling](#9--notification-queuing--throttling)
10. [User Interaction Flow](#10--user-interaction-flow)
11. [Boot & Recovery Flow](#11--boot--recovery-flow)
12. [Room Database Schema](#12--room-database-schema)
13. [Settings & Configuration](#13--settings--configuration)
14. [Stooq Network Layer](#14--stooq-network-layer)
15. [UI Components & Design System](#15--ui-components--design-system)
16. [Test Coverage](#16--test-coverage)
17. [Changes from Initial Design](#17--changes-from-initial-design)
18. [Not Yet Implemented](#18--not-yet-implemented)
19. [Class Reference by Layer](#19--class-reference-by-layer)

---

## 1 — Product Overview

StockSignal is an Android app that:

- Lets users **search stocks** (via Stooq.com) and add them to a **watchlist**.
- Shows a rich **Stock Detail** view with interactive charts (1D–5Y time ranges).
- Computes a five-level **signal** (Strong Buy → Strong Sell) with numeric score, confidence, and plain-language explanations using a **rule-based technical indicator engine + optional on-device AI enrichment** (Gemma 4 E2B, Bonsai 2 4B or Bonsai 2 2B on LiteRT-LM; the app recommends one for the phone).
- Sends **local notifications** for (A) signals related to the user's watchlist and (B) market movers (largest increasers/decreasers) even if not watched.
- All computation and notification generation happens **locally** — no backend server.
- Informational only — does not execute trades.

---

## 2 — Architecture Overview

```mermaid
flowchart TD
    subgraph UI["UI Layer (Jetpack Compose)"]
        WS[WatchlistScreen]
        MM[MarketMoversScreen]
        SF[SignalsFeedScreen]
        SD[StockDetailScreen]
        SS[SearchScreen]
        NS[NotesScreen]
        ST[SettingsScreen]
        OB[OnboardingScreen]
    end

    subgraph VM["ViewModel Layer"]
        WVM[WatchlistViewModel]
        MMVM[MarketMoversViewModel]
        SFVM[SignalsFeedViewModel]
        SDVM[StockDetailViewModel]
        SVM[SearchViewModel]
        NVM[NotesViewModel]
        STVM[SettingsViewModel]
        OBVM[OnboardingViewModel]
        ASVM[AppStateViewModel]
    end

    subgraph Domain["Domain Layer"]
        SE[SignalEngine]
        RBM[RuleBasedSignalModel]
        IC[IndicatorCalculator]
        IAE[IndicatorAlertEvaluator]
        ICfg[IndicatorConfig]
        IDE[IntradayDataExporter]
    end

    subgraph Data["Data Layer"]
        SR[SignalsRepository]
        StR[StockRepository]
        WR[WatchlistRepository]
        MR[MarketMoversRepository]
        SetR[SettingsRepository]
        AIS[AiSignalScorer]
        LMS[LocalModelService]
        LLM[LiteRtLlmRuntime]
    end

    subgraph Network["Network Layer"]
        SApi[StooqApi Retrofit]
        SBI[StooqBlockInterceptor]
        SRB[StooqRequestBlocker]
        SEG[StooqExecutionGate Mutex]
    end

    subgraph Persistence["Persistence Layer"]
        RoomDB[(Room DB v7)]
        DS[(DataStore Settings)]
        DDS[(DataStore Diagnostics)]
    end

    subgraph Notifications["Notification Layer"]
        NS2[NotificationScheduler]
        NAR[NotificationAlarmReceiver]
        WRS[WindowRunService]
        NWR[NotificationWindowRunner]
        NQP[NotificationQueueProcessor]
        NP[NotificationPublisher]
        NACR[NotificationActionReceiver]
    end

    UI --> VM
    VM --> Data
    VM --> Domain
    Data --> Network
    Data --> Persistence
    Domain --> Data
    Notifications --> Data
    Notifications --> Domain
    Notifications --> Persistence
```

**Tech Stack:**
| Component | Technology |
|-----------|-----------|
| UI | Jetpack Compose + Material3 |
| Navigation | Compose Navigation (single-activity) |
| DI | Hilt |
| State | StateFlow + Kotlin Flow |
| Local DB | Room (v7, 9 entities) |
| Settings | DataStore (Preferences) |
| Charts | Compose Canvas, drawn by hand (Vico 2.0.0 is declared in Gradle but not used) |
| Networking | Retrofit + OkHttp + Jsoup |
| Background | AlarmManager + Foreground Services |
| AI | LiteRT-LM, our build of main a1aec81f (`litertlm/`); Gemma 4 E2B, Bonsai 2 4B or Bonsai 2 2B, on-device |
| Concurrency | Kotlin Coroutines |

---

## 3 — Navigation & Screen Map

```mermaid
flowchart TD
    Launch[App Launch] --> CheckOB{Onboarding completed?}
    CheckOB -- No --> OB[OnboardingScreen]
    CheckOB -- Yes --> Home

    OB --> Home[Bottom Nav Host]

    subgraph BottomNav["Bottom Navigation"]
        Home --> WL[Watchlist]
        Home --> MV[Market Movers]
        Home --> SG[Signals]
        Home --> NT[Notes]
        Home --> SET[Settings]
    end

    WL --> Search[SearchScreen]
    WL --> Detail
    MV --> Detail
    SG --> Detail
    Search --> Detail[StockDetailScreen]

    DeepLink[Deep Link] --> Detail
    Notif[Notification Tap] --> DeepLink
```

**Routes:**

| Screen | Route | Parameters |
|--------|-------|------------|
| Watchlist | `watchlist` | — |
| Market Movers | `movers` | — |
| Signals Feed | `signals` | — |
| Notes | `notes` | `?symbol={symbol}` (optional) |
| Settings | `settings` | — |
| Onboarding | `onboarding` | — |
| Search | `search` | — |
| Stock Detail | `stock/{ticker}` | `?eventId={id}&openAlerts={bool}` |

**Deep Link:** `stocksignal://stock/{TICKER}?eventId={ID}`

---

## 4 — End-to-End Signal Pipeline

This is the master diagram showing how a stock signal travels from raw price data to a notification on the user's phone.

```mermaid
flowchart TD
    A[AlarmManager fires at scheduled window] --> B[NotificationAlarmReceiver]
    B --> C[WindowRunService]
    C --> D{Duplicate run within 60s?}
    D -- Yes --> SKIP[Skip execution]
    D -- No --> E[NotificationWindowRunner.run]

    E --> F[Load Settings]
    F --> G{Watchlist signals enabled?}
    G -- Yes --> H[Loop each watchlist item]
    G -- No --> I{Market movers enabled?}

    H --> H1{Alert enabled and not snoozed?}
    H1 -- No --> H_NEXT[Next item]
    H1 -- Yes --> H2[StockRepository.getSeries]
    H2 --> H3[ScoringBars: daily window for Weeks/Months/Years]
    H3 --> H4[SignalsRepository.computeSignal; indicator alerts: IndicatorAlertEvaluator]
    H4 --> H5[SignalEngine.computeSignal]
    H5 --> H6{AI scoring enabled?}
    H6 -- Yes --> H7[AiSignalScorer.score]
    H6 -- No --> H8[Use rule-based score]
    H7 --> H8
    H8 --> H9{Score above threshold and not in cooldown?}
    H9 -- Yes --> H10[Add to candidates]
    H9 -- No --> H_NEXT
    H10 --> H_NEXT

    H_NEXT --> I

    I -- Yes --> J[Loop each market mover]
    I -- No --> K

    J --> J1[Same evaluation chain]
    J1 --> K

    K[NotificationQueueProcessor] --> L{Active notification visible?}
    L -- Yes --> M[Queue events for later]
    L -- No --> N{Daily cap reached?}
    N -- Yes --> M
    N -- No --> O{Quiet hours active?}
    O -- Yes --> M
    O -- No --> P[NotificationPublisher postDigest]

    P --> Q[Android system notification]

    Q --> R{User action?}
    R -- Tap --> S[Open StockDetailScreen via deep link]
    R -- Swipe dismiss --> T[NotificationActionReceiver marks dismissed]
    R -- Add to Watchlist --> U[WatchlistRepository upsert]
```

---

## 5 — Notification Scheduling & Delivery

### 5.1 — Scheduling Lifecycle

```mermaid
flowchart TD
    subgraph Triggers["Schedule Triggers"]
        T1[App startup NotificationBootstrapWorker]
        T2[Device boot NotificationBootReceiver]
        T3[Settings change StockSignalApplication]
        T4[Manual force SettingsViewModel]
    end

    T1 & T2 & T3 & T4 --> SCH[NotificationScheduler.schedule]

    SCH --> FP{Fingerprint changed?}
    FP -- No and not force --> NOOP[Skip reschedule]
    FP -- Yes or force --> CANCEL[Cancel obsolete alarms]

    CANCEL --> FREQ{Frequency?}
    FREQ -- THREE_PER_DAY --> W3[Schedule ALL windows]
    FREQ -- ONE_PER_DAY --> W1[Schedule MARKET_OPEN_MINUS only]
    FREQ -- ONE_PER_WEEK --> WW[First MARKET_OPEN_MINUS + weeklyDay]
    FREQ -- ONLY_WHEN_OPEN --> NONE[No background alarms]
    FREQ -- DEV_FIVE_MINUTES --> WD[First window 5-min repeat]

    W3 & W1 & WW & WD --> ALARM[AlarmManager set alarms]

    ALARM --> ROBOTS[Schedule robots.txt daily check]
    ROBOTS --> PREMARKET[Schedule premarket samples 0-4]
```

### 5.2 — Window Types

| Type | Intent Extra | Handler | Purpose |
|------|-------------|---------|---------|
| `TYPE_WINDOW` | `window` | `WindowRunService` | Main signal evaluation + notification posting |
| `TYPE_PRE_NOTIFY` | `pre_notify` | `NotificationAlarmReceiver` | Posts a user-visible "Window scheduled — Runs in Xm at H:MM" notification; auto-dismissed when `TYPE_WINDOW` fires. No live Stooq call. |
| `TYPE_ROBOTS` | `robots` | `RobotsTxtCheckWorker` | Daily Stooq robots.txt compliance check |
| `TYPE_PREMARKET` | `premarket` | `PremarketQuoteWorker` | Pre-market bid/ask data (5 samples, 10-min intervals) |

### 5.3 — Schedule Windows

Windows are configurable via `SettingsRepository` as `List<ScheduleWindow>`:

```kotlin
data class ScheduleWindow(
    val id: String,
    val type: ScheduleWindowType,  // FIXED_LOCAL or MARKET_OPEN_MINUS
    val hour: Int?, val minute: Int?,
    val offsetMinutes: Int?,       // e.g. -10 = 10 min before market open
    val zoneId: String?            // e.g. "America/New_York"
)
```

**Defaults:** 10 min before US market open (9:20 ET), 11:00 local, 14:00 local.

---

## 6 — Signal Evaluation Engine

### 6.1 — Computation Flow

```mermaid
flowchart TD
    INPUT[PriceCandle list + HoldingPeriod + ChartRange] --> CONFIG[IndicatorConfig resolve adaptive windows]

    CONFIG --> IC[IndicatorCalculator]

    IC --> RSI[RSI period 9-14]
    IC --> MACD_C[MACD fast/slow/signal]
    IC --> SMA[SMA short + long]
    IC --> BOLL[Bollinger Bands period 10-20]
    IC --> ATR[ATR period 7-20]
    IC --> VOLZ[Volume Z-Score window 10-50]
    IC --> RETZ[Rolling Return Z-Score window 10-50]

    RSI & MACD_C & SMA & BOLL & ATR & VOLZ & RETZ --> RBM[RuleBasedSignalModel 7 rules]

    RBM --> M1["MA Crossover +/-60 max"]
    RBM --> M2["RSI +/-40 max"]
    RBM --> M3["MACD +/-30 max (flipped on daily bars)"]
    RBM --> M4["Bollinger +/-30 max (flipped on daily bars)"]
    RBM --> M5["Volume Momentum +/-40 max"]
    RBM --> M6["Breakout 20 bars +/-35 max"]
    RBM --> M7["Big move +/-60 max (daily bars: against the band, faded)"]

    M1 & M2 & M3 & M4 & M5 & M6 & M7 --> FIRED["Reasons: only the rules that fired, with their impacts"]

    FIRED --> SE[SignalEngine]
    SE --> SCORE["Score: most common impact rounded to 5 if one value occurs at least twice, else the rounded average; -100..100; a Sell (<= -30) with fewer than 3 rules below zero is held at -29"]
    SE --> CONF["Confidence 0-100: 50% score size, 40% agreement, 10% calm (band's 1-day width on daily bars, ATR on 10-minute bars)"]
    SE --> REASONS["Top 3 reasons by impact magnitude"]

    SCORE & CONF & REASONS --> RESULT["SignalResult score confidence reasons modelScores"]
```

- **Only fired rules count.** `SignalEngine` builds the score from the model's reasons, so a rule that
  didn't fire is left out (not averaged in as zero). (The model's ATR "volatility scale", which never reached
  the score, was removed on 2026-12-15.) The return z-score rule fires on nearly every bar, so it drives most scores.
- **A Sell needs 3 of the 7 rules** (2026-12-15, the owner's answer 29B, every holding period). If the score
  is in the Sell range (≤ −30) but fewer than 3 rules score below zero, `SignalEngine.combine` holds it at −29,
  the edge of Hold (`MIN_SELL_AGREEMENT`, `holdBackSell`), and sets `SignalResult.sellHeldBack`; the detail
  price card then says "Sell held back: only N of the 7 rules point to Sell, and a Sell needs 3." Avg and Mode
  keep the unadjusted values. Every tier is computed from the score, so badges, sorting, filters, history,
  snapshots, alerts and the feed all see the held value. Why: before the filter, 78% of Sell days had a single
  rule pointing to Sell (92.5% of those the faded big-move rule after a big up day, firing alone). In the forecast
  lab (`PREREGISTRATION.md` §6) the filter cut Sells from 5.27 to 0.50 per stock per year on 598 stocks never
  used before and, followed a day late, beat the unfiltered rating by +0.93% a year [+0.37, +1.72] while staying
  level with simply holding (+0.05% [−0.05, +0.15]). It was tested on daily bars only.
- **MACD and Bollinger read the other way on daily bars** (2026-12-15). Above-signal-and-rising MACD and
  a close above the upper band count toward Sell; below-and-falling MACD and a close below the lower band
  count toward Buy, with reasons that say so ("In 20 years of daily data this was followed by…"). Daily
  bars are detected from the candles (median gap ≥ 12 hours), so the 6M/1Y/5Y charts and the 6M daily
  fallback use the flipped reading and 10-minute bars keep the textbook one. RSI and the other rules are
  unchanged. **The big-move rule also reads the other way on daily bars** (2026-12-15, the owner's answer 28):
  it measures today's log return against the stock's usual daily size from `RangeBandCalculator` (since
  2026-12-15 from the 5-year daily history the band and the unusual-move chip use, whenever the caller passes it
  and it ends on the scored bar, so the reason's "N× usual" matches the chip; otherwise from the scored bars:
  EWMA under a year, GARCH from a year) and a big up day counts toward Sell, a big down day toward Buy
  (reason id `unusual_move_fade`; with under 61 daily closes it falls back to the rolling z-score, still
  faded). In the forecast lab's pre-registered round 3 (598 stocks never used before) this beat the textbook
  rule by +0.7% a year [+0.1, +1.5] when followed stock by stock; it still trailed simply holding by 0.2% a
  year. That gain, and the MACD/Bollinger flips' gain, held only when trading at the very close that produced
  the rating: traded a day later, this version vs the original app was −0.25% a year [−1.21, +0.63], and every
  version trailed holding by 0.7–1.0% a year (lab `scripts/fade_timing_check.py`, 4,674 stocks). Since 11A, Weeks, Months and Years always score daily bars (§6.2), so these readings apply on every
  screen; only the Hours and Days holding periods, which score 10-minute bars, keep the textbook reading.
  Evidence: `~/AndroidStudioProjects/forecast-lab/REPORT.md` §3 — on 22 US tickers over
  2005–2026, Bollinger and MACD "bullish" days were followed by weaker 3-month returns than their
  "bearish" days (Bollinger −2.2%, MACD −0.7%), and on 554 random US stocks the fitted weights flipped
  both. The same tests found that no version of the score, this one included, beat simply holding the
  stocks when followed stock by stock.

### 6.1a — Likely-Range Band and Unusual-Move Flag

`RangeBandCalculator` (`domain/signal/RangeBand.kt`, pure Kotlin) turns up to 5 years of daily closes into
the stock's likely price range over the holding period (10th to 90th percentile, "8 in 10 chance", no
drift, centred on the latest price) and flags unusual moves:

| Input | Method |
|-------|--------|
| ≥ 250 daily returns (about a year) | Shared-parameter GARCH(1,1), α 0.088, β 0.887, reverting to the stock's own variance over its last ≤ 1,260 returns |
| 60–249 returns | RiskMetrics EWMA, λ 0.94, seeded with the first 60 returns' variance |
| < 60 returns | No band |

- **Horizon by holding period:** Hours/Days 5 trading days ("1 week"), Weeks 21, Months and Years 63.
- **Unusual move:** the latest price's move from the previous daily close, against the band's forecast
  of that day's size; flagged at ≥ 3× (about 3 times per stock per year in the lab).
- **Where it shows:** the stock detail screen — a "Likely range in 3 months: $X – $Y" line and the
  unusual-move chip on the price card, and a shaded cone on the 6M/1Y/5Y charts — and the same chip on
  watchlist cards (2026-12-15). Both read the same 5-year daily history, so they always agree.
- **Confidence (answer 10B):** the 10% "calm" part of the rule confidence uses half the width of the next
  day's band, as a fraction of the price, instead of ATR, whenever the score uses daily bars; 10-minute bars
  and daily histories under 61 closes keep ATR.
- **Data:** `StockRepository.getDailyHistory()` reads the 5Y daily series through the 5Y chart cache
  (24 h TTL), so it adds at most one request per stock per day and never stores a signal event.
- **Validation:** the lab's Python copy (`forecast-lab/scripts/app_band_reference.py`) produces the golden
  values in `RangeBandCalculatorTest`; with this exact method the 80% band held 84% of outcomes at 1 week,
  3 weeks and 3 months on 22 US tickers over 2005–2026 (worst year 2008).

### 6.2 — Holding Period Adaptation

The `IndicatorConfig` adapts all indicator windows based on the user's `HoldingPeriod`:

| Period | SMA Short/Long | RSI | MACD (f/s/sig) | Bollinger (period, sd) | ATR | Vol Z | Return Z |
|--------|---------------|-----|----------------|------------------------|-----|-------|----------|
| HOURS | 5 / 10 | 9 | 5/13/5 | 10, 2.0 | 7 | 10 | 10 |
| DAYS | 5 / 20 | 11 | 8/17/7 | 15, 2.0 | 10 | 15 | 15 |
| WEEKS | 20 / 50 | 14 | 12/26/9 | 20, 2.0 | 14 | 20 | 20 |
| MONTHS | 50 / 100 | 14 | 12/26/9 | 20, 2.0 | 14 | 30 | 30 |
| YEARS | 50 / 200 | 14 | 12/26/9 | 20, 2.5 | 20 | 50 | 50 |

**Which bars are scored (`ScoringBars`, the owner's answer 11A, 2026-12-15).** Hours and Days score the
intraday series of the chart or watchlist (10-minute bars, 6M daily fallback when there are under 20).
Weeks, Months and Years always score daily bars, whatever chart is on screen: the last 6 months for Weeks
and Months, the last 5 years for Years (`IndicatorConfig.useIntradayData()` decides). The daily bars come
from the 24-hour caches: the stock detail screen uses the 5-year history it loads for the band; watchlist
cards use their 5-year daily history cut to the window (one request per stock per day, which also feeds
their unusual-move chip; its last 6 months stand in when today's intraday series is short); background alerts, mover alerts and the score
attached to indicator alerts use the same 5-year history (read from the 24-hour cache without a request,
fetched once only when missing or stale; a fetched 5-year daily series is used as is) and cut the window from
it. Every caller also passes that history as the band behind the big-move rule and the confidence. Until the
daily bars have loaded, the detail screen shows "Scoring on daily bars…" and new watchlist cards "Scoring…"
instead of scoring other bars; if they fail to load, the chart's own bars are scored as before (a watchlist card
whose live and daily requests both fail scores its cached bars, with no request and no Gemma run). The detail screen labels
the score with the scored window ("Signal for 6M"). The holding period still sets the default chart range
(Weeks → 1M, Months → 6M, Years → 5Y). `breakoutWindow` is defined but the breakout rule always uses 20 bars.

### 6.3 — Signal Tier Mapping

| Score Range | Tier | Label | Color |
|------------|------|-------|-------|
| 60 to 100 | STRONG_BUY | Strong Buy | Deep Green |
| 30 to 59 | BUY | Buy | Green |
| -29 to 29 | NEUTRAL | Hold | Gray |
| -59 to -30 | SELL | Sell | Amber |
| -100 to -60 | STRONG_SELL | Strong Sell | Red |

### 6.4 — Alertable Metrics

`IndicatorAlertEvaluator` monitors 8 metrics for threshold crossovers:

| Metric | What it Detects |
|--------|----------------|
| RSI_14 | Oversold (<30) / Overbought (>70) |
| MACD_HISTOGRAM | Momentum direction change |
| MACD_LINE | Trend reversal |
| SMA_50_DISTANCE | % distance from 50-period MA |
| SMA_200_DISTANCE | % distance from 200-period MA |
| BOLLINGER_PERCENT_B | Band position (breakout/breakdown) |
| ATR_PERCENT | Volatility spikes |
| ROLLING_RETURN_ZSCORE | Return anomaly detection |

---

## 7 — AI Scoring Layer

```mermaid
flowchart TD
    REQ[Signal computation request] --> CACHE{AI cache check key ticker+range+lastCandleTime+candleCount}

    CACHE -- Hit and fresh TTL 10 min --> MERGE[Merge AI fields into SignalResult]
    CACHE -- Miss --> SKIP_CHECK{skipAiGeneration flag?}

    SKIP_CHECK -- true --> RULE[Return rule-based score only]
    SKIP_CHECK -- false --> MEM{Available memory >= 500MB?}

    MEM -- Low --> LITE[Reduced prompt 5 candles no news]
    MEM -- OK --> FULL[Full prompt 10 candles 5 headlines fundamentals]

    LITE & FULL --> PROMPT[Build prompt: what the numbers mean, holding period, indicators, rule readings without the rule score, overview, candles; reasons before score]

    PROMPT --> LLM[On-device model: Gemma 4 E2B, Bonsai 2 4B or 2B on our LiteRT-LM; temp 0.0 topK 20 topP 0.9 timeout 5 min; 4096 tokens in all, answer 512 or 1536 with thinking]

    LLM --> PARSE{Parse JSON response?}
    PARSE -- Success --> STORE[Store in AI cache]
    PARSE -- Fail --> RETRY{Attempts < 2?}
    RETRY -- Yes --> LLM
    RETRY -- No --> RULE

    STORE --> MERGE

    MERGE --> RESULT["SignalResult with aiScore aiConfidence aiSummary aiReasons"]
```

**What the AI score changes (2026-12-15):** nothing on the badge. `SignalResult.displayScore` and
`NotificationEvent.displayScore` are the rule-based score, so the badge, tier, watchlist sorting and
alerts follow the rules; Gemma's score, when there is one, appears only in its own "AI Score / AI
Confidence" row and the AI reasoning text.

**AI Response Schema** (reasons first since 2026-12-17, so the score follows them; the reader accepts any order):
```json
{
  "reasons": [
    {"title": "...", "detail": "..."}
  ],
  "summary": "Brief analysis...",
  "score": -100 to 100,
  "confidence": 0 to 100
}
```

**Models (since 2026-12-28, answers 50A–65A):** one of three, and only one on the phone at a time (59A).
| Model | File | Download | Peak memory on a Galaxy S21 FE (GPU / CPU) | Correct on our tests | Hosted at |
|-------|------|----------|------------------------------------------|----------------------|-----------|
| Gemma 4 E2B (Google, Apache-2.0) | `gemma-4-E2B-it.litertlm` | 2,588,147,712 bytes (2.6 GB) | 1.86 GB / about 3.0 GB (CPU measured on the 4 GB emulator) | 93% | Hugging Face `litert-community/gemma-4-E2B-it-litert-lm` @ `b3ca0d2f` |
| Bonsai 2 4B (Prism ML, Apache-2.0) | `bonsai2-4b-int2-cpu-4k.litertlm` | 1,151,270,624 bytes (1.2 GB) | 2.04 GB / 1.92 GB | 90% | this repo's `ai_models/` (Git LFS) @ `48103da` |
| Bonsai 2 2B (Prism ML, Apache-2.0) | `bonsai2-2b-int2-cpu-4k.litertlm` | 519,426,592 bytes (519 MB) | 1.14 GB / 1.19 GB | 83% (71% with thinking) | same |

"Correct on our tests" is the share of 114 checks on gemma-lab's 30 app-shaped prompts, thinking off. Speeds on the
S21 FE's GPU (reading the prompt / writing the answer, tokens a second): Gemma 410 / 19.5, Bonsai 4B 86 / 9.4,
Bonsai 2B 225 / 10.3; about 14 s, 38 s and 26 s for one AI score. The Bonsai files are Prism ML's ternary weights
copied exactly into 2-bit LiteRT-LM files (gemma-lab/bonsai2); they need our LiteRT-LM build (`:litertlm`, see
`litertlm/VENDORED.md`), which runs all three. `LocalModelSpec.ALL` pins each file's URL, size and SHA-256, YNNPACK
(on for all three) and the measured figures; `LocalModelCatalog` is the list the app offers.

- **Recommendation (54A, 55A, 64):** `AiModelAdvisor` picks by tier, then lets the memory free right now step it down.
  Tiers: a working GPU and 6 GB or more (5 GiB as Android reports it) → Gemma on the GPU; no working GPU and 8 GB or
  more (7 GiB) → Gemma on the CPU; no working GPU and 6–8 GB → Bonsai 2 4B; less than 6 GB → Bonsai 2 2B. Then the
  pick must fit in the memory free right now plus 15% of the total (what closing background apps usually frees);
  otherwise the most accurate smaller model that fits is recommended, and if none fits the 2B with "close some apps".
  Settings re-checks it every time it comes back into view; onboarding offers the recommended model.
- **GPU or CPU (54A, 65A):** after a download the app runs a speed test (`LocalModelService.runSpeedTest`: LiteRT-LM's
  benchmark, 256 prompt tokens and 32 answer tokens, on the GPU and then the CPU, sampling the app's memory) and uses
  the faster backend that works. The CPU test is skipped when the GPU worked and the model's CPU run wouldn't fit in
  free memory. No manual switch; "Runs on" shows the result, and "Test speed again" reruns it. A GPU start that crashes
  the app still marks the model CPU-only.
- **Each model's note (57A):** download size, memory while running and time per stock (this phone's speed test for the
  model on the phone, the S21 FE's figures for the others), "% correct on our tests", Prism ML's attribution for Bonsai,
  and under Bonsai 2 2B that thinking lowers its accuracy (61A).
- **Answers (60A):** the reader takes the first complete JSON object (Bonsai 2 2B sometimes writes its answer, a stray
  `</think>`, then the answer again) and adds a missing comma before a key on a new line (Bonsai's most common slip);
  anything else still gets the one retry.

The limit is 4,096 tokens for prompt and answer together; the answer gets 512 tokens, or 1,536 when "Think before
scoring" is on (off by default since 2026-12-17, answer 104C), because the thinking counts toward the answer.
`LocalModelService.maxInputChars` cuts the prompt to fit what is left: (4,096 − answer tokens − 64) × 1.8 characters.
The old Gemma 3 1B (~584 MB) and 270M files are deleted after any new download. Headlines are no longer translated:
the prompt and the News tab use them as published.

Before downloading, onboarding and Settings check free space (too little stops the download and says how many GB it
needs) and Wi-Fi (off Wi-Fi a "Not on Wi-Fi" question names the model and its size and offers "Download anyway").
Settings → AI model shows where the model runs: "Runs on: GPU", "Runs on: CPU (slower)" or "CPU (faster than the GPU
on this phone)", from its last start or the speed test, or marked "(expected)" before the first one.

Leaving onboarding or Settings stops a download; the `.part` file is kept and the next download resumes it with a
Range request. A download of another model deletes the model on the phone only after the new file has passed its
size and SHA-256 check. Deleting the model, or replacing it, waits until any AI score being generated has finished,
because closing LiteRT-LM under a running answer could crash the app. A file whose SHA-256 is already known (same
size and modified time) is never read again, whether it matched or not.

On the stock detail screen the AI score belongs to the bars it scored (ticker, scored window, last bar, bar count),
not to the chart range: on Weeks/Months/Years every chart range scores the same daily window, so switching the chart
or refreshing with no new bar keeps the AI score shown, and one that finishes after a chart switch is still shown.

Measured on a 4 GB emulator (CPU, 2026-12-16): a typical prompt is 4,270 characters; one AI score takes 12.9 s
without thinking and 77.5 s with it; the app peaks at about 3.0 GB (PSS).

---

## 8 — Data Fetch & Caching

### 8.1 — Data Flow

```mermaid
flowchart TD
    subgraph Fetch["Data Fetch"]
        UI_REQ[ViewModel requests data] --> CACHE_CHECK{Cache fresh? TTL check}
        CACHE_CHECK -- Yes --> RETURN_CACHE[Return cached data]
        CACHE_CHECK -- No --> GATE[StooqExecutionGate mutex acquire]
        GATE --> BLOCK_CHECK{Stooq blocked? 429/439/timeouts}
        BLOCK_CHECK -- Yes 24h block --> ERR[Return Error or stale cache fallback]
        BLOCK_CHECK -- No --> THROTTLE[3000ms gap + 0..2000ms jitter]
        THROTTLE --> API[StooqApi HTTP request]
    end

    subgraph Parse["Response Parsing"]
        API -- Daily CSV --> CSV_P[CSV Parser to StockData]
        API -- Intraday CSV --> ICSV_P[Intraday Parser to IntradayStockData]
        API -- Search JS --> CMP_P[CmpParser to SearchResult]
        API -- Overview HTML --> OV_P[StockOverviewParser Jsoup to StockOverview]
        API -- Movers HTML --> MM_P[MarketMoversHtmlParser to MarketMoversSection]
        API -- Quote HTML --> PQ_P[PremarketQuoteParser to PremarketQuote]
    end

    subgraph Store["Cache Storage Room"]
        CSV_P & ICSV_P --> SDC[StockDetailCacheEntity seriesJson]
        ICSV_P --> IDC[IntradayDataCacheEntity 1-year accumulation]
        OV_P --> OVC[StockOverviewCacheEntity fundamentals + news]
        MM_P --> MMC[MarketMoversCacheEntity by range+direction]
    end

    SDC & IDC & OVC & MMC --> RETURN[Return to ViewModel]
```

### 8.2 — Cache TTL Summary

| Resource | TTL | Storage | Retention |
|----------|-----|---------|-----------|
| Price series (intraday) | 10 minutes | Room (StockDetailCache) | Refreshed on demand |
| Price series (daily) | 24 hours | Room (StockDetailCache) | Refreshed on demand |
| Intraday candles (accumulated) | N/A | Room (IntradayDataCache) | **1 year rolling** |
| Market movers | 10 minutes | Room (MarketMoversCache) | Refreshed on demand |
| Stock overview + news | 10 minutes | Room (StockOverviewCache) | Refreshed on demand |
| AI signal cache | 10 minutes | In-memory (AiSignalScorer) | Per (ticker, range, lastCandle) |
| Signal cooldown | 24 hours | Room (GlobalSignalEvent) | Per (ticker, tier) pair |
| Campaign ID | App lifetime | In-memory | Single fetch |

### 8.3 — Intraday Data Accumulation

`StockRepository.accumulateIntradayData()` passively builds a 1-year history of 10-minute candles:

1. Groups incoming candles by date
2. **Historical dates** (before today): stored once, never updated (immutable)
3. **Today's date**: mergeable — new candles are upserted with existing
4. Data older than 365 days is auto-deleted
5. Stored in `IntradayDataCacheEntity` (symbol + date composite PK)
6. Can be exported to CSV via `IntradayDataExporter`

### 8.4 — Stooq API Endpoints

| Endpoint | Method | Data | Parser |
|----------|--------|------|--------|
| `GET /` | Home page HTML | Campaign ID | Regex extraction |
| `GET /q/d/l/` | Daily CSV | OHLCV by date | Apache Commons CSV |
| `GET /q/a2/d/` | Intraday CSV | 10-min OHLCV | Custom CSV parser |
| `GET /cmp/` | JS callback | Search results | CmpParser (regex) |
| `GET /q/g/` | HTML tables | Fundamentals + news | Jsoup (StockOverviewParser) |
| `GET /q/` | HTML page | Bid/ask/volume | Regex (PremarketQuoteParser) |
| `GET /robots.txt` | Plain text | Crawl rules | String comparison |

---

## 9 — Notification Queuing & Throttling

### 9.1 — State Machine

```mermaid
stateDiagram-v2
    [*] --> Idle : App starts or notification dismissed

    Idle --> Evaluating : Window alarm fires
    Evaluating --> NoCandidates : No signals pass threshold
    Evaluating --> HasCandidates : Candidates found

    NoCandidates --> Idle

    HasCandidates --> CheckActive : Check active notification
    CheckActive --> Queued : Active notification exists
    CheckActive --> CheckCap : No active notification

    CheckCap --> Queued : Daily cap reached
    CheckCap --> CheckQuiet : Cap not reached

    CheckQuiet --> Queued : In quiet hours
    CheckQuiet --> Published : Outside quiet hours

    Published --> ActiveNotification : Notification posted

    ActiveNotification --> Idle : User dismisses via deleteIntent
    ActiveNotification --> Idle : Stale TTL 24h auto clear

    Queued --> ProcessQueue : Notification dismissed
    ProcessQueue --> Published : Queue has eligible events
    ProcessQueue --> Idle : Queue empty
```

### 9.2 — Throttling Rules

| Rule | Implementation |
|------|---------------|
| **Active notification blocking** | Only one visible notification at a time. New events queued until user dismisses. |
| **Daily cap** | THREE_PER_DAY: max 3, ONE_PER_DAY: max 1, ONE_PER_WEEK: max 1 per week. Counter resets at midnight local time. |
| **Quiet hours** | Per-item override (`quietHoursStart/End`) falls back to global setting. Handles midnight wrap-around. |
| **Signal cooldown** | Same (ticker, tier) pair suppressed for 24 hours. |
| **Stale data** | Background checks skip a stock whose last candle is more than 7 days old (`NotificationWindowRunner.STALE_THRESHOLD`); there is no 10-minute data-age check. |
| **Duplicate run** | `WindowRunService` checks for run within last 60 seconds; skips if found. |

### 9.3 — Notification State Persistence

```kotlin
data class NotificationStateEntity(
    val lastActiveNotificationId: Int?,
    val lastActiveAt: LocalDateTime?,
    val dismissed: Boolean,
    val queuedEventIds: List<String>,
    val notificationCounts: Map<String, Int>,  // key = date/week, value = count
    val lastResetAt: LocalDateTime?
)
```

All state survives app/device restarts via Room persistence.

---

## 10 — User Interaction Flow

```mermaid
sequenceDiagram
    participant User
    participant System as Android System
    participant NAR as NotificationActionReceiver
    participant NQP as NotificationQueueProcessor
    participant WR as WatchlistRepository
    participant MA as MainActivity
    participant SD as StockDetailScreen

    Note over System: Notification posted by NotificationPublisher

    alt User taps notification
        User->>System: Tap notification
        System->>MA: contentIntent deep link
        MA->>SD: Navigate to StockDetailScreen
        SD->>User: Show chart + signal + reasons
    end

    alt User swipes to dismiss
        User->>System: Swipe dismiss
        System->>NAR: deleteIntent ACTION_DISMISS
        NAR->>NAR: Cancel notification from manager
        NAR->>NQP: Mark state dismissed true
        NQP->>NQP: Check queuedEvents
        alt Queue has eligible events
            NQP->>System: Post next notification
        end
    end

    alt User taps Add to Watchlist
        User->>System: Tap action button
        System->>NAR: ACTION_ADD_WATCHLIST
        NAR->>WR: upsert WatchlistItemEntity
        NAR->>NAR: Dismiss notification
    end
```

---

## 11 — Boot & Recovery Flow

```mermaid
flowchart TD
    subgraph BootRecovery["Boot and Recovery"]
        BOOT[Device reboot BOOT_COMPLETED] --> NBR[NotificationBootReceiver]
        NBR --> SCHED[NotificationScheduler schedule force true]

        APP_START[App launched] --> WORK[NotificationBootstrapWorker]
        WORK --> RECONCILE[NotificationQueueProcessor reconcileState]
        RECONCILE --> SCHED2[NotificationScheduler schedule]

        PERIODIC[Periodic trigger] --> REC_WORK[NotificationReconcileWorker]
        REC_WORK --> RECONCILE2[Reconcile stale state + re-establish alarms]
    end

    subgraph Recovery["State Recovery"]
        RECONCILE --> R1[Clear notifications older than 24h]
        RECONCILE --> R2[Reset counts on day boundary]
        RECONCILE --> R3[Cross-check system active notifications]
        RECONCILE --> R4[Process any queued events if eligible]
    end

    subgraph SettingsReactive["Reactive Rescheduling"]
        SETTINGS_CHANGE[User changes settings] --> APP_COLLECT[StockSignalApplication settingsFlow collectLatest]
        APP_COLLECT --> SCHED3[NotificationScheduler schedule]
    end
```

---

## 12 — Room Database Schema

**Database:** `StockSignalDatabase` — Version 7

### 12.1 — Entity Relationship

```mermaid
erDiagram
    WatchlistItemEntity {
        string symbol PK
        string companyName
        string exchange
        datetime addedAt
        boolean alertEnabled
        int minScoreForNotify
        string quietHoursStart
        string quietHoursEnd
        datetime snoozedUntil
        int lastSignalScore
        string lastSignalLabel
        int lastSignalConfidence
        datetime lastSignalTime
        string notes
        int sortOrder
        string tags
        boolean muteMarketMovers
        datetime lastNotifiedAt
        string indicatorAlertsJson
    }

    GlobalSignalEventEntity {
        string id PK
        string type
        string ticker
        int score
        string label
        int confidence
        int aiScore
        int aiConfidence
        string aiSummary
        string aiReasonsJson
        double percentChange
        double price
        datetime generatedAt
        datetime notifiedAt
        string source
        boolean delivered
        int dismissed
        string deepLink
        string reasons
        double avgScore
        int modeScore
        string modelScores
    }

    IntradayDataCacheEntity {
        string symbol PK
        date date PK
        datetime createdAt
        datetime updatedAt
        string candlesJson
    }

    StockDetailCacheEntity {
        string symbol PK
        string range PK
        datetime fetchedAt
        string seriesJson
        double latestPrice
        string indicatorsJson
        string signalHistoryJson
    }

    StockOverviewCacheEntity {
        string symbol PK
        datetime fetchedAt
        double marketCap
        double peRatio
        double dividend
        double week52High
        double week52Low
        string newsJson
    }

    MarketMoversCacheEntity {
        string range PK
        string direction PK
        string itemsJson
        datetime fetchedAt
    }

    NotificationStateEntity {
        int id PK
        int lastActiveNotificationId
        datetime lastActiveAt
        boolean dismissed
        string queuedEventIds
        string notificationCounts
        datetime lastResetAt
    }

    NoteEntity {
        string ticker PK
        string content
        datetime updatedAt
    }

    SearchHistoryEntity {
        string query PK
        datetime lastSearchedAt
        int count
    }

    WatchlistItemEntity ||--o{ GlobalSignalEventEntity : "generates signals for"
    WatchlistItemEntity ||--o{ IntradayDataCacheEntity : "accumulates data"
    WatchlistItemEntity ||--o{ NoteEntity : "has notes"
```

### 12.2 — Migration History

| Migration | Changes |
|-----------|---------|
| **1 → 2** | Added `indicatorAlertsJson` column to `watchlist_items` |
| **2 → 3** | Created `intraday_data_cache` table (symbol, date, createdAt, updatedAt, candlesJson) — **destructive reset** |
| **3 → 4** | Created `stock_overview_cache` table (marketCap, peRatio, dividend, week52High, week52Low, fetchedAt) |
| **4 → 5** | Added `newsJson` column to `stock_overview_cache` for headlines |
| **5 → 6** | Added AI scoring columns to `signal_events`: aiScore, aiConfidence, aiSummary, aiReasonsJson |
| **6 → 7** | Added `dismissed` INTEGER NOT NULL DEFAULT 0 to `signal_events` for swipe-to-dismiss |

### 12.3 — DAOs

| DAO | Entity | Key Operations |
|-----|--------|---------------|
| `WatchlistDao` | WatchlistItemEntity | observe, getBySymbol, getAll, upsert, updateSortOrder, delete |
| `SignalEventDao` | GlobalSignalEventEntity | observeEvents (filtered dismissed=0), observeEventsForTicker, getLatestForTickerAndLabel, dismissSignal, undoDismissSignal |
| `IntradayDataCacheDao` | IntradayDataCacheEntity | getCandlesByDateRange, upsert, deleteOldData |
| `MarketMoversCacheDao` | MarketMoversCacheEntity | getByKey, upsert |
| `StockDetailCacheDao` | StockDetailCacheEntity | getByKey, upsert |
| `StockOverviewCacheDao` | StockOverviewCacheEntity | getBySymbol, upsert |
| `NotificationStateDao` | NotificationStateEntity | getState, upsert |
| `NotesDao` | NoteEntity | observe, getByTicker, upsert, delete |
| `SearchHistoryDao` | SearchHistoryEntity | observeRecent, upsert, deleteAll |

---

## 13 — Settings & Configuration

### 13.1 — AppSettings Data Class

| Setting | Type | Default | Description |
|---------|------|---------|-------------|
| `frequency` | `NotificationFrequency` | THREE_PER_DAY | How often background notifications fire |
| `notificationTypes` | `Set<NotificationType>` | WATCHLIST, MARKET_MOVERS | Which event types generate notifications |
| `quietHours` | `QuietHours` | disabled | Start/end times for notification suppression |
| `scheduleWindows` | `List<ScheduleWindow>` | 9:20 ET, 11:00, 14:00 | Fixed or market-relative alarm times |
| `weeklyDay` | `DayOfWeek` | MONDAY | Day of week for ONE_PER_WEEK frequency |
| `snoozeDuration` | `SnoozeDurationOption` | — | Duration for per-stock snooze |
| `signalSensitivity` | `SignalSensitivity` | minScore=60 | Threshold for notification-worthy signals |
| `selectedChartRange` | `ChartRange` | varies by holdingPeriod | Default chart time range |
| `immediatePostsEnabled` | `Boolean` | false | Immediate notification delivery (vs windowed) |
| `aiThinkingEnabled` | `Boolean` | false | Gemma thinks before scoring (Settings → AI model → "Think before scoring"); off by default since 2026-12-17 (104C) |
| `onboardingCompleted` | `Boolean` | false | Whether user completed onboarding |
| `holdingPeriod` | `HoldingPeriod` | MONTHS | User's investment timeframe |

### 13.2 — Key Enums

```kotlin
enum class NotificationFrequency {
    THREE_PER_DAY,    // Up to 3 notifications/day
    ONE_PER_DAY,      // Max 1/day
    ONE_PER_WEEK,     // Max 1/week
    ONLY_WHEN_OPEN,   // No background notifications
    DEV_FIVE_MINUTES  // Dev mode: 5-minute repeat (hidden)
}

enum class HoldingPeriod {
    HOURS,   // Day trading
    DAYS,    // Swing trading
    WEEKS,   // Short-term
    MONTHS,  // Position trading (default)
    YEARS    // Long-term investing
}

enum class NotificationType { WATCHLIST, MARKET_MOVERS, DIGESTS }

enum class SignalTier {
    STRONG_BUY, BUY, NEUTRAL, SELL, STRONG_SELL
}

enum class AiGenerationState {
    IDLE, QUEUED, GENERATING, COMPLETE, ERROR
}

enum class IndicatorMetric {
    RSI_14, MACD_HISTOGRAM, MACD_LINE,
    SMA_50_DISTANCE, SMA_200_DISTANCE,
    BOLLINGER_PERCENT_B, ATR_PERCENT,
    ROLLING_RETURN_ZSCORE
}
```

---

## 14 — Stooq Network Layer

### 14.1 — Request Pipeline

```mermaid
flowchart LR
    REQ[API Request] --> SEG[StooqExecutionGate Mutex serialization]
    SEG --> SBI[StooqBlockInterceptor]

    SBI --> GAP[Enforce 3000ms gap + 0..2000ms jitter]
    GAP --> BC{Blocked? 403/429/503 or 5 timeouts on any endpoint}
    BC -- Yes --> RESERVE_B[Reserve next gap]
    RESERVE_B --> EXC[StooqBlockedException]
    BC -- No --> HDR[Header Interceptor Chrome 120 Android User-Agent + headers]

    HDR --> LOG[HttpLoggingInterceptor BASIC level]
    LOG --> NET[OkHttp to Stooq.com 120s timeouts]

    NET --> RESP{Response?}
    RESP -- Success --> RESERVE_S[Reserve next gap]
    RESERVE_S --> PARSE[Parser layer]
    RESP -- 403/429/503 --> BLOCK[Block 24 hours]
    RESP -- Timeout --> STREAK{5 consecutive timeouts?}
    STREAK -- Yes --> BLOCK
    STREAK -- No --> RETRY[Increment streak]

    BLOCK --> SRB[StooqRequestBlocker blockedUntilMillis]
    SRB --> REPORT[StooqBlockReporter notification + diagnostics]
```

### 14.2 — Rate Limiting Details

| Mechanism | Value | Purpose |
|-----------|-------|---------|
| Minimum request gap | 3000ms + 0..2000ms jitter | Slow global pacing for Stooq HTTP |
| Consecutive timeout threshold | 5 | Trigger 24h block on repeated Stooq timeout |
| Block duration | 24 hours | HTTP 403/429/503 or 5 timeouts |
| Block notification throttle | 60 seconds | Avoid notification spam |
| Request timeout | 120 seconds | OkHttp connect/read/write |
| Stooq execution gate | `StooqExecutionGate` mutex | Serialize Stooq HTTP separately from on-device LLM inference |
| Background execution gate | `BackgroundStooqExecutionGate` mutex | FIFO queue for background windows, premarket, and robots workers |
| Blocking-path scope | All Stooq endpoints | Any endpoint can trigger the local 24h block on `403`, `429`, `503`, or timeout streak |

### 14.3 — Compliance

- **robots.txt check:** Daily verification that Stooq's robots.txt hasn't changed from the expected `User-agent: *\r\nDisallow:\r\n`. Alert notification on mismatch.
- **Browser spoofing:** Full Chrome 120 Android (Pixel 7) headers to mimic mobile browser.
- **Disclaimer:** App shows "Powered by Stooq.com data" and "Not affiliated with Stooq."

### 14.4 — Background Pacing Investigation (2026-03-31)

This section records the March 31, 2026 review of the Stooq blocking regression around commits `d803197`, `69ca06c`, and `833a8e6`, plus live diagnostics captured after repeated blocks.

**What worked**

- Before the fix landed, raw Stooq HTTP pacing was already present at the interceptor layer. All Stooq requests went through one `OkHttpClient`, `StooqBlockInterceptor`, and the then-shared execution gate, so actual HTTP calls were serialized and normally spaced by 3-5 seconds.
- The `Stooq request pacing (recent)` diagnostics from March 31, 2026 showed real `GET /`, `GET /q/`, and `GET /q/a2/d/` requests with `wait=3065ms` to `4991ms`, which is consistent with the current interceptor gap.
- Normal daily and three-times-daily next-run calculators still skip weekends in the current scheduler code for `FIXED_LOCAL` and `MARKET_OPEN_MINUS` windows.

**What did not work**

- Commit `69ca06c` removed the extra runner-side and repository-side delays. `NotificationWindowRunner.RequestPacer` became a no-op, and `StooqRepository` dropped the old inter-ticker `delay(1000..3000)`. After that change, only the interceptor still enforced pacing.
- `WindowPreNotifyService` was not lightweight prefetch. It waited until the scheduled main window time and then executed `windowRunner.run(...)`, which duplicated the live Stooq load of a normal background window.
- Background work is not a single FIFO today. `NotificationAlarmReceiver` enqueues separate unique WorkManager chains for `robots_txt` and for each premarket sample key (`market_open_minus_10:0` through `:4`), so multiple background jobs can overlap in time and compete for the same Stooq HTTP gate.
- The March 31, 2026 background worker log showed this overlap directly. Example: `06:40:01.850 premarket_quote start key=market_open_minus_10:0`, `06:40:01.914 ...:1`, and `06:40:01.937 ...:2` all started within the same second.
- Premarket sample `0` is expensive by design. It bulk-fetches intraday data for `watchlist + movers`, and then all five samples fetch per-ticker quote pages. With the reported `12` watchlist tickers and `5` movers, that can produce dozens of live Stooq calls before the main window begins.
- Movers homepage fetches are duplicated. The main window fetches increasers and decreasers separately, and premarket sample `0` fetches movers again to build the bulk intraday prefetch list.
- Once the app is already locally blocked, `StooqBlockInterceptor` still enforces `enforceMinGap()` on every request (including blocked ones) — pacing runs unconditionally before the block check. The blocked path also calls `reserveNextGap()` before throwing `StooqBlockedException`, so the 3-5s cadence is maintained throughout block periods and across block/unblock transitions. Gate diagnostics show `hold=3000-5000ms` on blocked requests rather than `0-1ms`.
- The documented values in this file and in `AGENTS.md` had drifted out of sync with code. The old `50ms gap` and `3 timeout strikes` description was no longer accurate.

### 14.5 — Implemented Fix (2026-03-31)

The March 31, 2026 implementation made the following changes:

- `TYPE_PRE_NOTIFY` no longer starts a foreground service or runs a second hidden window. The alarm is handled directly in `NotificationAlarmReceiver`, which posts a user-visible "Window scheduled" notification (ongoing, auto-dismissed when `TYPE_WINDOW` fires) and records pre-notify diagnostics.
- Stooq HTTP now uses `StooqExecutionGate`, so Stooq pacing is no longer serialized through the same mutex as on-device LLM inference.
- Background Stooq work now uses `BackgroundStooqExecutionGate`, which serializes `WindowRunService`, `PremarketQuoteWorker`, and `RobotsTxtCheckWorker` behind one FIFO queue.
- `NotificationAlarmReceiver` short-circuits window, premarket, and robots background starts while the local Stooq block is active. Daily window and premarket starts are also guarded against stray weekend execution; `ONE_PER_WEEK` weekend scheduling remains allowed.
- `StooqBlockInterceptor` now treats all Stooq endpoints as block-eligible for `403`, `429`, `503`, and five consecutive timeouts.
- Movers homepage fetches are shared per run through `MarketMoversRepository.getMarketMoversBatch(...)`, so the main window and premarket sample `0` do not fetch increasers and decreasers in separate live homepage calls.
- Premarket sample `0` still keeps the watchlist-plus-movers intraday prefetch, and live overview / indicator-alert range fetches remain enabled.

### 14.6 — Premarket Retry for Transient Network Errors (2026-04-02)

`fetchPremarketQuoteForTicker` in `StooqRepository` previously had no retry logic. Two classes of transient errors were cascading to fail entire premarket batches:

1. **"gzip finished without exhausting source"** — OkHttp's transparent gzip decompression fails when the server sends a truncated response.
2. **`UnknownHostException`** — transient DNS resolution failures when the device has intermittent connectivity.

Both errors would fail on the first ticker (e.g., KGH), and since `isTerminalStooqFailure` only detects `SocketTimeoutException` and `StooqBlockedException`, the batch would continue to subsequent tickers — all of which would also fail with the same network condition — resulting in a total batch failure with 0 successful quotes.

**Original fix:** Added per-ticker retry (3 attempts with exponential backoff starting at 2s) for transient network errors identified by `isTransientNetworkError()`: `UnknownHostException`, `EOFException`, and `IOException` with "gzip" in the message. Terminal errors (`SocketTimeoutException`, `StooqBlockedException`) remain non-retryable.

### 14.7 — Retry Amplification Fix (2026-04-02)

The §14.6 retry logic caused a second Stooq blocking incident. When Stooq starts throttling (truncating responses), the 3x retry per ticker amplified request volume, creating a positive feedback loop:

1. Stooq truncates responses → gzip/EOF errors classified as "transient"
2. Each ticker retried 3 times → 3x request volume
3. More requests → more Stooq stress → more truncated responses → more retries
4. Eventually Stooq blocks with HTTP 403/429/503

Additionally, `UnknownHostException` (DNS failure) was incorrectly classified as transient. DNS failures indicate no internet or DNS blocking — retrying against Stooq is pointless and wasteful.

**Fix applied:**

1. **Reduced retry count:** `PREMARKET_RETRY_COUNT` 3 → 2 (at most 1 retry per ticker).
2. **Reclassified `UnknownHostException` as terminal:** Added to `isTerminalStooqFailure()` alongside `SocketTimeoutException` and `StooqBlockedException`. DNS failures now stop the batch immediately.
3. **Renamed `isTransientNetworkError` → `isRetryableTransientError`:** Only `EOFException` and gzip `IOException` remain retryable. These are genuine server-side truncation that may succeed on one retry.
4. **Added `BatchErrorTracker` inner class:** Tracks consecutive transient errors across tickers within a batch. After `CONSECUTIVE_TRANSIENT_THRESHOLD` (2) consecutive tickers fail with retryable transient errors, the batch stops — this pattern indicates Stooq throttling, not random glitches. The counter resets on any successful ticker fetch.
5. **Applied to all three batch methods:** `getData()`, `getIntradayData()`, and `getPremarketQuotes()` all use `BatchErrorTracker` for consistent protection. Previously only `getPremarketQuotes` had the per-ticker retry; now all batch operations have the consecutive-failure circuit breaker.

**Key insight:** gzip/EOF errors from Stooq bypass `StooqBlockInterceptor` entirely — they occur during response body parsing (Retrofit layer), after the interceptor has returned the `Response` object. So the interceptor's 5-consecutive-timeout → 24h block mechanism doesn't catch them. The `BatchErrorTracker` fills this gap at the repository layer.

### 14.8 — Blocked-Request Pacing Bypass Fix (2026-04-03)

`StooqBlockInterceptor.interceptSerialized()` had a pacing bypass on the blocked-request path. When `blocker.isBlocked()` returned `true`, the code threw `StooqBlockedException` immediately — before calling `enforceMinGap()` or `reserveNextGap()`. This caused two problems:

1. **Zero pacing during blocks:** Gate diagnostics showed `wait=0ms hold=1ms` for all blocked requests instead of the expected 3-5s. Background workers that checked Stooq during a block period would churn through the gate mutex instantly.
2. **No gap reservation across block boundaries:** After a 24h block expired, `nextRequestAtMillis` was stale (set 24h ago), so the first real request after unblock had no enforced gap — it fired immediately, potentially causing another block cycle.

**Root cause:** Commit `69ca06c` split `enforceMinGap` into separate enforce + reserve steps and introduced a `requestAttempted` guard in the `finally` block. The blocked path set `requestAttempted = false` and exited before the `try` block, so neither `enforceMinGap()` nor `reserveNextGap()` ever ran for blocked requests.

**Fix applied:**

1. **Moved `enforceMinGap()` before the block check:** All requests — blocked or not — now sleep for the configured 3-5s gap before proceeding. This ensures gate diagnostics show realistic `hold` times.
2. **Added `reserveNextGap()` on the blocked path:** Before throwing `StooqBlockedException`, the interceptor now stamps `nextRequestAtMillis` so subsequent requests (blocked or real) will also enforce the gap.
3. **Removed the `requestAttempted` guard from `finally`:** The `finally` block's `reserveNextGap()` call is now unconditional, so gap reservation always happens after real HTTP requests regardless of success or failure.

**Result:** Gate diagnostics now show `hold=3000-5000ms` on all requests including blocked ones. After a block expires, the first real request still enforces the full 3-5s gap from the last gap reservation.

### 14.9 — OkHttp Connection-Retry Amplification Fix (2026-04-17)

Despite all the previous fixes, the app kept tripping the 24h Stooq block. Diagnostics captured on April 17, 2026 showed:

- `watchlist_live_fetch=[KGH#1:07:37:19.728-07:43:36.860 wait=0ms]` — a single app-level attempt for one ticker took **6 minutes 17 seconds**.
- `stooq_background wait=850178ms hold=274356ms` — a `robots.txt` worker held the background gate for **14 min of queue wait + 4.5 min of execution**, without any corresponding HTTP traffic visible in the pacing log for most of that window.
- `stooq_http … hold=123476ms` — a single interceptor pass spent 123s, right at one `connectTimeout=120s` + overhead.
- Request pacing in `Stooq request pacing (recent)` showed consistent 3-5s gaps — pacing itself was not violated.

**Root cause — OkHttp's default `retryOnConnectionFailure=true`:** `stooq.com` resolves to multiple A records. When connection failures occur (including `SocketTimeoutException` during connect), OkHttp silently walks the remaining routes, re-entering the interceptor chain for each attempt. A single app-level call therefore fans out to 2-3 HTTP attempts — each one consuming a full 120s `connectTimeout`, each one calling `enforceMinGap()` and `recordStooqRequest`, **and each one incrementing `consecutiveTimeouts` in `StooqBlockInterceptor`**. One user-visible `getSeries()` could push the counter from 2 → 5 in a single call, tripping the 24h block in a fraction of the expected user-visible calls and pinning the background gate for 6-14 minutes in the process.

This amplification bypassed every earlier safeguard (`BatchErrorTracker`, `fetchLiveSeriesWithRetries`, `isTerminalStooqFailure`) because they all operate on app-level results; OkHttp's silent route retries occur beneath them.

**Fix applied:**

1. **`StooqModule.provideOkHttpClient` now calls `.retryOnConnectionFailure(false)`.** Each app-level Stooq call now maps to exactly one HTTP attempt. Controlled retries still exist higher up — `NotificationWindowRunner.fetchLiveSeriesWithRetries`, `StooqRepository.getPremarketQuotes`, and the `BatchErrorTracker` circuit breaker — and they run with proper pacing, backoff, and terminal-failure detection.
2. **Expanded `NotificationWindowRunner.isTerminalStooqFailure`** to include `UnknownHostException` and `ConnectException`. This matches the repository-layer version in `StooqRepository` and ensures a DNS/connect failure on the first ticker immediately stops the batch instead of retrying through the remaining tickers.
3. **Added amplification canary in `StooqBlockInterceptor`:** `warnOnAmplifiedHold()` emits `Log.w` when a single interceptor pass exceeds 300s (1.25 × max single-attempt wall-clock of `connectTimeout + readTimeout = 240s`). Any future regression that re-introduces OkHttp retries will surface in logcat.
4. **New test `StooqOkHttpClientConfigTest`** asserts `retryOnConnectionFailure == false`, the 120s timeouts are preserved, and `StooqBlockInterceptor` is first in the chain.
5. **New interceptor test `incrementsTimeoutStreakExactlyOncePerChainProceedInvocation`** guards against the interceptor itself growing internal retry logic — `chain.proceed()` must be invoked exactly once per `intercept()` call.

**Key insight — where AGENTS.md's "DO NOT REPEAT" list applies and doesn't:** The earlier prohibitions on modifying `StooqModule`, `NotificationWindowRunner`, and `PremarketQuoteRunner` were scoped to the `wait=0ms hold=1ms` (blocked-path) issue diagnosed in §14.8. This incident presents differently (`wait=X hold=120s+`) and the fix belongs at the `OkHttpClient` configuration layer — precisely where `StooqModule` lives. Lowering `connectTimeout`, shortening the 24h block, or resetting the timeout streak remain forbidden and did not need to change.

**Result:** Each app-level Stooq call is now bounded to a single HTTP attempt (≤240s wall clock). The `consecutiveTimeouts` counter increments at most once per user-visible call. DNS/connect failures on the first ticker stop batches immediately instead of burning through the remaining tickers.

---

## 15 — UI Components & Design System

### 15.1 — Design Tokens

- **Theme:** Dark-mode-first (with light mode support)
- **Color Palette:** Material3 dynamic colors with signal-specific overrides:
  - Strong Buy: Deep Green
  - Buy: Green
  - Neutral: Gray
  - Sell: Amber
  - Strong Sell: Red
- **Typography:** Material3 defaults with responsive sizing

### 15.2 — Reusable Components

| Component | File | Purpose |
|-----------|------|---------|
| `SignalChip` | `SignalChip.kt` | Colored tier badge (Strong Buy → Strong Sell) with optional info icon |
| `SignalScoreRow` | `SignalScoreRow.kt` | Composite: SignalChip + AI state indicator + score + confidence |
| `SignalBadge` | `SignalBadge.kt` | Alternative signal display variant |
| `InfoIconButton` | `InfoIconButton.kt` | 16dp info icon that opens InfoDialog on click |
| `InfoDialog` | `InfoDialog.kt` | Scrollable Material3 AlertDialog with HTML content |
| `MetricExplanations` | `MetricExplanations.kt` | HTML-formatted explanations for 16+ metrics and tiers |
| `ConfidenceExplanationDialog` | `ConfidenceExplanationDialog.kt` | Confidence metric breakdown dialog |
| `ChartFrame` | `ChartFrame.kt` | Canvas chart wrapper with time-range tabs |
| `StockCard` | `StockCard.kt` | Styled card container with dark overlay |
| `TagChip` | `TagChip.kt` | User-defined tag chips |
| `CompanyExchangeText` | `CompanyExchangeText.kt` | Formatted company + exchange name |
| `HtmlText` | `HtmlText.kt` | HTML-to-Compose text renderer |

### 15.3 — AI Generation State Indicators

| State | Visual |
|-------|--------|
| IDLE | No indicator |
| QUEUED | Pulsing dot (animated alpha) |
| GENERATING | CircularProgressIndicator (spinner) |
| COMPLETE | No indicator (score displayed) |
| ERROR | No indicator (falls back to rule-based) |

---

## 16 — Test Coverage

### 16.1 — Test Suite (84 files, 744 unit tests, 0 failures, 2026-12-18)

| Area | Test Files | Coverage |
|------|-----------|----------|
| **Domain/Signal** | `IndicatorCalculatorTest`, `IndicatorCalculatorParameterizedTest`, `IndicatorConfigTest`, `SignalEngineTest`, `IndicatorAlertEvaluatorTest`, `IndicatorAlertIntegrationTest`, `TestDataBuilders` | Indicator math, scoring, alert evaluation |
| **AI Scoring** | `AiSignalScorerTest`, `AiSignalScorerNanoTimeTest`, `AiScoreReasonJsonTest` | Prompt building, response parsing, caching |
| **Parsers** | `CmpParserTest`, `MarketMoversHtmlParserTest`, `PremarketQuoteParserTest`, `StockOverviewParserTest`, `StockOverviewParserTimezoneTest` | HTML/CSV/JS parsing correctness |
| **Network** | `StooqApiTest`, `StooqApiLiveTest`, `StooqBlockInterceptorTest`, `StooqBlockInterceptorIntegrationTest`, `StooqRequestBlockerTest`, `StooqRepositoryTest`, `StooqRepositoryLiveTest`, `StooqPremarketLiveTest`, `TestRateLimiter` | API calls, blocking, throttling |
| **Notifications** | `BackgroundStooqRunPolicyTest`, `NotificationAlarmSchedulerTest`, `NotificationBootstrapWorkerUnitTest`, `NotificationDiagnosticsRepositoryLogTest`, `NotificationIntentFactoryTest`, `NotificationPublisherTest`, `NotificationQueueProcessorTest`, `NotificationWindowWorkerTest`, `NotificationWindowRunnerTest`, `PremarketQuoteRunnerTest`, `PremarketQuoteWorkerTest`, `PremarketWindowUtilsTest`, `RobotsTxtCheckRunnerTest`, `RobotsTxtCheckWorkerTest`, `RobotsTxtCheckWorkerUnitTest`, `RobotsTxtCheckWorkerLiveTest` | Scheduling, queue processing, publishing, skip-paths, premarket |
| **Data/Repository** | `SignalsRepositoryTest`, `MarketMoversRepositoryTest`, `SignalEventDaoTest`, `IntradayDataCacheDaoTest`, `StockNewsJsonTest`, `StockRepositoryTest`, `WatchlistRepositoryTest`, `SearchHistoryRepositoryTest`, `SignalEventsRepositoryTest`, `NotesRepositoryTest`, `NotificationStateRepositoryTest`, `StockOverviewCacheRepositoryTest`, `IntradayDataCacheRepositoryTest`, `MarketMoversCacheRepositoryTest`, `StockDetailCacheRepositoryTest` | Signal persistence, cooldown, caching, all repository delegates |
| **Compliance** | `RobotsTxtCheckWorkerTest`, `RobotsTxtCheckWorkerUnitTest`, `RobotsTxtCheckWorkerLiveTest`, `StooqBlockReporterTest` | robots.txt validation, block notifications |
| **AI model** | `LocalModelServiceTest` | Pinned download (resume, size and SHA-256 checks), GPU/CPU choice, prompt cutting |
| **Integration** | `DataAccumulationIntegrationTest` | End-to-end intraday accumulation |
| **UI** | `SearchFormattingTest` | Price/percent formatting |
| **Export** | `IntradayDataExporterTest` | CSV export |
| **Core** | `ExternalExecutionGateTest`, `StooqExecutionGateTest`, `BackgroundStooqExecutionGateTest` | Mutex serialization, gate metrics |
| **Settings** | `SettingsRepositoryTest`, `SettingsJsonTest` | Settings persistence, JSON codec |
| **JSON Models** | `PriceCandleJsonTest` | Price candle JSON roundtrip |
| **Util** | `HtmlUtilsTest` | HTML stripping |

### 16.2 — Instrumented Tests (18 files)

| Area | Test Files |
|------|-----------|
| **Notifications** | `NotificationBootReceiverTest`, `NotificationBootstrapWorkerTest`, `NotificationPublisherInstrumentedTest`, `NotificationReconcileWorkerTest`, `NotificationSchedulerTest`, `NotificationAlarmReceiverTest`, `NotificationActionReceiverTest` |
| **Database** | `SignalEventMigrationTest` |
| **AI** | `AiScoreReasonJsonInstrumentedTest` |
| **Settings** | `SettingsFlowIsolationIntegrationTest` |
| **Domain** | `IndicatorAlertJsonTest` |
| **UI** | `UiScreenCoverageTest`, `DeepLinkNavigationTest` |
| **AI model** | `LocalModelServiceLiveTest` (needs the model on the device) |

### 16.3 — Testing Patterns

- **Unit tests:** JUnit + Mockk (mock repositories, DAOs); 744 tests, 0 failures, 12 skipped (2026-12-18)
- **Robolectric:** For tests needing Android context (Room, DataStore, BroadcastReceiver)
- **Instrumented (androidTest):** Real Hilt component tree via `StockSignalApplication (@HiltAndroidApp)`; 17 test files, 74 tests, covering every navigable screen and Android-bound feature (2 skipped without the model on the device)
- **Live tests:** Marked with `@Ignore` or `@Tag("live")` — hit real Stooq API
- **Test data builders:** `TestDataBuilders.kt` provides PriceCandle generators
- **Parameterized tests:** `IndicatorCalculatorParameterizedTest` covers edge cases
- **Object mocking:** `mockkObject(PremarketWindowUtils)` used for static-like object mocks
- **Flow factory pattern:** Repositories with flow property initializers use factory helpers to recreate DAO+repo pairs per test to avoid `MockKException`

---

## 17 — Changes from Initial Design

| Area | Initial Design | Current Implementation |
|------|---------------|----------------------|
| **Background Scheduling** | WorkManager for periodic background fetches | **AlarmManager + `WindowRunService` + WorkManager workers**, with receiver-side cache-only pre-notify bookkeeping and a dedicated background Stooq FIFO |
| **AI Scoring** | Not in initial spec | **On-device model, the user's choice of Gemma 4 E2B, Bonsai 2 4B or Bonsai 2 2B** (recommended per phone, speed-tested on GPU and CPU; thinking setting, off by default) with prompt engineering, 10-min cache, memory-aware prompt sizing |
| **Onboarding** | Permission + disclaimers | **LLM download flow** (about 2.6 GB, Wi-Fi) + holding period selection |
| **Signal Model** | Unspecified algorithm | **7-rule model** (only fired rules count; MACD and Bollinger flipped on daily bars since 2026-12-15) + **likely-range band** and **unusual-move flag** on the detail screen (flag also on watchlist cards); Gemma's AI score shown separately, no longer replacing the badge |
| **Holding Period** | Not in initial spec | **Adaptive indicator windows** (HOURS→YEARS) affecting all technical analysis |
| **Premarket Data** | Not in initial spec | **Premarket quote sampling** (5 samples, 10-min intervals before market open) |
| **Intraday Accumulation** | Not in initial spec | **1-year passive accumulation** of 10-min candles with CSV export |
| **Stooq Rate Limiting** | Not in initial spec | **Serialized Stooq HTTP + background FIFO + local block system** (3-5s gaps, 5-timeout threshold on all Stooq endpoints, 24h blocks, diagnostics) |
| **robots.txt Compliance** | Not in initial spec | **Daily automated check** with notification on policy change |
| **Signal Dismissal** | Not explicitly specified | **Swipe-to-dismiss** with soft-delete flag (dismissed=0/1) + undo Snackbar |
| **Notification Channel** | Grouped by type | Single channel `stock_signal_alerts_v2` with InboxStyle grouping |
| **Immediate Posts** | Listed as core feature | **Disabled** (flag exists, UI shows "coming soon" equivalent) |
| **Info Popups** | Not in initial spec | **16+ HTML-formatted metric explanations** with InfoIconButton composable |
| **Notes** | "Notes / Portfolio" tab | **Simple per-ticker notes** (NoteEntity in Room) |
| **Export** | Not in initial spec | **CSV export** of accumulated intraday data |
| **DI Framework** | Started with Koin | **Migrated to Hilt** (per initial locked decisions in AGENTS.md) |
| **Diagnostics** | Not in initial spec | **100+ diagnostic counters** for notification scheduling, Stooq API, AI generation |

---

## 18 — Not Yet Implemented

Based on comparison with the initial design document:

| Feature | Initial Design Section | Status |
|---------|----------------------|--------|
| **Portfolio tracking** | §3 "Notes / Portfolio" | Notes exist; no portfolio value/P&L tracking |
| **Immediate signal notifications** | §9 "Immediate Signal" | Flag exists (`immediatePostsEnabled`) but disabled; only windowed delivery |
| **Notification grouping by type** | §9 "Android notification bundling" | Single channel; no separate groups for Market Movers vs Watchlist |
| **Per-stock notification override from UI** | §10 "Per-stock override" | `WatchlistItemEntity` has fields but UI for managing all overrides is limited |
| **Notification action: Snooze** | §9 "Action buttons: Snooze" | Snooze exists on watchlist items but not as notification action button |
| **Watchlist grouping by tags/folders** | §4 "Tags/folders" | Tags exist on entities but no grouped view |
| **Market Movers: range tabs** | §5 "Two tabs" | Direction tabs exist (MOST_ACTIVE, INCREASERS, DECREASERS); range is fixed |
| **"Last notified" indicator on cards** | §4 "Small indicator" | `lastNotifiedAt` field exists; not prominently displayed |
| **Digest notifications** | §9 "events grouped into digest" | DIGEST type exists in enum but digest generation not fully implemented |
| **Haptic feedback on toggles** | §12 "Haptic feedback" | Not implemented |
| **Stock detail: "Follow" button** | §7 "follow button" | Placeholder exists (TODO in StockDetailScreen.kt) |

---

## 19 — Class Reference by Layer

### 19.1 — Notification Layer (`notifications/`)

| Class | Type | Role |
|-------|------|------|
| `NotificationScheduler` | @Singleton | Orchestrates AlarmManager alarm scheduling based on settings |
| `NotificationAlarmIntentFactory` | Object | Creates PendingIntents for alarm types (window, pre-notify, robots, premarket) |
| `NotificationAlarmReceiver` | BroadcastReceiver | Routes alarm intents, posts pre-notify notifications (auto-dismissed on window run), and skips blocked/weekend background starts |
| `WindowRunService` | Service (foreground) | Runs main signal evaluation window with duplicate protection |
| `NotificationWindowRunner` | @Singleton | **Core engine** — evaluates watchlist + market movers, collects candidates |
| `NotificationWindowWorker` | HiltWorker | WorkManager wrapper for WindowRunner (legacy, `allowAiGeneration=false`) |
| `NotificationQueueProcessor` | @Singleton | Event queuing, quiet hours filtering, rate limiting, cap enforcement |
| `NotificationPublisher` | @Singleton | Renders and posts Android system notifications |
| `NotificationIntentFactory` | Object | Creates content/dismiss/add-to-watchlist intents for notifications |
| `NotificationActionReceiver` | BroadcastReceiver | Handles dismiss + add-to-watchlist user actions |
| `NotificationBootReceiver` | BroadcastReceiver | Reschedules alarms on device boot |
| `NotificationBootstrapWorker` | HiltWorker | App startup: reconcile state + schedule alarms |
| `NotificationReconcileWorker` | HiltWorker | Periodic state cleanup + alarm re-establishment |
| `NotificationTestSender` | @Singleton | Dev: send test notification manually |
| `PremarketQuoteRunner` | @Singleton | Fetches premarket bid/ask data (5 samples) |
| `PremarketQuoteWorker` | HiltWorker | WorkManager wrapper for premarket quotes |
| `PremarketWindowUtils` | Object | Market hours + premarket window calculations |
| `RobotsTxtCheckRunner` | @Singleton | Daily Stooq robots.txt compliance verification |
| `RobotsTxtCheckWorker` | HiltWorker | WorkManager wrapper for robots.txt check |
| `BackgroundStooqExecutionGate` | @Singleton | FIFO gate serializing background Stooq-capable work |
| `BackgroundStooqRunPolicy` | @Singleton | Central blocked/weekend skip policy for background Stooq runs |
| `NotificationDiagnosticsRepository` | @Singleton | 100+ diagnostic counters in DataStore |
| `DiagnosticsDataStore` | DataStore config | DataStore setup for diagnostics preferences |
| `ExecutionGateDiagnosticsRecorderImpl` | @Singleton | Records mutex wait/hold times |
| `ExecutionGateDiagnosticsModule` | Hilt Module | Binds diagnostics recorder interface |

### 19.2 — Domain Layer (`domain/`)

| Class | Type | Role |
|-------|------|------|
| `SignalEngine` | Object | Orchestrates rule-based scoring + confidence calculation |
| `RuleBasedSignalModel` | (in SignalModels.kt) | 7-metric composite scoring model |
| `IndicatorCalculator` | Object | Technical analysis: RSI, MACD, SMA, Bollinger, ATR, Z-scores |
| `IndicatorConfig` | Data class | Adaptive indicator windows per HoldingPeriod |
| `IndicatorAlertEvaluator` | Object | Monitors 8 metrics for threshold crossovers |
| `RangeBandCalculator` | Object (RangeBand.kt) | Likely-range band (shared GARCH, EWMA fallback) and unusual-move flag from daily closes |
| `ScoringBars` | Object | Which bars the score uses: intraday for Hours/Days, the daily window for Weeks/Months/Years |
| `IntradayDataExporter` | @Singleton | CSV export of accumulated 10-min candles |

### 19.3 — Data Layer (`data/`)

| Class | Package | Role |
|-------|---------|------|
| `SignalsRepository` | repository | Signal computation, AI integration, cooldown, event management |
| `StockRepository` | repository | Data fetch, caching, intraday accumulation, premarket candles |
| `SearchRepository` | repository | Search delegation + history tracking |
| `AiSignalScorer` | ai | LLM prompt building, caching, response parsing |
| `SettingsRepository` | settings | DataStore preferences for all user settings |
| `LocalModelService` | translation (package name kept) | On-device model lifecycle: pinned download with resume, size and SHA-256 check, GPU/CPU start, generation |
| `LocalModelSpec` | translation | The three models the app offers (Gemma 4 E2B, Bonsai 2 4B, Bonsai 2 2B): file, URL, size, SHA-256, token limit, YNNPACK, measured figures |
| `AiModelAdvisor` | translation | Which model to recommend for this phone right now: tiers by memory and GPU, stepped down by free memory |
| `AiModelsState` / `AiModelCard` | ui.settings | Settings' AI model card: the models with their notes, the recommendation, the speed test |
| `LiteRtLlmRuntime` | translation | LiteRT-LM runtime wrapper (our build in `:litertlm`; thinking switch, answer budget, YNNPACK, speed-test benchmark) |
| `StooqApi` | stooq/network | Retrofit interface for all Stooq endpoints |
| `StooqRepository` | stooq/repository | Daily + intraday data fetching with CSV parsing |
| `StooqSearchRepository` | stooq/repository | Search with campaign ID caching |
| `MarketMoversRepository` | stooq/repository | Market movers HTML parsing + caching |
| `StooqBlockInterceptor` | stooq/network | Request gap enforcement, timeout tracking, blocking |
| `StooqRequestBlocker` | stooq/network | Block state management (24h blocks) |
| `StooqBlockReporter` | stooq/network | Block notifications + diagnostics |
| `CmpParser` | stooq/parser | Search result JS parsing |
| `CmpCampaignParser` | stooq/parser | Campaign ID extraction from homepage |
| `StockOverviewParser` | stooq/parser | Fundamentals + news HTML parsing (Jsoup) |
| `MarketMoversHtmlParser` | stooq/parser | Market movers table parsing |
| `PremarketQuoteParser` | stooq/parser | Bid/ask HTML parsing |

### 19.4 — Local Repositories (`data/local/repository/`)

| Class | Entity | Role |
|-------|--------|------|
| `WatchlistRepository` | WatchlistItemEntity | Watchlist CRUD + Flow observation |
| `SignalEventsRepository` | GlobalSignalEventEntity | Signal event CRUD + dismissed filtering |
| `IntradayDataCacheRepository` | IntradayDataCacheEntity | 1-year candle accumulation |
| `StockDetailCacheRepository` | StockDetailCacheEntity | Chart data cache |
| `StockOverviewCacheRepository` | StockOverviewCacheEntity | Fundamentals cache |
| `MarketMoversCacheRepository` | MarketMoversCacheEntity | Market movers cache |
| `NotificationStateRepository` | NotificationStateEntity | Notification delivery state |
| `NotesRepository` | NoteEntity | User notes CRUD |
| `SearchHistoryRepository` | SearchHistoryEntity | Search history tracking |

### 19.5 — UI Layer (`ui/`)

| ViewModel | Screen | Key Dependencies |
|-----------|--------|-----------------|
| `StockDetailViewModel` | StockDetailScreen | StockRepository, SignalsRepository, WatchlistRepository, SettingsRepository, IntradayDataExporter |
| `WatchlistViewModel` | WatchlistScreen | WatchlistRepository, StockRepository, SignalsRepository, SettingsRepository, DiagnosticsRepository, StooqRequestBlocker |
| `MarketMoversViewModel` | MarketMoversScreen | MarketMoversRepository, WatchlistRepository, StockRepository, StooqRepository |
| `SignalsFeedViewModel` | SignalsFeedScreen | SignalsRepository |
| `SettingsViewModel` | SettingsScreen | SettingsRepository, NotificationTestSender, NotificationScheduler, DiagnosticsRepository, StooqRequestBlocker, LocalModelService |
| `OnboardingViewModel` | OnboardingRoute | SettingsRepository, LocalModelService |
| `NotesViewModel` | NotesScreen | NotesRepository |
| `AppStateViewModel` | StockSignalApp | SettingsRepository (onboardingCompleted flag) |

### 19.6 — Core (`core/`)

| Class | Role |
|-------|------|
| `StooqExecutionGate` | Singleton mutex serializing Stooq HTTP |
| `ExternalExecutionGate` | Singleton mutex serializing on-device LLM inference |
| `ExecutionGateDiagnosticsRecorder` | Interface for recording wait/hold metrics |

### 19.7 — Util (`util/`)

| Class | Role |
|-------|------|
| `DebugConfig` | `ENABLE_DEV_MODE` flag |
| `ExactAlarmPermission` | Android 12+ exact alarm permission helper |
| `HtmlUtils` | HTML entity decoding + tag stripping |

### 19.8 — AndroidManifest Declarations

| Component | Type | Purpose |
|-----------|------|---------|
| `MainActivity` | Activity | Single entry point; handles deep links (`stocksignal://stock/*`) |
| `NotificationActionReceiver` | Receiver | Dismiss + add-to-watchlist actions |
| `NotificationAlarmReceiver` | Receiver | Routes alarm intents, pre-notify notifications, blocked/weekend skips |
| `NotificationBootReceiver` | Receiver | Boot recovery (`BOOT_COMPLETED`) |
| `WindowRunService` | Service (foreground, dataSync) | Main signal evaluation window |

**Permissions:**
`INTERNET`, `ACCESS_NETWORK_STATE`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`, `SCHEDULE_EXACT_ALARM`, `VIBRATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`
