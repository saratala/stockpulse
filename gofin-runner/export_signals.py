"""Export GoFin's per-symbol results as one JSON file for the StockPulse backend.

GoFin keeps its results in SQLite files under data/<market>/. StockPulse reads a single
JSON snapshot instead, so the Java side needs no SQLite driver and never touches GoFin's
databases while a run is writing them.

Output shape (schemaVersion 1):
{
  "schemaVersion": 1, "market": "USA", "generatedAt": "...Z", "dataAsOf": "YYYY-MM-DD",
  "symbols": {
    "AAPL": {
      "symbol": "AAPL", "security": "Apple Inc.",
      "metrics": {...latest shared daily metrics...},
      "history": [{"date", "close", "rsi"}, ...],          # oldest first, up to 7 days
      "radars": {"sma": {...}, "sip": {...}, "meme": {...}}, # only radars with a result
      "gics": {"sector": "...", "subIndustry": "..."}        # S&P 500 members only
    }
  }
}
"""

from __future__ import annotations

import json
import math
import os
import sqlite3
import sys
from datetime import datetime, timezone
from pathlib import Path

SCHEMA_VERSION = 1
HISTORY_DAYS = 7


def _connect_ro(path: Path) -> sqlite3.Connection | None:
    if not path.exists():
        return None
    conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True, timeout=30)
    conn.row_factory = sqlite3.Row
    return conn


def _has_table(conn: sqlite3.Connection, name: str) -> bool:
    row = conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (name,)
    ).fetchone()
    return row is not None


def _num(value, digits: int = 2):
    if value is None:
        return None
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    return round(number, digits) if math.isfinite(number) else None


def _clean(value):
    """NaN/Infinity (which GoFin's data does contain) become null: they are not valid JSON."""
    if isinstance(value, float):
        return value if math.isfinite(value) else None
    if isinstance(value, dict):
        return {k: _clean(v) for k, v in value.items()}
    if isinstance(value, list):
        return [_clean(v) for v in value]
    return value


def _pct(numerator, denominator):
    try:
        if numerator is None or not denominator:
            return None
        return round(float(numerator) / float(denominator) * 100.0, 2)
    except (TypeError, ValueError, ZeroDivisionError):
        return None


def _metrics_from_row(row: sqlite3.Row) -> dict:
    close = row["close"]
    prev_close = row["prev_close"]
    sma50 = row["sma_50"]
    sma200 = row["sma_200"]
    change_pct = None
    if close is not None and prev_close:
        change_pct = round((float(close) - float(prev_close)) / float(prev_close) * 100.0, 2)
    return {
        "date": row["as_of_date"],
        "close": _num(close),
        "prevClose": _num(prev_close),
        "changePct": change_pct,
        "sma50": _num(sma50),
        "sma200": _num(sma200),
        "aboveSma50": None if close is None or sma50 is None else float(close) >= float(sma50),
        "aboveSma200": None if close is None or sma200 is None else float(close) >= float(sma200),
        "rsi": _num(row["rsi"], 1),
        "atr": _num(row["atr"]),
        "atrPct": _pct(row["atr"], close),
        "volume": _num(row["volume"], 0),
        "avgVolume20": _num(row["avg_volume_20"], 0),
        "relativeVolume": None if not row["avg_volume_20"] or row["volume"] is None
        else round(float(row["volume"]) / float(row["avg_volume_20"]), 2),
        "high52w": _num(row["high_52w"]),
        "below52wHighPct": _num(row["below_52w_high_pct"]),
    }


def _load_shared(shared_db: Path, symbols: dict) -> str | None:
    conn = _connect_ro(shared_db)
    if conn is None:
        return None
    try:
        data_as_of = None
        if _has_table(conn, "market_daily_metrics"):
            dates = [
                r[0] for r in conn.execute(
                    "SELECT DISTINCT as_of_date FROM market_daily_metrics "
                    "ORDER BY as_of_date DESC LIMIT ?", (HISTORY_DAYS,)
                )
            ]
            if dates:
                data_as_of = dates[0]
                placeholders = ",".join("?" for _ in dates)
                rows = conn.execute(
                    f"SELECT * FROM market_daily_metrics WHERE as_of_date IN ({placeholders}) "
                    "ORDER BY symbol, as_of_date",
                    dates,
                ).fetchall()
                for row in rows:
                    entry = symbols.setdefault(row["symbol"], _empty(row["symbol"], row["security"]))
                    entry["history"].append({
                        "date": row["as_of_date"],
                        "close": _num(row["close"]),
                        "rsi": _num(row["rsi"], 1),
                    })
                    if row["as_of_date"] == data_as_of:
                        entry["metrics"] = _metrics_from_row(row)

        if _has_table(conn, "sp500_constituents"):
            # GICS classification from GoFin's S&P 500 list (Wikipedia), used by StockPulse
            # for sector/industry. Only symbols GoFin already has data for get it.
            latest = conn.execute("SELECT MAX(as_of_date) FROM sp500_constituents").fetchone()[0]
            if latest:
                for row in conn.execute(
                    "SELECT symbol, gics_sector, gics_sub_industry FROM sp500_constituents WHERE as_of_date=?",
                    (latest,),
                ):
                    entry = symbols.get(row["symbol"])
                    if entry is not None and row["gics_sector"]:
                        entry["gics"] = {"sector": row["gics_sector"], "subIndustry": row["gics_sub_industry"]}

        if _has_table(conn, "radar_outcomes"):
            for row in conn.execute("SELECT * FROM radar_outcomes"):
                entry = symbols.setdefault(row["symbol"], _empty(row["symbol"], row["security"]))
                for radar in ("sma", "rsi"):
                    raw = row[f"{radar}_radar_outcome"]
                    if not raw:
                        continue
                    try:
                        outcome = json.loads(raw)
                    except (TypeError, ValueError):
                        continue
                    if isinstance(outcome, dict):
                        outcome["date"] = row[f"{radar}_radar_date"]
                        entry["radars"][radar] = outcome
        return data_as_of
    finally:
        conn.close()


