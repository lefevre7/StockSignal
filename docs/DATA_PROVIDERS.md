# Data providers, paper trading and on-device AI (plan, decided 2026-12-16)

Status: **plan**. The owner's answers to the provider questions (2026-12-15/16) are recorded here; nothing below
is built yet except `tools/provider_key_test.py` and the Gemma 4 E2B swap (§10, built 2026-12-16). `docs/CURRENT_DESIGN.md` and the README describe the app as it is
today (Stooq) and change phase by phase as the code lands. Evidence for the prediction side is in
`docs/SIGNAL_EVIDENCE.md`. Facts were checked on the dates given; provider terms and free plans change.

## 1. Roles

| Provider | Account | Used for |
|---|---|---|
| **Alpaca** | Paper-only account (email signup), paper keys | Daily and 10-minute bars, snapshots (latest price, day change), the asset list (search), market calendar and clock, movers and most-active lists (if a free key gets them), news (second source), corporate actions, paper trading and the autopilot |
| **Finnhub** | Free key (60 calls a minute, US stocks, personal use) | Quote (price check and backup), company profile and ratios (Overview), earnings calendar and surprises, monthly analyst rating counts, insider trades and the monthly insider score, company news (first source), live search results, market holidays (backup) |
| **Stooq** | none | Off by default; a switch turns it back on as a last-resort backup for **US** prices. Never requests Warsaw or other non-US symbols (answer 71B). Separately, each user may download Stooq's US daily file themselves and import it (section 8) |
| **SEC fails-to-deliver files** | none (public, free to reuse) | Last-resort closing prices when neither a live provider nor an imported Stooq file has a stock (answer 96) |

Both live providers run side by side (answer 26); Stooq stays off unless the user turns it on (3B).

## 2. Who supplies what

| Need | First | Then | Notes |
|---|---|---|---|
| Daily bars (6M/1Y/5Y charts, band, scoring) | Alpaca | Imported Stooq file → SEC closes → cached bars with a "stale" banner | No alerts from stale data (7A) |
| 10-minute bars (1D/5D/1M) | Alpaca | Cached bars, "stale" banner | Finnhub's free plan has no candles |
| Latest price and day change | Alpaca snapshot and Finnhub quote, both asked | — | Show whichever is more current (69A) |
| Pre-market | Alpaca bars (pre-market included) | — | The Stooq bid/ask scraper and its five samples retire (11A) |
| Search | Alpaca's asset list, fuzzy search on name and ticker | Finnhub live results merged in | Refreshed weekly; no search before keys are entered (68, 88B) |
| Company numbers | Finnhub profile + ratios | — | Today's five plus price-to-book, price-to-sales, return on equity, gross and net margins, each with an info pop-up (13A) |
| News | Finnhub company news (1 year) | Alpaca news (since 2026-04-29) | Merged, duplicates removed (10A); English only, so headline translation is removed (50B, 77A) |
| Earnings | Finnhub earnings calendar and surprises | — | Facts on the Overview tab; "Earnings in N days" chip on watchlist cards (34A, 48A); the likely-range band 2.83 times wider for an earnings day: the next-day band and the unusual-move chip on earnings days (102A, lab T4: 43.8% → 79.5% inside the 80% band), and the 1-week and 1-month bands when they contain an earnings day (lab §14 on 2019–26: 1 week 60.6% → 77.9%, 1 month 75.4% → 81.1%; the owner chose the 1-month band too on 2026-12-17; the 3-month band, 83.4%, is left as is); the band's sizes inside the score stay as today. **Score (105A, lab §15 passed):** for 60 trading days after a top-10% earnings (SUE) or revenue surprise, score = ½ × badge + 30 (both surprises: + 50); needs each stock's quarterly EPS and revenue history (Finnhub financials as reported) for the surprise and the release date and time (earnings calendar), and fixed top-10% cutoffs from the lab, since the app can't rank every company's releases |
| Analyst ratings | Finnhub monthly rating counts | — | Shown as a trend, facts only (37A) |
| Insider trades | Finnhub insider trades and monthly score | — | Facts only (41A) |
| Movers | Alpaca movers and most-active lists | 1-month and 1-year movers from the imported Stooq file | Market Movers becomes a US list (today it shows Warsaw stocks) |
| Market calendar | Alpaca calendar (cached daily) | Finnhub holidays | Skip runs on holidays (12A) |

