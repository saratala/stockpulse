#!/usr/bin/env python3
"""
Backtest: does news sentiment predict next price moves?

For every stock with daily prices, pull company news from Finnhub for the test window,
score each article with the local Ollama model (same prompt as LLMSentimentService) and
with the app's keyword fallback, then compare each stock-day's sentiment with what the
price did next.

  Overnight news (published after the 4pm ET close, before the 9:30 open of day D):
    gap      close(D-1) -> open(D)   how the market reacted (not tradeable)
    open->close open(D) -> close(D)  tradeable: buy/short at the open on the news
  Intraday news (published 9:30-16:00 ET on day D):
    next day close(D) -> close(D+1)  tradeable: act at the close on the news

Stdlib only. Reads prices with `docker exec stockpulse_db psql`, the Finnhub key from
../../.env, and calls Ollama on localhost. Every stage is cached under --out, so a rerun
resumes where it stopped.

  python3 scripts/backtest/news_sentiment_backtest.py --start 2026-12-07 --end 2026-12-11
"""
import argparse
import concurrent.futures as cf
import csv
import datetime as dt
import hashlib
import io
import json
import math
import os
import statistics
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
from zoneinfo import ZoneInfo

ET = ZoneInfo("America/New_York")
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))

# Same wording as LLMSentimentService, so the backtest measures what the app produces.
SYSTEM = ("You are a financial sentiment analyzer. Analyze the sentiment of financial news articles "
          "and return a JSON response with sentiment score (-1 to 1) and confidence (0 to 1).")
PROMPT = """Analyze the sentiment of this financial news article for stock ticker {ticker}:

Title: {title}
Content: {content}

Please provide your analysis in the following JSON format:
{{
    "sentiment_score": <number between -1 and 1, where -1 is very negative, 0 is neutral, 1 is very positive>,
    "confidence": <number between 0 and 1, where 0 is not confident, 1 is very confident>,
    "reasoning": "<brief explanation of the sentiment analysis>"
}}

Focus on how this news might affect the stock price and investor sentiment.
"""

# Keyword fallback, ported as-is from LLMSentimentService.analyzeSentimentFallback
POS = ["profit", "gain", "up", "rise", "boost", "growth", "increase", "positive", "bull", "rally", "surge",
       "outperform", "beat", "strong", "good", "excellent", "upgrade", "buy", "recommend", "bullish",
       "optimistic", "recovery", "expansion"]
NEG = ["loss", "down", "fall", "drop", "decline", "negative", "bear", "crash", "plunge", "underperform", "miss",
       "weak", "bad", "poor", "downgrade", "sell", "bearish", "pessimistic", "recession", "bankruptcy", "layoff"]


def keyword_score(title, content):
    text = f"{title} {content}".lower()
    p = sum(1 for w in POS if w in text)
    n = sum(1 for w in NEG if w in text)
    if p > n:
        return min(1.0, p / (p + n))
    if n > p:
        return max(-1.0, -(n / (p + n)))
    return 0.0


def env_value(name):
    with open(os.path.join(ROOT, ".env")) as f:
        for line in f:
            if line.startswith(name + "="):
                return line.split("=", 1)[1].strip().strip('"').strip("'")
    return os.environ.get(name, "")


def psql_csv(sql):
    out = subprocess.run(["docker", "exec", "stockpulse_db", "psql", "-U", "postgres", "-d", "stockpulse",
                          "-c", f"COPY ({sql}) TO STDOUT WITH CSV HEADER"],
                         check=True, capture_output=True, text=True).stdout
    return list(csv.DictReader(io.StringIO(out)))


# ---------------------------------------------------------------- stage 1: prices
def load_prices(start, end):
    rows = psql_csv(f"select ticker, date, open, close from stock_prices "
                    f"where date between '{start - dt.timedelta(days=10)}' and '{end + dt.timedelta(days=7)}' "
                    f"and open > 0 and close > 0 order by ticker, date")
    prices = {}
    for r in rows:
        prices.setdefault(r["ticker"], []).append((dt.date.fromisoformat(r["date"][:10]),
                                                   float(r["open"]), float(r["close"])))
    return prices


