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