## 3. Request rules

- **Overlapping data (price, news, search, names):** ask both providers at once; use the more current price (69A).
- **When a provider's answer is unusable:** a timeout, rate limit (429), server error, plan refusal (403) or empty
  data means the other provider's answer is used. A bad key (401) turns that provider off and shows a banner (26A).
- **Pacing (27A):** stay under each limit: Alpaca at most 120 of its 200 calls a minute; Finnhub at most 40 of 60 a
  minute and 10 of its 30 a second. Batch symbols where the API allows, pause a provider for 15 minutes after 3
  failures in a row, and respect rate-limit reset headers.
- **Background queue (28A):** keep the FIFO queue under a provider-neutral name; drop the Stooq-only parts (3–5 s
  gaps, 24-hour blocks, daily robots.txt check) except inside the Stooq backup itself.
- **Keys travel only in request headers:** Alpaca `APCA-API-KEY-ID` / `APCA-API-SECRET-KEY`; Finnhub
  `X-Finnhub-Token` (Finnhub also accepts a `token` URL parameter, which the app will not use).

## 4. Keys, accounts and terms

- **Alpaca account (14A):** paper-only. Retail keys can't be limited to read-only, so only paper keys belong on a
  phone. Going live later is not a payment: it is an application with Alpaca Securities (Alpaca calls it an account
  on-boarding process), funded with your own money; live keys and the live address are separate from paper ones, and
  the $99/month Algo Trader Plus plan is a data subscription, not a brokerage upgrade (Alpaca docs, read 2026-12-16).
- **Storage (15A, 16A):** keys typed into Settings, encrypted with the Android Keystore, and left out of Android
  backups (re-entered after a restore).
- **No keys yet (17A):** the app runs on cached data and shows a setup card with "Test connection".
- **Who uses the build (18A):** the owner only. Alpaca's terms (personal, non-commercial) ask for 30 days' written
  notice before making a "User Application" available to others; they don't say whether bring-your-own-key or
  open-source use counts. The owner reads it as personal use; one email to Alpaca support would settle it.
- **Alpaca's market-data agreement (2026-10-19)** counts use by AI tools as machine use and bans using its data to
  train, fine-tune, evaluate or distill AI tools; for free data received through an account it applies only once
  Alpaca gives notice. The forecast lab therefore never uses Alpaca data (32A).
- **Finnhub (free):** personal use; no redistribution.

## 5. Data handling

