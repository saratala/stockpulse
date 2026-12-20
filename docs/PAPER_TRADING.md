# Paper Trading with Alpaca

StockPulse paper-trades several strategies side by side on one Alpaca **paper** account, plus
conditional trade plans for your own predictions and Claude's. Each has its own book (cash,
positions, P&L) so they can be compared against each other and against SPY.

## Setup

1. Create an Alpaca account and generate **paper** API keys.
2. In `.env` (either key name works):
   ```
   ALPACA_API_KEY=...          # or ALPACA_KEY_ID
   ALPACA_SECRET_KEY=...
   ALPACA_BASE_URL=https://paper-api.alpaca.markets   # a trailing /v2 is tolerated
   TRADING_ENABLED=true
   ```
3. Rebuild the backend, then check `GET /api/v1/trading/status` shows `brokerConfigured: true`,
   `mode: paper`, `enabled: true`.
4. Load two years of official daily bars (momentum needs a year of history):
   `POST /api/v1/marketdata/daily/refresh?range=2y`. A nightly job (17:30 ET) keeps the last month current.

## The strategies

| Book | Budget | What it does |
| --- | --- | --- |
| `MOMENTUM` | $25k | Top 20 stocks by 12-1 momentum (return from 12 months to 1 month ago), equal weight. Rebalanced on the first trading day of each month after 10:00 ET (and on its first run). |
| `MOMENTUM_LOWVOL` | $25k | From the top 80 by momentum, the 20 with the lowest 63-day volatility. Same schedule. |
| `SWING` | $25k | Up to 10 positions. Buys when the close is above the 200-day average, RSI(2) < 10, and SPY is above its 200-day average. Stop 3 ATR(14) below entry (checked every run); exits when price closes above the 5-day average or after 10 sessions. Evaluated once a day, 20 to 4 minutes before the close. |
| `USER` | $10k | Your trade plans (below). |
| `CLAUDE` | $10k | Claude's trade plans, so predictions can be compared. |

The universe is the `stocks` table minus ETFs. Budgets: `TRADING_*_BUDGET` in `.env`.

### What the backtest says

Run on Oct 2024 – Dec 2026 with ~420 current S&P 500 stocks, 5 bp per side
(`scripts/backtest/strategy_backtest.py`):

- **Short-term rules don't beat holding the market.** The app's old "buy what's up 2% today" rule
  hit 36% and lost money; RSI(2) dip-buying hit 66% but averaged roughly break-even after costs.
  Breakout and pullback rules were no better than random entries.
- **Monthly momentum** returned +72% vs +32% for an equal-weight basket and +28% for SPY, but with a
  −26% max drawdown (vs −7%), and most of the gain came from 2026's memory/AI rally.
- **Momentum + low volatility** returned +16.5% with a −9% drawdown.
- Using today's S&P 500 list flatters every result (survivorship bias), and two years is short.

Paper trading them side by side is the experiment. Treat the results as evidence, not a promise.

## How a run works

Every 5 minutes (`app.trading.cron`) `AutoTraderService`:

1. Picks up fills of earlier orders (`StrategyBook.reconcile`).
2. Stops unless trading is allowed: enabled, no kill switch, account usable, market open.
3. Checks SWING stops and runs trade plans (triggers, stops, targets, expiry).
4. Rebalances the momentum books when due, then runs SWING in its end-of-day window.

If the account is down more than `max-daily-loss-pct` (2%) on the day, new entries are blocked
but exits still run. Buys are notional market orders (fractional shares); assets Alpaca doesn't
allow fractions for (e.g. leveraged ETFs) are bought in whole shares. Sells never exceed what the
account holds, so a book/broker mismatch can't open a short. Every order, skip and error is in
`trade_executions`, tagged with its strategy.

## Trade plans (your predictions and Claude's)

A plan buys `notional` dollars of `symbol` when `triggerSymbol` crosses `triggerPrice`, then
exits when the trigger symbol reaches `stopPrice` or `targetPrice`. Levels live on the trigger
symbol, so you can trade a leveraged fund off its underlying. For an inverse fund put the target
below the stop. Plans sharing an `ocoGroup` cancel each other when one triggers. Untriggered plans
expire at `expiresAt`; a plan whose trigger symbol is already past the stop is cancelled instead
of entered. Prices come from Alpaca's free IEX feed, checked every 5 minutes, so fills can be
past a level after a fast move or a gap.

```bash
curl -X POST -H "X-API-Key: $APP_API_KEY" -H "Content-Type: application/json" \
  http://localhost:8181/api/v1/trading/plans -d '{
    "strategy": "USER", "symbol": "SNDU", "triggerSymbol": "SNDK",
    "trigger": "ABOVE", "triggerPrice": 98.40,
    "stopPrice": 88, "targetPrice": 106, "notional": 2000,
    "ocoGroup": "SNDK-week", "expiresAt": "2026-12-24T12:45:00-05:00",
    "note": "breakout over last week's high"
  }'
```

`trigger` is `NOW`, `ABOVE` or `BELOW`. `DELETE /trading/plans/{id}` cancels a waiting plan or
closes an active one on the next run.

## Endpoints (`/api/v1/trading`)

| Method | Path | What |
| --- | --- | --- |
| GET | `/status` | Enabled/kill-switch/mode, market clock, risk and strategy config |
| GET | `/strategies` | Scoreboard: each book's value, return, SPY over the same period, positions |
| GET | `/plans` | Trade plans, newest first |
| POST | `/plans` | Create a plan (see above) |
| DELETE | `/plans/{id}` | Cancel a plan / close its position |
| GET | `/account` | Alpaca account (equity, buying power, PDT count) |
| GET | `/positions` | Account positions (all books combined) |
| GET | `/orders?status=all&limit=50` | Recent orders |
| GET | `/executions?ticker=AAPL&limit=100` | Audit log of decisions |
| POST | `/run` | Run one cycle now (still risk-gated) |
| POST | `/kill-switch?engage=true` | Halt new entries immediately |
| POST | `/kill-switch?engage=true&liquidate=true` | Halt **and** close everything (books updated) |
| POST | `/close/{symbol}` | Close one account position at market (books updated) |

Daily bars: `GET /api/v1/marketdata/daily/status`, `POST /api/v1/marketdata/daily/refresh?range=1mo|2y`.

## Signals

`signal_predictions`, screening results and Heikin-Ashi levels are computed by
`signals/SignalCalculator` from official daily bars plus 48 hours of LLM news sentiment. (They
used to contain random numbers.) BULLISH/BEARISH comes from three trend votes (price vs 50-day
average, 50- vs 200-day average, 12-1 momentum), with RSI guards. They are descriptive; the
strategies above don't trade on them.

## Going live

Don't, yet. Collect months of paper results first. If you ever switch `ALPACA_BASE_URL` to
`https://api.alpaca.markets`:

- US pattern-day-trader rules require $25k equity in a margin account for more than 3 day trades
  in 5 business days.
- Start far smaller than you can afford to lose; leveraged funds can lose half their value in a week.
- The kill switch is in-memory; a restart resets it. Set `TRADING_ENABLED=false` for longer pauses.