def _load_sip(sip_db: Path, symbols: dict) -> None:
    conn = _connect_ro(sip_db)
    if conn is None:
        return
    try:
        if not _has_table(conn, "sip_scores"):
            return
        latest = conn.execute("SELECT MAX(as_of_date) FROM sip_scores").fetchone()[0]
        if not latest:
            return
        rows = conn.execute("SELECT * FROM sip_scores WHERE as_of_date=?", (latest,)).fetchall()
        ranked = sum(1 for r in rows if r["sip_rank"] is not None)
        for row in rows:
            entry = symbols.setdefault(row["symbol"], _empty(row["symbol"], row["security"]))
            entry["radars"]["sip"] = {
                "date": latest,
                "rank": row["sip_rank"],
                "rankOf": ranked,
                "blendedScore": _num(row["sip_blended_score"]),
                "score30d": _num(row["sip_30d_score"]),
                "score90d": _num(row["sip_90d_score"]),
                "roi30d": _num(row["sip_30d_roi"]),
                "roi90d": _num(row["sip_90d_roi"]),
                "winRate30d": _num(row["sip_30d_win_rate"]),
                "winRate90d": _num(row["sip_90d_win_rate"]),
                "maxDrawdown90d": _num(row["sip_90d_max_drawdown"]),
            }
    finally:
        conn.close()


def _load_meme(meme_db: Path, symbols: dict) -> None:
    conn = _connect_ro(meme_db)
    if conn is None:
        return
    try:
        if not _has_table(conn, "meta_scores"):
            return
        latest = conn.execute("SELECT MAX(as_of_date) FROM meta_scores").fetchone()[0]
        if not latest:
            return
        rows = conn.execute(
            "SELECT * FROM meta_scores WHERE as_of_date=? ORDER BY composite_rank ASC", (latest,)
        ).fetchall()
        for position, row in enumerate(rows, start=1):
            entry = symbols.setdefault(row["ticker"], _empty(row["ticker"], row["name"]))
            entry["radars"]["meme"] = {
                "date": latest,
                "rank": position,
                "rankOf": len(rows),
                "compositeRank": _num(row["composite_rank"]),
                "sourceCount": row["source_count"],
                "isNew": bool(row["is_new"]),
                "alert": bool(row["alert_flag"]),
            }
    finally:
        conn.close()


def _empty(symbol: str, security: str | None) -> dict:
    return {"symbol": symbol, "security": security, "metrics": None, "history": [], "radars": {}}


def export(gofin_home: Path, market: str, out_path: Path) -> dict:
    market_dir = gofin_home / "data" / market
    symbols: dict[str, dict] = {}
    data_as_of = _load_shared(market_dir / "shared" / "universe.db", symbols)
    _load_sip(market_dir / "projects" / "sip_radar" / "db" / "sip_radar.db", symbols)
    _load_meme(market_dir / "projects" / "meme_radar" / "db" / "meme_radar.db", symbols)

    for entry in symbols.values():
        if not entry.get("security"):
            entry["security"] = None

    payload = {
        "schemaVersion": SCHEMA_VERSION,
        "market": market,
        "generatedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "dataAsOf": data_as_of,
        "symbols": _clean(dict(sorted(symbols.items()))),
    }

    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = out_path.with_suffix(out_path.suffix + ".tmp")
    tmp_path.write_text(json.dumps(payload, separators=(",", ":"), allow_nan=False), encoding="utf-8")
    os.chmod(tmp_path, 0o644)
    tmp_path.replace(out_path)  # atomic: readers never see a half-written file
    return {"dataAsOf": data_as_of, "symbolCount": len(symbols)}


if __name__ == "__main__":
    home = Path(sys.argv[1] if len(sys.argv) > 1 else "/gofin")
    mkt = sys.argv[2] if len(sys.argv) > 2 else "USA"
    out = Path(sys.argv[3] if len(sys.argv) > 3 else "/control/export/gofin_signals.json")
    print(json.dumps(export(home, mkt, out)))
