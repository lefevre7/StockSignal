# Signals beyond price: evidence and the lab plan (2026-12-16)

The owner asked (2026-12-15) to add earnings surprises, analyst estimate changes, value and profitability, news
sentiment and "anything else that might predict better" for buys and sells. This page records what published research
and the owner's forecast lab (`~/AndroidStudioProjects/forecast-lab`; nothing there ships with the app) say, and how a
signal is allowed into the Buy/Sell score. Data sources are in `docs/DATA_PROVIDERS.md`.

## How a signal reaches the score (answers 29A, 30A, 31A, 72A, 73A, 44)

1. **Facts first.** The app shows the data (earnings surprise, analyst trend, ratios, insider trades, headlines)
   without claiming it predicts anything.
2. **Pre-registered test.** Each signal's rule is written down before any return is computed (forecast lab
   `PREREGISTRATION.md` §13), with textbook settings and no tuning, on all eligible US stocks 2011–2026, trading one
   day late (at the next close after the close that produced it), after costs (0.10% / 0.30% / 1.00% a round trip by
   liquidity).
3. **Pass bar.** The yearly edge over holding must have its 95% range above zero after the Holm correction for the
   10 tests run together. Plain words: the 95% range is where the true edge would fall 95 times in 100 if the test
   were repeated on similar data; a range that includes zero can't be told from luck; running 10 tests at once
   raises the chance that one passes by luck (about 18% at the plain 95% bar if none works), and Holm's correction
   holds that to about 2.5%. Results at a 90% bar and for each half (2011–18, 2019–26) are reported too.
4. **Into the score.** A passing signal joins the score as its own part (not one of the 7 rules), weighted 1/3, 2/5
   or 1/2 of the score, chosen on 2011–18 by how much following the badge earns and confirmed once on 2019–26.

Why so strict: in the lab, "row 7" beat holding by 16.8% a year on the 22 familiar stocks and then trailed holding by
7.6% a year on 554 random US stocks; the MACD/Bollinger flips and the faded big move looked +1.5% a year better when
traded at the same close and −0.25% a year one day late; none of 100 textbook price rules survived. Across 49 lab tests
nothing beat simply holding.

## What published research says (numbers read in the papers, 2026-12-15)

| Signal | Finding | Source |
|---|---|---|
| Earnings drift | Days 2–60 after a report (what a one-day-late reader gets): no drift in non-microcap stocks since 2006 (2016–19 coefficient −0.002, significant); in microcaps it faded by 2016–19. Long-short 1973–2013: +0.72% a month before costs, +0.26% after (t 1.60) | Martineau 2022, *Critical Finance Review*; Novy-Marx & Velikov 2016, *RFS* |
| Analyst rating changes | Drift after rating changes not significant in 2003–2010 | Altınkılıç, Hansen & Ye 2016, *JFE* |
| Value | +3.0% a year 1963–2020, but −5.4% a year Jan 2007–Jun 2020 (worst drop −54.8%); +13.2% in 2021, +28.8% in 2022 | Arnott et al. 2021, *FAJ*; Dimensional (French data) |
| Profitability | +2.8% a year 1963–2020, +3.2% 2007–2020; value + profitability +0.77% a month after costs 1963–2013 (t 4.82) | Arnott 2021; Novy-Marx & Velikov 2016 |
| News sentiment | GPT-4 on overnight headlines (Oct 2021–May 2024): +0.34% a day before costs, mostly small stocks and the sell side; nothing after day 2; unprofitable at 0.20% a round trip; Sharpe 6.54 (late 2021) → 1.22 (2024) | Lopez-Lira & Tang, arXiv 2304.07619 v6 (2025) |
| Insider buying | "Opportunistic" insiders +0.82% a month (value-weighted); routine insiders about zero | Cohen, Malloy & Pomorski 2012, *JF* |
| Earnings month | Stocks earned 0.61% a month more in months they reported (1973–2004) | Frazzini & Lamont, NBER w13090 |
| All published signals | After publication, after 2005, after costs: +0.04% a month on average | Chen & Velikov 2023, *JFQA* |

Terms: *before/after costs* = before/after trading costs; *t* = distance from zero in standard errors (about 2 or more
is unlikely to be luck); *microcaps* = the smallest stocks, about 60% of all stocks but about 3% of market value;
*long-short* = buy the best group, sell short the worst; *Sharpe* = return per unit of risk.

