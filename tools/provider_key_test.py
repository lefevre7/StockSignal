#!/usr/bin/env python3
"""Read-only key test for StockSignal's data providers (owner's answer 56A, 2026-12-16).

What it does: about 40 GET requests to Alpaca (paper account) and Finnhub (free plan) that settle the
questions the docs leave open: whether a free/paper key gets whole-market (SIP) bars, delayed snapshots,
movers, news, corporate actions and index bars; Finnhub's metric names and units; how far back analyst
counts, insider trades, financials and news go; and which "new" Finnhub endpoints are free.

What it never does: place, change or cancel orders, or change anything at either provider. Every request
is a GET. Keys are read from the environment or typed at a hidden prompt; they are sent only as request
headers (never in a web address) and never printed. Account numbers and IDs are not printed.

Run (Python 3.9+, no extra packages):
    python3 -I tools/provider_key_test.py > key_test.txt
It asks for any key that isn't set in ALPACA_KEY_ID, ALPACA_SECRET_KEY or FINNHUB_API_KEY. Use your
Alpaca PAPER keys. Look over key_test.txt (it holds no keys) before sharing it.
"""
import datetime as dt
import getpass
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

ALPACA_DATA = "https://data.alpaca.markets"
ALPACA_PAPER = "https://paper-api.alpaca.markets"
FINNHUB = "https://finnhub.io/api/v1"


def key(name: str, label: str) -> str:
    value = os.environ.get(name, "").strip()
    return value or getpass.getpass(f"{label} (hidden): ").strip()


def get(base: str, path: str, params: dict, headers: dict) -> tuple[int, object]:
    url = base + path + ("?" + urllib.parse.urlencode(params) if params else "")
    req = urllib.request.Request(url, headers={**headers, "Accept": "application/json",
                                                "User-Agent": "StockSignal-key-test/1.0"})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            body = r.read()
            status = r.status
    except urllib.error.HTTPError as e:
        body, status = e.read(), e.code
    except Exception as e:  # network trouble: report, keep going
        return -1, f"{type(e).__name__}: {e}"
    try:
        return status, json.loads(body or b"null")
    except ValueError:
        return status, body[:200].decode("utf-8", "replace")


def line(name: str, status: int, summary: str) -> None:
    print(f"{name:<34} HTTP {status:<4} {summary}")
    sys.stdout.flush()


def safe(fn, data):
    try:
        return fn(data)
    except Exception as e:
        return f"(could not summarise: {type(e).__name__})"