def load_prices_yahoo(tickers, start, end, out_dir):
    """Clean daily OHLC from Yahoo's chart API (the endpoint the app uses for history).
    The app's stock_prices table mixes in flat live-quote rows (open=high=low=close) and
    misses some days, which breaks any return measured from the open."""
    cache = os.path.join(out_dir, "prices_yahoo.json")
    data = {}
    if os.path.exists(cache):
        with open(cache) as f:
            data = json.load(f)
    p1 = int(dt.datetime.combine(start - dt.timedelta(days=10), dt.time(), ET).timestamp())
    p2 = int(dt.datetime.combine(end + dt.timedelta(days=7), dt.time(), ET).timestamp())
    todo = [t for t in tickers if t not in data]
    print(f"prices: {len(tickers) - len(todo)} cached, fetching {len(todo)} from Yahoo", flush=True)
    for i, t in enumerate(todo, 1):
        url = (f"https://query1.finance.yahoo.com/v8/finance/chart/{urllib.parse.quote(t)}"
               f"?period1={p1}&period2={p2}&interval=1d")
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
            with urllib.request.urlopen(req, timeout=20) as r:
                res = json.load(r)["chart"]["result"][0]
            q = res["indicators"]["quote"][0]
            bars = []
            for ts, o, c in zip(res.get("timestamp") or [], q["open"], q["close"]):
                if o and c:
                    bars.append([dt.datetime.fromtimestamp(ts, tz=ET).date().isoformat(), o, c])
            data[t] = bars
        except Exception as e:
            print(f"  {t}: {e}", flush=True)
            data[t] = []
        time.sleep(0.25)
        if i % 100 == 0:
            print(f"  fetched {i}/{len(todo)}", flush=True)
            with open(cache, "w") as f:
                json.dump(data, f)
    with open(cache, "w") as f:
        json.dump(data, f)
    return {t: [(dt.date.fromisoformat(d), o, c) for d, o, c in bars]
            for t, bars in data.items() if t in tickers and bars}


# ---------------------------------------------------------------- stage 2: news
class RateLimiter:
    def __init__(self, per_minute):
        self.interval = 60.0 / per_minute
        self.lock = threading.Lock()
        self.next = time.monotonic()

    def wait(self):
        with self.lock:
            now = time.monotonic()
            if now < self.next:
                time.sleep(self.next - now)
            self.next = max(now, self.next) + self.interval


def fetch_news(tickers, start, end, out_dir, per_minute):
    """Finnhub company-news per ticker, cached one file per ticker."""
    key = env_value("FINNHUB_API_KEY")
    if not key:
        sys.exit("FINNHUB_API_KEY is not set in .env")
    cache = os.path.join(out_dir, "news")
    os.makedirs(cache, exist_ok=True)
    frm = (start - dt.timedelta(days=4)).isoformat()   # covers the weekend before day 1
    to = end.isoformat()
    limiter = RateLimiter(per_minute)
    todo = [t for t in tickers if not os.path.exists(os.path.join(cache, f"{t}.json"))]
    print(f"news: {len(tickers) - len(todo)} tickers cached, fetching {len(todo)} from Finnhub "
          f"({per_minute}/min, ~{math.ceil(len(todo) / per_minute)} min)", flush=True)
    for i, t in enumerate(todo, 1):
        url = "https://finnhub.io/api/v1/company-news?" + urllib.parse.urlencode(
            {"symbol": t.replace("-", "."), "from": frm, "to": to, "token": key})
        for attempt in range(4):
            limiter.wait()
            try:
                with urllib.request.urlopen(url, timeout=30) as r:
                    data = json.load(r)
                break
            except urllib.error.HTTPError as e:
                if e.code == 429:
                    time.sleep(20 * (attempt + 1))
                    continue
                print(f"  {t}: HTTP {e.code}", flush=True)
                data = []
                break
            except Exception as e:  # network blip
                print(f"  {t}: {e}", flush=True)
                time.sleep(5)
                data = None
        if data is None:
            continue
        with open(os.path.join(cache, f"{t}.json"), "w") as f:
            json.dump(data if isinstance(data, list) else [], f)
        if i % 50 == 0:
            print(f"  fetched {i}/{len(todo)}", flush=True)
    news = {}
    for t in tickers:
        p = os.path.join(cache, f"{t}.json")
        if os.path.exists(p):
            with open(p) as f:
                news[t] = json.load(f)
    return news


# ---------------------------------------------------------------- stage 3: scoring
def article_key(ticker, item):
    raw = f"{ticker}|{item.get('headline', '')}|{item.get('summary', '')}"
    return hashlib.sha1(raw.encode()).hexdigest()