## The lab's earlier stock picker, and what "failed" means

On 2026-12-15 the lab tested a monthly picker from SEC company financials: the top 10% by operating cash flow ÷ market
value beat holding by 5.87% a year on the development half and by **4.75% a year on the untouched test half (2,917
companies)**, with a 95% range of −1.64 to +12.07. It didn't lose money; it failed the bar because the range includes
zero. Most of the gain came in 2019–26 (+8.24% a year vs +1.37% in 2011–18), and it once fell 58%. The range was about
±6.9 points, so even a true +4.75% edge would pass a test like this only about 27% of the time. The owner chose to try
more pickers (answer 38).

## What the free data allows

- SEC company financials (lab extract: quarterly EPS for 3,465–5,180 companies a year since 2011) and SEC
  submissions.zip (390,060 earnings releases, 8-K item 2.02, with acceptance times, 9,487 companies, 2004–2026).
- SEC Insider Transactions Data Sets (Forms 3/4/5), 83 quarterly zips 2006Q1–2026Q3.
- FNSPID headlines (Hugging Face, CC BY-NC 4.0): the downloaded file ends 2020-06-11; 3,252,887 rows name a ticker
  (1,649,972 distinct headlines); 98% are stamped at midnight, so the test assumes each was published after the close.
- No free history of analyst estimates exists that we found (Finnhub's estimates are paid: Estimate-1 $75/month).

## Headline scorers (answers 40D, 75A, 95A)

| Scorer | License | Use | Speed on the Mac (1,000 headlines) |
|---|---|---|---|
| Gemma 4 E2B (the phone's model) | Apache-2.0 | Main; a 10% sample (164,760 headlines) | 169.5 ms each |
| FinBERT (ProsusAI) | Weights CC BY-NC-SA 4.0, trained on Financial PhraseBank (CC BY-NC-SA 3.0) | Backup, lab only, all headlines | 2.16 ms each |
| VADER | MIT (built for social-media text) | Word list, all headlines | negligible |

On the 1,000 timing headlines, Gemma and FinBERT agreed on 64.8%. (Loughran–McDonald, free for academic research
only, was measured too and then replaced by VADER.)

## The pre-registered tests (forecast lab `PREREGISTRATION.md` §13)

T1 earnings-surprise drift (60 days, exact release times); T2 revenue surprise; T3 following big moves on earnings
days (the app fades them today); T4 band coverage on earnings days (not a return test); T5 earnings-month premium;
T6 buybacks; T7 low accruals; T8 opportunistic insider buying; T9 analyst upgrade/price-target headlines; T10 news
sentiment (Gemma); T11 stock pickers B–G (value + profitability, quality, Piotroski among cheap stocks, magic formula,
shareholder yield, value + momentum) and their 63 combinations, the best chosen on 2011–18 and tested once on
2019–26. Results go to `results/allatonce/RESULTS.md` in the lab, then here and in the lab's REPORT/TESTS.

## Results (run 2026-12-16 23:20 MST; the lab's `results/allatonce/RESULTS.md`)

**No signal passed, so nothing enters the score** (29A, 72A). How to read the table:
- **Excess a year after costs**: how much more (or less) than holding every eligible stock in equal amounts (holding
  earned +11.60% a year, rebalanced daily). +3.00% means about $300 a year more on $10,000.
- **95% range**: the true yearly edge falls in it 95 times in 100 if the test were repeated on similar data; a range
  that includes zero can't be told from luck.
- **Holm p**: the chance of a result this good by luck, adjusted for running 10 tests at once (one good-looking result
  in 10 tries can be luck). A pass needs a Holm p below 0.025.

| Test | Excess a year after costs | 95% range | 2011–18 | 2019–26 | Holm p |
|---|---|---|---|---|---|
| T1 earnings surprise, top 10%, hold 60 days | +3.19% | [+0.24, +6.48] | +3.46% | +2.91% | 0.140 |
| T2 revenue surprise, top 10%, hold 60 days | +4.11% | [+0.13, +8.67] | +6.48% | +1.73% | 0.216 |
| T3 big up-move on an earnings day, hold 21 days | −0.51% | [−4.86, +5.33] | +1.95% | −3.00% | 1.000 |
| T5 earnings-month premium | −0.40% | [−2.55, +1.96] | +0.17% | −0.97% | 1.000 |
| T6 buybacks, top 10% | +0.50% | [−3.61, +4.66] | +2.87% | −1.89% | 1.000 |
| T7 low accruals | −3.24% | [−12.22, +5.09] | −0.03% | −6.49% | 1.000 |
| T8 opportunistic insider buying, hold 21 days | −4.04% | [−6.35, −1.43] | −1.89% | −6.21% | 1.000 |
| T9 analyst upgrade headlines, hold 21 days | −1.57% | [−3.79, +0.80] | −1.82% | −0.23% | 1.000 |
| T10 news sentiment > 0 (Gemma 4 E2B, 5% sample), hold 5 days | −11.61% | [−16.65, −7.01] | −11.36% | −12.94% | 1.000 |
| T10 with FinBERT (all headlines; report only) | −7.91% | [−9.42, −6.21] | −7.78% | −8.59% | – |
| T10 with VADER (all headlines; report only) | −8.85% | [−10.45, −7.42] | −9.06% | −7.76% | – |
| T10 with Loughran–McDonald (all headlines; report only, run 2026-12-17) | −9.46% | [−13.05, −6.48] | −10.20% | −5.49% | – |
| T11 stock-picker combination chosen on 2011–18 (C+F+G), tested 2019–26 | +3.96% | [−3.04, +12.06] | +5.68% (chosen there) | +3.96% | 1.000 |

**Chance each rule really helps** (report only, 2026-12-17, lab `scripts/chance_of_helping.py`, `results/allatonce/CHANCE.md`).
A p value is not that chance. Holm p 0.140 for T1 means: if none of the 10 rules really helped, the best of them
would look at least this good by luck about 14 times in 100. The chance a rule helps depends on what one believed
before: with no prior view it is about 1 − p; starting skeptical (such rules usually have no edge after costs, real
ones about ±2% a year), the data give T1 earnings surprise a 94% chance of beating holding after costs, about +1.95%
a year expected, and T2 revenue surprise 90%, about +1.88%; starting very skeptical (±1% a year), 86% / +0.90% and
78% / +0.72%. The next best, T11's picker combination, 68% / +0.84% (skeptical); T6 buybacks 56%; every other rule
below 50%. On 2019–26 alone, after 2011–18 picked them (31A), T1 was +2.91% [−2.16, +8.84] and T2 +1.73%
[−4.97, +9.48].

**Added to the score anyway, tested two ways** (owner's 105A, lab §15, pre-registered, 2026-12-17). A stock is
"flagged" for 60 trading days after a top-10% earnings or revenue surprise. Design S, a separate part: when a flag is
on, score = (1 − w) × badge + w × E (E = 60 with one flag, 100 with both); otherwise the badge as today. Design R:
rules 8 and 9 inside the 7 (+20 or +40 points while flagged). Followed stock by stock as the autopilot will (start in
cash, buy on Buy, sell on Sell, one day late, after costs), against today's badge on the same stocks and days:
2011–18 picked S at half weight (+0.30% a year [+0.16, +0.46]; S(1/3) +0.28%, S(2/5) +0.29%, R(40) +0.21%, R(20)
−0.08%); **on 2019–26 it beat today's badge by +0.36% a year [+0.11, +0.63] (p 0.003), so it is built in P2.** It
still trails holding the same stocks: −0.99% a year [−2.79, +0.59] (today's badge −1.35% [−3.34, +0.45]). The gain
is in the Buys: held 21 days they beat today's Buys by 5.56% a year [+0.47, +10.56]. Flags are on for 11.3% of
stock-days; with one, the score is half the badge plus 30, so a flagged stock shows Buy unless the rules point down.

**Does Gemma's AI score predict?** (owner's 107A, lab §16, pre-registered, 2026-12-17). 1,500 stock-days of 2011–2020
that had headlines, scored with the app's new lean prompt (106A) exactly as the app builds it. Rank correlation with
the next 63 trading days' return minus the average stock's (one day late; +1 would be a perfect ranking, 0 none):
AI score +0.034 [−0.003, +0.079], not clearly above zero; the rule score −0.061 [−0.111, −0.015], so higher badge
scores were followed by worse three months; AI minus rule +0.095 [+0.043, +0.152]: **the AI score beats the badge,
mostly because the badge ranks backwards.** Over 21 days the AI score was −0.046 [−0.102, +0.012]. AI Buys (154)
beat the average stock by +0.42% per 63 days [−1.59, +2.40] after costs; its 33 Sells did better than average, so
selling on them didn't help.

**A frontier model** (owner's request 2026-12-18, lab §17, pre-registered): 500 of those stock-days, with the ticker,
the dates and the company's first name-word hidden, scored by Claude Opus 5.5 through `claude -p` with every tool off,
and by Gemma on the same hidden prompts. Rank correlation with the next 63 days' excess: Opus +0.028 [−0.073, +0.138],
Gemma +0.013 [−0.113, +0.120]; Opus minus Gemma +0.014 [−0.081, +0.119]: no better. Opus's 27 Sells were followed by
better-than-average returns (+4.90% over 63 days [−4.87, +19.49]), so a frontier model's Sells didn't help either.
Opus named the right company in 18 of 30 hidden prompts, so on these years a good result could have been hindsight;
none came. A clean test needs data after the model's training: the owner chose (109A) a forward test once the keys
and P2's data are in, with both models scoring a fixed list of stocks daily and each score checked after 3 months.

What it means for the app:
- **Earnings and revenue surprises** came closest and beat holding in both halves, but not by enough to rule out luck
  once 10 tests are counted, and the newer half was weaker. They stay facts on the Overview (34A) and, since §15,
  also enter the score as a separate part at half weight while a top-10% surprise is fresh (P2).
- **News sentiment** (T10): stocks with positive headlines did slightly worse than holding even before costs (−0.97% a
  year; FinBERT +1.53%, VADER +0.17%), and holding each for 5 days cost 10.60% a year. This tests headlines alone, not
  Gemma's full AI score, which remains untested; the autopilot follows that AI score (92A) on paper only.
- **News sentiment, all four scorers on the same headlines** (§13b, 2026-12-17, report only; Gemma's 5% sample, so
  only the labels differ): Gemma −11.61% a year [−16.65, −7.01], FinBERT −10.67% [−15.93, −5.03], VADER −11.91%
  [−16.20, −8.07], Loughran–McDonald −17.13% [−22.84, −11.78]. Before costs: −0.97%, +0.40%, −0.67% and −5.11%; a
  5-day hold costs 11–12% a year. The scorers agree on 44–61% of headlines (Gemma–FinBERT 59.9%, Gemma–VADER 47.5%,
  Gemma–LM 44.4%, FinBERT–VADER 51.8%, FinBERT–LM 61.0%, VADER–LM 61.1%), and Gemma calls far more headlines positive
  (49.5%) than FinBERT (27.6%), VADER (32.8%) or Loughran–McDonald (9.7%). No scorer made headline sentiment pay.
- **The band on earnings days** (T4, not a return test): only 43.8% of earnings-day moves stayed inside the app's 80%
  one-day band (142,090 earnings days; 85.5% on other days). A band 2.83 times wider on earnings days, fitted on
  2011–18, held 79.5% of the 88,654 earnings days of 2019–26 (target 75–85%): useful, and it needs the earnings dates
  that come with Finnhub. The owner chose to build it in P2 (102A) and asked whether the longer bands need it (§14,
  2026-12-17, report only; 2019–26 windows that contain an earnings day, the same k = 2.83): the 1-week band held
  60.6% unwidened and 77.9% widened (helps); the 1-month band 75.4% and 81.1% (not needed by the rule, as 75.4% is
  already inside 75–85%, though widening lands closer to 80%); the 3-month band 83.4% and 85.3% (not needed: widening
  overshoots). Windows without an earnings day held 84–86% at every length. The owner chose (2026-12-17) to widen the
  1-week and 1-month bands as well, in P2.
- **Which bar earns more (31A)**: applied to 2011–18, the 95% bar picked T1 and T2, which averaged +2.32% a year on
  2019–26; the looser 90% bar added T6 and T11 and averaged +1.68%. The stricter bar did better.
- Costs follow §13's wording (equal weights every day, costs on actual turnover), so the short holds pay a lot: before
  costs T3 was +6.41% and T8 +2.87% a year. The price file holds only stocks still listed in December 2026, which
  flatters cheap stocks (T11 especially).
