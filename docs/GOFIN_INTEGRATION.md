# GoFin market radars in StockPulse

[GoFin](https://github.com/SwamyNallamalli/GoFin) is a Python pipeline that builds end-of-day
"radar" pages: SMA setups, SIP (steady-accumulation) ranks, sell-put and sell-call candidates,
meme-ETF momentum, RSI extremes, and 7-day market metrics. It covers about 600 US
symbols: the S&P 500, the largest US-listed companies, and a watchlist.

StockPulse runs GoFin as its own container and uses its output in three places:

| Where | What |
|---|---|
| **Radars** page (`/radars`, `/radars/:radarId`) | GoFin's pages embedded, with run status and an "Update now" button. A ↗ link beside every ticker opens it in Stock Analysis. |
| **Stock Analysis** (`/analysis/:ticker`) | "GoFin Radars" card: SMA signal, SIP rank, meme rank, RSI/ATR/SMA/52-week metrics. Shown even for tickers StockPulse doesn't track. |
| **Dashboard** | "Today's Radar Picks": top SMA setups, SIP leaders, meme momentum, RSI extremes. |

## How it fits together

```
 GoFin checkout (../GoFin)                    docker volume gofin_control
 ├─ data/USA/*.db   <── gofin container ──>   ├─ status.json              (runner state + heartbeat)
 └─ publish/        ──┐  (gofin-runner/)      ├─ run-request              (written by backend to ask for a run)
                      │                       ├─ export/gofin_signals.json (per-symbol data)
                      │                       └─ logs/last-run.log
                      └──read-only──> stockpulse-java  <──read/write──┘
                                       /api/v1/gofin/*
```

- `gofin-runner/runner.py` runs `gofin run`, `gofin build-nav`, assembles `publish/` the way
  GoFin's CI does, then `export_signals.py` writes one JSON snapshot. It runs at start-up if
  the data is behind, every weekday at `GOFIN_RUN_TIME` (16:45 New York), and on request.
- The backend never opens GoFin's SQLite files; it reads the JSON snapshot, which is replaced
  atomically, so a run in progress can't produce half-read data.
- Communication is file-based, so either side can restart independently. The backend reports
  the runner as offline when its heartbeat (once a minute when idle) stops.

## API (all behind the normal sign-in)

| Method | Path | Notes |
|---|---|---|
| GET | `/api/v1/gofin/status` | runner state, `dataAsOf`, radar list from GoFin's nav |
| POST | `/api/v1/gofin/refresh` | 202 requested · 409 already running · 503 runner offline |
| GET | `/api/v1/gofin/signals/{ticker}` | 404 when GoFin doesn't cover the ticker; `BRK.B` maps to `BRK-B` |
| GET | `/api/v1/gofin/highlights?limit=8` | top names per radar |
| GET | `/api/v1/gofin/site/**` | GoFin's static pages (no-cache) |

## Setup

1. Clone GoFin next to this repo (`../GoFin`), or set `GOFIN_DIR` in `.env`.
2. `docker compose up -d --build gofin stockpulse-java frontend`
3. Open http://localhost:3010/radars. The first run downloads a year of prices for about
   600 symbols and takes a few minutes.

Settings (`.env`): `GOFIN_DIR`, `GOFIN_MARKET` (USA or INDIA), `GOFIN_RUN_TIME`,
`GOFIN_RUN_ON_START` (`stale` / `always` / `never`).

Logs: `docker compose logs gofin`, and the full output of the last run in the
`gofin_control` volume at `logs/last-run.log` (the Radars page shows its tail after a failed run).

## Things to know

- Runs write to GoFin's SQLite files, which GoFin tracks in git. Don't commit them from
  your GoFin checkout unless you mean to.
- The schedule skips weekends but not market holidays; a holiday run just re-fetches the
  previous session.
- GoFin's top-market-cap universe scraper (companiesmarketcap.com) currently fails to parse
  and falls back to its last good snapshot; that is a GoFin issue, not an integration one.