- **Feed (19A):** bars from the whole market (SIP) up to 15 minutes ago, falling back to IEX when refused; snapshots
  from the 15-minute-delayed whole-market feed when allowed, else IEX (IEX handled 4.43% of US stock trading in July
  2026, by IEX's own figure).
- **Times (20A):** bars labelled in New York time at the bar's start; `isFresh()` compares against New York time
  (today it compares against the phone's clock, so New York bars look "from the future" west of New York).
- **Old caches (21):** Stooq's times are not kept: price caches are cleared once (Room v8) and downloaded again; the
  Stooq backup converts its bars to New York bar-start times.
- **History (22A):** up to 1 year of 10-minute bars per watchlist stock, downloaded slowly (closes the TODO in
  `StockRepository.fetchIntradaySeries`).
- **Adjustment (23A):** splits and dividends (`adjustment=all`), like the Stooq data the band and rules were tested on.
- **Symbols (24B, 70A):** "TSLA.US" becomes "TSLA" everywhere by a database migration; every other stored symbol
  (Warsaw "KGH", any ".DE") keeps its exact text and shows "No data source". Plain Warsaw tickers can equal US ones
  (the movers test page's CPA and DNP are also NYSE tickers), so adding a US stock whose ticker matches a stored
  non-US one asks first. Old deep links with ".US" still open.
- **Company-data cache (25B):** stays 10 minutes (docs corrected 2026-12-16).

## 6. Search

Alpaca's asset list (ETFs included; one call with a key, refreshed weekly) is searched offline with fuzzy matching
on name and ticker, and Finnhub's live results are merged in; anything Alpaca can't chart is marked "quote and
company data only". No search until keys are entered (88B). (The SEC ticker file was considered and dropped: it
lists 10,348 companies but misses most ETFs, e.g. QQQ, VOO, IVV, IWM, VTI, SCHD, JEPI, XLE, TLT, ARKK, and writes
class shares with a dash, "BRK-B".)

## 7. Movers

Alpaca's movers and most-active lists (if a free key gets them; the key test checks). Fallback: 1-month and 1-year
US movers computed from the user's imported Stooq file.

## 8. Imported Stooq file and SEC closes (answers 85A, 86, 87, 67, 96)

No price source allows sharing its daily bars publicly for free (research 2026-12-16: SEC fails-to-deliver closes
are the only shareable prices; IEX's own files are shareable with a credit line but not downloadable now; Tiingo
sells a redistribution licence from $250 a month; the rest forbid it). So each user brings their own file:
1. Settings → "Import Stooq US daily data": the button opens Stooq's download page in the browser. The app can't
   download the file itself (Stooq requires a browser check, which the app must not bypass).
2. The user downloads the US daily zip (about 630 MB).
3. The first time, the user picks their download folder once; the app keeps that folder permission and finds each
   new zip itself.
4. The import keeps 5 years of daily bars for watchlist stocks and builds 1-month and 1-year US movers; the user's
   file is not deleted.
5. A monthly reminder (skipped if a newer file was already imported) offers "Download" and "Import".

SEC fails-to-deliver files give the previous day's close only for stocks with unsettled trades that day, posted twice
a month and 2–5 weeks late; they are the last fallback, and for users who don't import a Stooq file. The SEC asks
automated downloads to identify themselves with a contact email, so each user types their own email in Settings, used
only in the User-Agent of SEC requests (answer 97A); without one, the app makes no SEC requests.

## 9. Paper trading and the autopilot

- **Modes (82):** Off / manual paper trading / automatic paper trading.
- **Manual (59A):** Buy/Sell buttons on the stock detail screen and a portfolio screen (account value, cash,
  positions with gain or loss, open and past orders).
- **Order types (60C):** everything Alpaca offers for stocks: market, limit, stop, stop-limit and trailing stop;
  simple, bracket, OCO and OTO; good for the day, good till cancelled, on the open, on the close, immediate-or-cancel
  and fill-or-kill (Alpaca's Trading API spec, read 2026-12-16).
- **Confirming (61A):** a confirm sheet for every manual order, saying "PAPER — no real money" on paper and "REAL
  money" on a live account.
- **Autopilot (62C, 78B, 92A → 108B, 79, 80B, 93C):** for the whole watchlist; starts in cash, **buys on the Buy of
  Gemma's AI Score** (which reads the headlines, so it includes news sentiment) and **sells only on the badge's Sell**
  (the one that needs 3 of the 7 rules to agree), the owner's answer 108B of 2026-12-18 after the lab's §16 found the AI's
  Sells did not help (its 33 Sells were followed by better-than-average returns, +5.64% over 63 days [−8.32, +19.31])
  while the badge's 3-of-7 Sell was level with holding on 598 fresh stocks; equal shares by default
  (account value ÷ watchlist size) or a fixed dollar amount the user picks; trades at every notification window with
  market orders; windows may run longer than 10 minutes so every stock gets scored (Gemma 4 E2B: about 50 seconds a
  stock with thinking on, 20 with it off, on the owner's phone; estimates from measured speeds).
- **Real money (63B, 81B):** room for a live switch later; the autopilot on a live account needs its own switch and a
  "REAL money" warning.
- **Fills (64A):** a notification when an order fills.
- **Evidence:** following the rule badge the same way (start in cash, buy on Buy, sell on Sell, one day late) trailed
  holding by 1.75% a year on US stocks (forecast lab scorecard, 2026-12-15); with the earnings-surprise part (§15) by
  0.99%. Gemma's AI Score from the lean prompt ranked the next three months better than the badge (§16: +0.095
  [+0.043, +0.152]); its Buys beat the average stock by +0.42% per 63 days [−1.59, +2.40].
- **TODO (owner, 2026-12-18): in about 6 to 12 months (mid to late 2027),** update the on-device AI model and re-run
  the lab's §16 test (`scripts/predict16.py`) to see whether its Sells now help; if they do, let the autopilot sell on
  them too. A frontier model (Claude Opus 5.5) tested the same way did no better and its Sells didn't help either (lab
  §17, 2026-12-18); it recognized most hidden companies, so a clean test needs data from after its training.
- **TODO, after P2 (answer 109A):** a forward test: each trading day Gemma and a frontier model score a fixed list of
  about 100–200 stocks with news; scores are saved and checked once their 3 months pass (lab §16–§17 measures).
- **Testing:** the order code is tested against a fake server; Claude never places paper or real orders.

## 10. On-device AI: Gemma 4 E2B (answers 45, 74A, 77A, 83C → 104C, 84, 98, 99) — built 2026-12-16

**Since 2026-12-28 (answers 50A–65A):** Gemma 4 E2B is one of three models the user can choose (with Prism ML's
Bonsai 2 4B and 2B), the app recommends one for the phone and picks GPU or CPU by a speed test, and it runs on our own
LiteRT-LM build (`litertlm/`). AGENTS.md "AI model choice (2026-12-28)" and `docs/CURRENT_DESIGN.md` §7 have the
details; this section stays as the record of the Gemma swap.

- **Model:** `gemma-4-E2B-it.litertlm`, 2,588,147,712 bytes, Apache-2.0, from Hugging Face
  `litert-community/gemma-4-E2B-it-litert-lm` pinned at `b3ca0d2f`, SHA-256 `181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c`
  (the same pin as ListenAndLearn). Replaces Gemma 3 1B (584 MB). GitHub can't host it: Git LFS rejects files over
  2 GB on Free and Pro plans.
- **Runtime:** LiteRT-LM 0.9.0-alpha01 → 0.16.1, the newest release built with Kotlin 2.2 (0.17 and later need
  Kotlin 2.4 metadata, a bigger toolchain upgrade); 0.16.1 ran Gemma 4 E2B on the Mac. GPU when the phone has
  OpenCL, CPU otherwise or after a GPU start crashed. Not yet run on a phone or the emulator (74A, below).
- **Speed (owner's Galaxy S21 FE, GPU, gemma-lab test 2026-12-14):** 409.8 tokens a second reading, 19.5 writing,
  1,860 MB peak.
- **Limits:** 4,096 tokens for prompt plus answer (LiteRT-LM `maxNumTokens` is the sum of both). Measured 2026-12-16
  on a 4 GB emulator copy (CPU): today's prompt is 4,270 characters (room: 6,336 with thinking off, 4,492 with it on);
  one AI score 12.9 s without thinking, 77.5 s with it (one cut-off answer and a retry); the app peaked at 3,016 MB
  and Android closed 47 background processes to make room (details in AGENTS.md).
- **Thinking:** a setting ("Think before scoring"), off by default since 2026-12-17 (104C; 83C had it on). Thinking
  counts toward the answer, so the answer
  gets 1,536 tokens with thinking and 512 without; the prompt is cut to fit the rest of the 4,096.
- **Prompt (45A):** all or most of what the app knows about the stock: prices, indicators, the rule score, company
  numbers, earnings, analyst trend, insider trades and headlines. Comes with the Finnhub data (P2); until then the
  prompt holds what the Stooq app has. The lab's prompt bench (103, 2026-12-17) found today's prompt makes Gemma copy
  the rule score and confidence (60 of 60 stock-days); a version without them that spells out what the numbers mean
  and sends 10 bars and 5 headlines ("lean", 1,421 tokens instead of 1,945) stopped the copying and kept 50 of 60 in
  Hold. The app uses it since 2026-12-17 (106A). The lab's §16 (107A) found its AI score ranks the next three months
  better than the badge (+0.095 [+0.043, +0.152]) but not clearly above zero on its own (+0.034 [−0.003, +0.079]).
- **Phones that can't run it (84):** "AI score unavailable on this phone" for now; a cloud option comes later (owner
  reminder in AGENTS.md).
- **Translation (50B, 77A):** done: headline translation, its prompts, the translated-title fields and the "Offline
  translation model" switch are removed; the model download and runtime stay for the AI score, renamed "AI model"
  (`LocalModelService`).
- **Download checks and "Runs on" (answers 98 A and B, 99A; built 2026-12-16):** free space is checked before the
  download (too little stops it), and off Wi-Fi the app asks first ("Download anyway"); Settings shows "Runs on: GPU"
  or "Runs on: CPU (slower)". The old Gemma 3 1B asset-pack folder stays in the repo (100B).

## 11. Screens and wording

- Settings gains a "Data sources" screen (keys, test connection, each provider's status and last error, clear cached
  data) and keeps everything it has today (47A).
- Disclaimers name the providers, say "IEX real-time / 15-minute-delayed whole market", state the personal-use terms
  and keep the lab's "following the ratings did not beat holding" note (49A).
- Diagnostics become provider-neutral (calls, refusals, rate limits, provider switches); Stooq counters stay inside the
  Stooq backup (51A).

## 12. Engineering

- New `data/marketdata/` package: one interface per data type, a router, Alpaca and Finnhub adapters; the shared
  `Result` and models move out of `data.stooq` (52A). JSON with `org.json`, no new library (53A).
- Tests: fake-server tests per provider and for the router; every new or changed line covered (the project-wide 100%
  gate already fails at 75.1%); live tests skip without keys (54A).
- Phases, each committed only when the owner says (55A): P0 key test and docs; P1 data layer, Alpaca and key storage;
  P2 Finnhub; P3 Stooq off, the import, symbol migration and cache reset; P4 any signal that passes the lab. The Gemma
  4 E2B swap and paper trading slot in as their own steps. One version bump at the end (58B).

## 13. Open until the key test runs

`python3 -I tools/provider_key_test.py > key_test.txt` (read-only; asks for keys at a hidden prompt) settles:
whether a paper key gets whole-market (SIP) bars and `delayed_sip` snapshots; free access to movers, most-actives,
news, corporate actions and index bars; Finnhub's ratio names and units; how many months of analyst counts and how
far back insider trades, financials and company news go; and whether Finnhub's newer alternative-data endpoints are
free.

## Sources

Finnhub API spec `https://finnhub.io/static/swagger.json` (last modified 2026-11-11; each endpoint marks `freeTier`
and `premium`); Alpaca docs `https://docs.alpaca.markets/us/` and its Trading and Market Data OpenAPI specs (read
2026-12-15/16); Alpaca Terms and Conditions and Master Market Data Services User Agreement (2026-10-19); SEC EDGAR
APIs, webmaster FAQ (content free to reuse) and fails-to-deliver page; IEX market-share article (4.43%, July 2026);
GitHub Docs on Git LFS limits; LiteRT-LM `EngineConfig` docs.