def iso(t: dt.datetime) -> str:
    return t.astimezone(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def main() -> None:
    a_id = key("ALPACA_KEY_ID", "Alpaca PAPER key ID")
    a_secret = key("ALPACA_SECRET_KEY", "Alpaca PAPER secret key")
    f_key = key("FINNHUB_API_KEY", "Finnhub API key")
    ah = {"APCA-API-KEY-ID": a_id, "APCA-API-SECRET-KEY": a_secret}
    fh = {"X-Finnhub-Token": f_key}
    now = dt.datetime.now(dt.timezone.utc)
    end_sip = iso(now - dt.timedelta(minutes=20))
    today = now.date().isoformat()
    print(f"StockSignal key test, run {iso(now)}")
    print("== Alpaca (paper keys)")

    def bars_summary(d):
        bars = (d.get("bars") or {}).get("AAPL") or []
        if not bars:
            return f"0 bars; message={d.get('message')}"
        more = "yes" if d.get("next_page_token") else "no"
        return f"{len(bars)} bars, {bars[0]['t']} .. {bars[-1]['t']}, more pages={more}"

    def intraday_summary(d):
        bars = (d.get("bars") or {}).get("AAPL") or []
        # December: New York is UTC-5, so 9:30 ET = 14:30 UTC and 16:00 ET = 21:00 UTC.
        pre = sum(1 for b in bars if b["t"][11:16] < "14:30")
        post = sum(1 for b in bars if b["t"][11:16] >= "21:00")
        return bars_summary(d) + f", pre-market bars={pre}, after-hours bars={post}"

    checks = [
        ("account (status only)", ALPACA_PAPER, "/v2/account", {},
         lambda d: f"status={d.get('status')} currency={d.get('currency')} trading_blocked={d.get('trading_blocked')}"),
        ("clock", ALPACA_PAPER, "/v2/clock", {}, lambda d: f"is_open={d.get('is_open')} next_open={d.get('next_open')}"),
        ("calendar Dec-Jan", ALPACA_PAPER, "/v2/calendar", {"start": "2026-12-01", "end": "2027-01-15"},
         lambda d: f"{len(d)} days; short days={[x['date'] for x in d if x.get('close') != '16:00']}"),
        ("assets us_equity active", ALPACA_PAPER, "/v2/assets", {"status": "active", "asset_class": "us_equity"},
         lambda d: (f"{len(d)} assets; exchanges={sorted({x.get('exchange') for x in d})}; "
                    f"has QQQ={any(x['symbol'] == 'QQQ' for x in d)} VOO={any(x['symbol'] == 'VOO' for x in d)} "
                    f"class-share format={[x['symbol'] for x in d if x['symbol'].startswith('BRK')]}")),
        ("daily bars SIP 5y AAPL", ALPACA_DATA, "/v2/stocks/bars",
         {"symbols": "AAPL", "timeframe": "1Day", "start": "2021-12-01", "end": end_sip, "feed": "sip",
          "adjustment": "all", "limit": 10000}, bars_summary),
        ("daily bars IEX 5y AAPL", ALPACA_DATA, "/v2/stocks/bars",
         {"symbols": "AAPL", "timeframe": "1Day", "start": "2021-12-01", "feed": "iex", "adjustment": "all",
          "limit": 10000}, bars_summary),
        ("10-min bars SIP 5d AAPL", ALPACA_DATA, "/v2/stocks/bars",
         {"symbols": "AAPL", "timeframe": "10Min", "start": iso(now - dt.timedelta(days=7)), "end": end_sip,
          "feed": "sip", "limit": 10000}, intraday_summary),
        ("10-min bars IEX 5d AAPL", ALPACA_DATA, "/v2/stocks/bars",
         {"symbols": "AAPL", "timeframe": "10Min", "start": iso(now - dt.timedelta(days=7)), "feed": "iex",
          "limit": 10000}, intraday_summary),
        ("10-min bars SIP 1y AAPL page 1", ALPACA_DATA, "/v2/stocks/bars",
         {"symbols": "AAPL", "timeframe": "10Min", "start": iso(now - dt.timedelta(days=365)), "end": end_sip,
          "feed": "sip", "limit": 10000}, bars_summary),
        ("snapshot IEX", ALPACA_DATA, "/v2/stocks/snapshots", {"symbols": "AAPL,MSFT", "feed": "iex"},
         lambda d: f"AAPL latestTrade t={(d.get('AAPL') or {}).get('latestTrade', {}).get('t')}"),
        ("snapshot delayed_sip", ALPACA_DATA, "/v2/stocks/snapshots", {"symbols": "AAPL,MSFT", "feed": "delayed_sip"},
         lambda d: f"AAPL latestTrade t={(d.get('AAPL') or {}).get('latestTrade', {}).get('t')} msg={d.get('message') if isinstance(d, dict) else ''}"),
        ("snapshot SIP (expect refusal)", ALPACA_DATA, "/v2/stocks/snapshots", {"symbols": "AAPL", "feed": "sip"},
         lambda d: f"{str(d)[:120]}"),
        ("screener movers", ALPACA_DATA, "/v1beta1/screener/stocks/movers", {"top": 10},
         lambda d: f"gainers={len(d.get('gainers', []))} losers={len(d.get('losers', []))} last_updated={d.get('last_updated')}"),
        ("screener most-actives", ALPACA_DATA, "/v1beta1/screener/stocks/most-actives", {"by": "volume", "top": 10},
         lambda d: f"{len(d.get('most_actives', []))} rows last_updated={d.get('last_updated')}"),
        ("news AAPL latest", ALPACA_DATA, "/v1beta1/news", {"symbols": "AAPL", "limit": 5},
         lambda d: f"{len(d.get('news', []))} items; newest={[n.get('created_at') for n in d.get('news', [])][:1]} source={[n.get('source') for n in d.get('news', [])][:1]} fields={sorted(d.get('news', [{}])[0].keys()) if d.get('news') else []}"),
        ("news AAPL Jan-Apr 2026", ALPACA_DATA, "/v1beta1/news",
         {"symbols": "AAPL", "start": "2026-01-01T00:00:00Z", "end": "2026-04-28T00:00:00Z", "limit": 5},
         lambda d: f"{len(d.get('news', []))} items (0 = history starts later)"),
        ("news SPY", ALPACA_DATA, "/v1beta1/news", {"symbols": "SPY", "limit": 5},
         lambda d: f"{len(d.get('news', []))} items"),
        ("corporate actions splits", ALPACA_DATA, "/v1/corporate-actions",
         {"symbols": "AAPL,NVDA,TSLA", "types": "forward_split", "start": "2015-01-01", "end": today, "limit": 100},
         lambda d: f"{sum(len(v) for v in (d.get('corporate_actions') or {}).values())} actions; keys={sorted((d.get('corporate_actions') or {}).keys())}"),
        ("index bars SPX", ALPACA_DATA, "/v1beta1/indices/bars",
         {"symbols": "SPX", "timeframe": "1Day", "start": "2026-11-01", "limit": 50},
         lambda d: f"{str(d)[:120]}"),
        ("option snapshot AAPL (IV)", ALPACA_DATA, "/v1beta1/options/snapshots/AAPL", {"feed": "indicative", "limit": 5},
         lambda d: f"{len(d.get('snapshots', {}))} contracts; has IV={any('impliedVolatility' in v for v in (d.get('snapshots') or {}).values())}"),
        ("paper orders (read only)", ALPACA_PAPER, "/v2/orders", {"status": "all", "limit": 5},
         lambda d: f"{len(d)} orders listed"),
        ("paper positions (read only)", ALPACA_PAPER, "/v2/positions", {}, lambda d: f"{len(d)} positions"),
        ("paper portfolio history 1M", ALPACA_PAPER, "/v2/account/portfolio/history", {"period": "1M"},
         lambda d: f"{len(d.get('timestamp', []))} points"),
    ]
    for name, base, path, params, fn in checks:
        status, data = get(base, path, params, ah)
        line(name, status, safe(fn, data) if status == 200 else str(data)[:160])
        time.sleep(0.4)

    print("== Finnhub (free key)")
    year_ago = (now - dt.timedelta(days=365)).date().isoformat()

    def earliest(items, field):
        vals = sorted(str(x.get(field)) for x in items if x.get(field))
        return f"{len(items)} rows, earliest {vals[0] if vals else None}, latest {vals[-1] if vals else None}"

    def insider_months(d):
        months = sorted("%04d-%02d" % (x["year"], x["month"]) for x in d.get("data", []))
        return f"{len(months)} months, earliest {months[0] if months else None}, latest {months[-1] if months else None}"

    fchecks = [
        ("quote AAPL", "/quote", {"symbol": "AAPL"},
         lambda d: f"c={d.get('c')} pc={d.get('pc')} t={dt.datetime.fromtimestamp(d.get('t') or 0, dt.timezone.utc).isoformat()}"),
        ("quote SPY (ETF)", "/quote", {"symbol": "SPY"}, lambda d: f"c={d.get('c')}"),
        ("profile2 AAPL (units)", "/stock/profile2", {"symbol": "AAPL"},
         lambda d: f"marketCapitalization={d.get('marketCapitalization')} shareOutstanding={d.get('shareOutstanding')} exchange={d.get('exchange')}"),
        ("metric AAPL all (names)", "/stock/metric", {"symbol": "AAPL", "metric": "all"},
         lambda d: (f"{len(d.get('metric', {}))} metric keys: {sorted(d.get('metric', {}).keys())}; "
                    f"series annual keys={len((d.get('series') or {}).get('annual', {}))} quarterly keys="
                    f"{len((d.get('series') or {}).get('quarterly', {}))}; earliest quarterly eps="
                    f"{min([x['period'] for x in (d.get('series') or {}).get('quarterly', {}).get('eps', [])] or [None])}")),
        ("recommendation AAPL (months)", "/stock/recommendation", {"symbol": "AAPL"}, lambda d: earliest(d, "period")),
        ("earnings surprises AAPL", "/stock/earnings", {"symbol": "AAPL"}, lambda d: earliest(d, "period")),
        ("earnings calendar -60d..+30d", "/calendar/earnings",
         {"from": (now - dt.timedelta(days=60)).date().isoformat(), "to": (now + dt.timedelta(days=30)).date().isoformat()},
         lambda d: (earliest(d.get("earningsCalendar", []), "date") +
                    f"; hours={sorted({str(x.get('hour')) for x in d.get('earningsCalendar', [])})}")),
        ("insider trades AAPL since 2010", "/stock/insider-transactions",
         {"symbol": "AAPL", "from": "2010-01-01", "to": today}, lambda d: earliest(d.get("data", []), "transactionDate")),
        ("insider sentiment AAPL", "/stock/insider-sentiment", {"symbol": "AAPL", "from": "2010-01-01", "to": today},
         insider_months),
        ("company news AAPL 1y", "/company-news", {"symbol": "AAPL", "from": year_ago, "to": today},
         lambda d: f"{len(d)} items, oldest {dt.datetime.fromtimestamp(min([x['datetime'] for x in d] or [0]), dt.timezone.utc).date()}"),
        ("company news SPY", "/company-news", {"symbol": "SPY", "from": year_ago, "to": today}, lambda d: f"{len(d)} items"),
        ("financials reported AAPL qtr", "/stock/financials-reported", {"symbol": "AAPL", "freq": "quarterly"},
         lambda d: earliest(d.get("data", []), "filedDate")),
        ("peers AAPL", "/stock/peers", {"symbol": "AAPL"}, lambda d: f"{len(d)} peers"),
        ("search 'apple'", "/search", {"q": "apple"},
         lambda d: f"{d.get('count')} results; types={sorted({x.get('type') for x in d.get('result', [])})}"),
        ("search 'QQQ' (ETF)", "/search", {"q": "QQQ"},
         lambda d: f"{d.get('count')} results; first={[x.get('symbol') + ':' + str(x.get('type')) for x in d.get('result', [])][:3]}"),
        ("US symbol list", "/stock/symbol", {"exchange": "US"},
         lambda d: f"{len(d)} symbols; top types={sorted(((t, sum(1 for x in d if x.get('type') == t)) for t in {x.get('type') for x in d}), key=lambda p: -p[1])[:6]}"),
        ("market holidays US", "/stock/market-holiday", {"exchange": "US"}, lambda d: f"{len(d.get('data', []))} days"),
        ("lobbying AAPL (free?)", "/stock/lobbying", {"symbol": "AAPL", "from": "2024-01-01", "to": today},
         lambda d: f"{len(d.get('data', []))} rows"),
        ("usa-spending LMT (free?)", "/stock/usa-spending", {"symbol": "LMT", "from": "2024-01-01", "to": today},
         lambda d: f"{len(d.get('data', []))} rows"),
        ("uspto-patent NVDA (free?)", "/stock/uspto-patent", {"symbol": "NVDA", "from": "2024-01-01", "to": today},
         lambda d: f"{len(d.get('data', []))} rows"),
        ("visa-application AAPL (free?)", "/stock/visa-application", {"symbol": "AAPL", "from": "2024-01-01", "to": today},
         lambda d: f"{len(d.get('data', []))} rows"),
        ("news-sentiment (premium?)", "/news-sentiment", {"symbol": "AAPL"}, lambda d: f"{str(d)[:100]}"),
        ("price target (premium?)", "/stock/price-target", {"symbol": "AAPL"}, lambda d: f"{str(d)[:100]}"),
    ]
    for name, path, params, fn in fchecks:
        status, data = get(FINNHUB, path, params, fh)
        line(name, status, safe(fn, data) if status == 200 else str(data)[:160])
        time.sleep(1.2)  # stays under the free plan's 60 calls a minute
    print("== done (no keys above; nothing was ordered or changed)")


if __name__ == "__main__":
    main()