def score_llm(items, out_dir, model, parallel, ollama_url):
    """items: list of (key, ticker, title, content). Scores cached in llm_scores.jsonl."""
    path = os.path.join(out_dir, f"llm_scores_{model.replace(':', '_')}.jsonl")
    done = {}
    if os.path.exists(path):
        with open(path) as f:
            for line in f:
                r = json.loads(line)
                done[r["key"]] = r
    todo = [it for it in items if it[0] not in done]
    print(f"llm: {len(done)} cached, scoring {len(todo)} articles with {model} ({parallel} parallel)", flush=True)
    lock = threading.Lock()
    started = time.monotonic()

    def one(it):
        key, ticker, title, content = it
        body = {"model": model, "stream": False, "format": "json", "think": False,
                "options": {"temperature": 0.1, "num_predict": 200},
                "messages": [{"role": "system", "content": SYSTEM},
                             {"role": "user", "content": PROMPT.format(ticker=ticker, title=title, content=content)}]}
        req = urllib.request.Request(ollama_url + "/api/chat", json.dumps(body).encode(),
                                     {"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=180) as r:
                content_out = json.load(r)["message"]["content"]
            j = json.loads(content_out[content_out.index("{"): content_out.rindex("}") + 1])
            s = max(-1.0, min(1.0, float(j["sentiment_score"])))
            c = max(0.0, min(1.0, float(j.get("confidence", 0.5))))
            return {"key": key, "score": s, "confidence": c}
        except Exception as e:
            return {"key": key, "error": str(e)[:200]}

    with open(path, "a") as f, cf.ThreadPoolExecutor(max_workers=parallel) as pool:
        for n, res in enumerate(pool.map(one, todo), 1):
            with lock:
                f.write(json.dumps(res) + "\n")
                f.flush()  # every score survives a stop; reruns resume from here
                done[res["key"]] = res
            if n % 100 == 0:
                rate = n / (time.monotonic() - started)
                print(f"  scored {n}/{len(todo)} ({rate:.1f}/s, ~{(len(todo) - n) / rate / 60:.0f} min left)",
                      flush=True)
    return done


# ---------------------------------------------------------------- stage 4: evaluate
def spearman(xs, ys):
    if len(xs) < 5:
        return float("nan")

    def ranks(v):
        order = sorted(range(len(v)), key=lambda i: v[i])
        r = [0.0] * len(v)
        i = 0
        while i < len(order):
            j = i
            while j + 1 < len(order) and v[order[j + 1]] == v[order[i]]:
                j += 1
            for k in range(i, j + 1):
                r[order[k]] = (i + j) / 2
            i = j + 1
        return r

    rx, ry = ranks(xs), ranks(ys)
    mx, my = statistics.fmean(rx), statistics.fmean(ry)
    num = sum((a - mx) * (b - my) for a, b in zip(rx, ry))
    den = math.sqrt(sum((a - mx) ** 2 for a in rx) * sum((b - my) ** 2 for b in ry))
    return num / den if den else float("nan")


def bucket_articles(ticker, items, days):
    """Map each article to (trading day D, 'overnight'|'intraday')."""
    out = []
    for it in items:
        ts = it.get("datetime")
        if not ts:
            continue
        t = dt.datetime.fromtimestamp(ts, tz=ET)
        d = t.date()
        mins = t.hour * 60 + t.minute
        if d in days and 570 <= mins < 960:
            out.append((d, "intraday", it))
            continue
        # overnight: next trading day whose open comes after the article
        nxt = next((x for x in days if (x > d) or (x == d and mins < 570)), None)
        if nxt is not None:
            out.append((nxt, "overnight", it))
    return out


def evaluate(prices, news, llm, start, end, min_abs):
    rows = []  # one per ticker-day-window
    for ticker, bars in prices.items():
        days = [b[0] for b in bars]
        by_day = {b[0]: b for b in bars}
        idx = {d: i for i, d in enumerate(days)}
        groups = {}
        seen = set()
        for d, window, it in bucket_articles(ticker, news.get(ticker, []), days):
            k = article_key(ticker, it)
            if k in seen:
                continue
            seen.add(k)
            groups.setdefault((d, window), []).append(it)
        for (d, window), its in groups.items():
            if not (start <= d <= end):
                continue
            i = idx[d]
            if i == 0:
                continue
            prev_close = bars[i - 1][2]
            o, c = by_day[d][1], by_day[d][2]
            kw = [keyword_score(it.get("headline", ""), it.get("summary", "")) for it in its]
            ll = [llm.get(article_key(ticker, it)) for it in its]
            ll = [r for r in ll if r and "score" in r]
            llm_s = (sum(r["score"] * r["confidence"] for r in ll) / max(1e-9, sum(r["confidence"] for r in ll))
                     if ll else None)
            row = {"ticker": ticker, "day": d.isoformat(), "window": window, "articles": len(its),
                   "llm": llm_s, "keyword": statistics.fmean(kw)}
            if window == "overnight":
                row["gap"] = o / prev_close - 1
                row["open_to_close"] = c / o - 1
            elif i + 1 < len(bars):
                row["next_day"] = bars[i + 1][2] / c - 1
            rows.append(row)
    # Market-neutral: subtract the average return of all stocks that day, so a down week
    # doesn't make every positive headline look wrong.
    for horizon in ("gap", "open_to_close", "next_day"):
        by_day = {}
        for ticker, bars in prices.items():
            for i in range(1, len(bars)):
                d, o, c = bars[i]
                if not (start <= d <= end):
                    continue
                if horizon == "gap":
                    v = o / bars[i - 1][2] - 1
                elif horizon == "open_to_close":
                    v = c / o - 1
                elif i + 1 < len(bars):
                    v = bars[i + 1][2] / c - 1
                else:
                    continue
                by_day.setdefault(d.isoformat(), []).append(v)
        mean = {d: statistics.fmean(v) for d, v in by_day.items()}
        for r in rows:
            if horizon in r and r["day"] in mean:
                r[horizon + "_excess"] = r[horizon] - mean[r["day"]]
    return rows


def summarize(rows, signal, horizon, min_abs):
    pts = [(r[signal], r[horizon], r["day"]) for r in rows if r.get(signal) is not None and horizon in r]
    if not pts:
        return None
    xs, ys = [p[0] for p in pts], [p[1] for p in pts]
    strong = [(x, y) for x, y in pts_xy(pts) if abs(x) >= min_abs]
    hits = [1 if (x > 0) == (y > 0) else 0 for x, y in strong if y != 0]
    # daily long/short: mean return of positive-news stocks minus negative-news stocks
    spreads, daily_ic = [], []
    for day in sorted({p[2] for p in pts}):
        dp = [(x, y) for x, y, d in pts if d == day]
        longs = [y for x, y in dp if x >= min_abs]
        shorts = [y for x, y in dp if x <= -min_abs]
        if longs and shorts:
            spreads.append(statistics.fmean(longs) - statistics.fmean(shorts))
        ic = spearman([x for x, _ in dp], [y for _, y in dp])
        if not math.isnan(ic):
            daily_ic.append(ic)
    return {
        "n": len(pts),
        "strong_n": len(strong),
        "hit_rate": statistics.fmean(hits) if hits else float("nan"),
        "ic": spearman(xs, ys),
        "mean_daily_ic": statistics.fmean(daily_ic) if daily_ic else float("nan"),
        "ls_spread_bp": statistics.fmean(spreads) * 1e4 if spreads else float("nan"),
        "ls_days": len(spreads),
        "long_n": sum(1 for x in xs if x >= min_abs),
        "short_n": sum(1 for x in xs if x <= -min_abs),
    }


def pts_xy(pts):
    return [(x, y) for x, y, _ in pts]


def fmt(v, pct=False):
    if v is None or (isinstance(v, float) and math.isnan(v)):
        return "–"
    return f"{v:.1%}" if pct else f"{v:.3f}" if isinstance(v, float) else str(v)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--start", required=True, type=dt.date.fromisoformat)
    ap.add_argument("--end", required=True, type=dt.date.fromisoformat)
    ap.add_argument("--out", default=os.path.join(ROOT, "backtest-output", "news-sentiment"))
    ap.add_argument("--model", default="qwen2.5:7b")
    ap.add_argument("--parallel", type=int, default=2)
    ap.add_argument("--ollama-url", default="http://localhost:11434")
    ap.add_argument("--finnhub-per-minute", type=int, default=45)
    ap.add_argument("--min-abs", type=float, default=0.2, help="|sentiment| that counts as a signal")
    ap.add_argument("--tickers", help="comma-separated subset (default: every stock with prices)")
    ap.add_argument("--price-source", choices=["yahoo", "db"], default="yahoo",
                    help="daily bars from Yahoo (default) or the app's stock_prices table")
    ap.add_argument("--max-per-day", type=int, default=5,
                    help="articles scored per stock, trading day and news window (latest first)")
    ap.add_argument("--skip-llm", action="store_true", help="evaluate keyword scores only")
    a = ap.parse_args()
    out = os.path.join(a.out, f"{a.start}_{a.end}")
    os.makedirs(out, exist_ok=True)

    prices = load_prices(a.start, a.end)
    prices = {t: b for t, b in prices.items() if any(a.start <= d <= a.end for d, _, _ in b)}
    if a.tickers:
        keep = {t.strip().upper() for t in a.tickers.split(",")}
        prices = {t: b for t, b in prices.items() if t in keep}
    if a.price_source == "yahoo":
        prices = load_prices_yahoo(sorted(prices), a.start, a.end, out)
    print(f"prices: {len(prices)} tickers with bars in {a.start}..{a.end}", flush=True)

    news = fetch_news(sorted(prices), a.start, a.end, out, a.finnhub_per_minute)

    # Keep the latest --max-per-day articles per stock, trading day and window: a day's
    # signal doesn't need 40 near-duplicate headlines, and the local model is the bottleneck.
    capped = {}
    for t, its in news.items():
        groups = {}
        for d, window, it in bucket_articles(t, its, [b[0] for b in prices.get(t, [])]):
            if a.start <= d <= a.end:
                groups.setdefault((d, window), []).append(it)
        capped[t] = [it for g in groups.values()
                     for it in sorted(g, key=lambda x: x.get("datetime") or 0, reverse=True)[:a.max_per_day]]
    total_raw = sum(len(v) for v in news.values())
    news = capped

    # Only articles that can land on a test day: from the close before day 1 to the last
    # open (intraday news on the last day has no next-day outcome in the window).
    lo = dt.datetime.combine(a.start - dt.timedelta(days=3), dt.time(16, 0), ET).timestamp()
    hi = dt.datetime.combine(a.end, dt.time(16, 0), ET).timestamp()
    items, seen = [], set()
    for t, its in news.items():
        for it in its:
            k = article_key(t, it)
            if k not in seen and lo <= (it.get("datetime") or 0) < hi:
                seen.add(k)
                items.append((k, t, it.get("headline", ""), it.get("summary", "")))
    covered = sum(1 for t in prices if news.get(t))
    print(f"news: {len(items)} articles in the test window, for {covered}/{len(prices)} tickers", flush=True)

    llm = {} if a.skip_llm else score_llm(items, out, a.model, a.parallel, a.ollama_url)
    errors = sum(1 for r in llm.values() if "error" in r)

    rows = evaluate(prices, news, llm, a.start, a.end, a.min_abs)
    with open(os.path.join(out, "stock_days.csv"), "w", newline="") as f:
        cols = ["ticker", "day", "window", "articles", "llm", "keyword", "gap", "open_to_close", "next_day",
                "gap_excess", "open_to_close_excess", "next_day_excess"]
        w = csv.DictWriter(f, fieldnames=cols)
        w.writeheader()
        for r in rows:
            w.writerow({c: r.get(c, "") for c in cols})

    tests = [("overnight news", "gap_excess", "reaction: close→open"),
             ("overnight news", "open_to_close_excess", "trade at open→close"),
             ("intraday news", "next_day_excess", "trade at close→next close")]
    lines = [f"# News sentiment backtest {a.start} → {a.end}", "",
             f"- Stocks with prices: {len(prices)}; with any news: {covered}",
             f"- Articles: {total_raw} fetched; {len(items)} used (latest {a.max_per_day} per stock, day and window); "
             f"LLM `{a.model}` scored {len(llm) - errors}, errors {errors}",
             f"- Signal threshold: |sentiment| ≥ {a.min_abs}", "",
             "| News | Outcome | Signal | Stock-days | Signals (long/short) | Hit rate | IC (pooled) | IC (mean daily) | Long−short per day |",
             "|---|---|---|---|---|---|---|---|---|"]
    for window_label, horizon, horizon_label in tests:
        window = window_label.split()[0]
        sub = [r for r in rows if r["window"] == window]
        for sig in (["llm", "keyword"] if llm else ["keyword"]):
            s = summarize(sub, sig, horizon, a.min_abs)
            if not s:
                continue
            lines.append(f"| {window_label} | {horizon_label} | {sig} | {s['n']} | {s['long_n']}/{s['short_n']} | "
                         f"{fmt(s['hit_rate'], True)} | {fmt(s['ic'])} | {fmt(s['mean_daily_ic'])} | "
                         f"{fmt(s['ls_spread_bp'] / 1e4 if not math.isnan(s['ls_spread_bp']) else float('nan'), True)}"
                         f" ({s['ls_days']} days) |")
    lines += ["", "Hit rate: share of signals whose sign matched the move (50% = coin flip). "
              "IC: rank correlation between sentiment and return (0 = no relation; ~0.05 is already useful in practice). "
              "Long−short: average daily return of positive-news stocks minus negative-news stocks, before costs. "
              "All returns are relative to the average stock that day (market-neutral).", ""]
    report = "\n".join(lines)
    with open(os.path.join(out, "report.md"), "w") as f:
        f.write(report)
    print("\n" + report)
    print(f"\nfiles: {out}")


if __name__ == "__main__":
    main()
