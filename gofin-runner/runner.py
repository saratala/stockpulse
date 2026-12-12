"""GoFin runner for StockPulse.

Keeps GoFin's radar pages and per-symbol signals fresh, and lets the StockPulse backend
ask for a run. It talks to the backend only through files in CONTROL_DIR:

  run-request          written by the backend to ask for a run; removed when a run starts
  status.json          this runner's state, read by the backend (GET /gofin/status)
  export/gofin_signals.json   per-symbol data, read by the backend (GET /gofin/signals)
  logs/last-run.log    full output of the most recent run

A run is: `gofin run --days N`, `gofin build-nav`, assemble the publish folder the way
GoFin's CI does, then export the signals JSON. Runs happen:
  - at start-up when the data is older than the last completed trading session,
  - every weekday at GOFIN_RUN_TIME (market close + a margin, in GOFIN_TZ),
  - whenever the backend writes run-request.
"""

from __future__ import annotations

import json
import os
import shutil
import sqlite3
import subprocess
import sys
import time
import traceback
from datetime import date, datetime, time as dtime, timedelta, timezone
from pathlib import Path
from zoneinfo import ZoneInfo

from export_signals import export as export_signals

GOFIN_HOME = Path(os.getenv("GOFIN_HOME", "/gofin"))
CONTROL_DIR = Path(os.getenv("CONTROL_DIR", "/control"))
MARKET = os.getenv("GOFIN_MARKET", "USA").strip() or "USA"
TZ = ZoneInfo(os.getenv("GOFIN_TZ", "America/New_York"))
RUN_TIME = dtime.fromisoformat(os.getenv("GOFIN_RUN_TIME", "16:45"))
RUN_ON_START = os.getenv("GOFIN_RUN_ON_START", "stale").lower()  # stale | always | never
MAX_BACKFILL_DAYS = 7  # GoFin keeps 7 days of shared metrics
POLL_SECONDS = 5
HEARTBEAT_SECONDS = 60  # the backend treats the runner as offline after a few missed beats
LOG_TAIL_LINES = 40

REQUEST_FILE = CONTROL_DIR / "run-request"
STATUS_FILE = CONTROL_DIR / "status.json"
EXPORT_FILE = CONTROL_DIR / "export" / "gofin_signals.json"
LOG_FILE = CONTROL_DIR / "logs" / "last-run.log"
PUBLISH_DIR = GOFIN_HOME / "publish"
SHARED_DB = GOFIN_HOME / "data" / MARKET / "shared" / "universe.db"


def utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def log(message: str) -> None:
    print(f"[gofin-runner] {message}", flush=True)


# ---------------------------------------------------------------- status file

_status: dict = {}


def write_status(**changes) -> None:
    _status.update(changes)
    _status["market"] = MARKET
    _status["heartbeatAt"] = utc_now()
    _status["updatedAt"] = utc_now()
    tmp = STATUS_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(_status, indent=2), encoding="utf-8")
    os.chmod(tmp, 0o666)
    tmp.replace(STATUS_FILE)


def load_previous_status() -> None:
    try:
        previous = json.loads(STATUS_FILE.read_text(encoding="utf-8"))
        if isinstance(previous, dict):
            _status.update(previous)
    except (OSError, ValueError):
        pass
    if _status.get("state") == "running":
        # The container stopped mid-run; that run is gone.
        _status.update(state="failed", message="Runner restarted during a run")


# ---------------------------------------------------------------- calendar

def last_completed_session(now: datetime) -> date:
    """Most recent weekday whose close (plus margin) has passed. Ignores market holidays."""
    day = now.date()
    if now.time() < RUN_TIME:
        day -= timedelta(days=1)
    while day.weekday() >= 5:
        day -= timedelta(days=1)
    return day


def next_scheduled_run(now: datetime) -> datetime:
    day = now.date()
    if now.time() >= RUN_TIME:
        day += timedelta(days=1)
    while day.weekday() >= 5:
        day += timedelta(days=1)
    return datetime.combine(day, RUN_TIME, tzinfo=TZ)


def weekdays_between(start: date, end: date) -> int:
    """Weekdays in (start, end]."""
    count, day = 0, start
    while day < end:
        day += timedelta(days=1)
        if day.weekday() < 5:
            count += 1
    return count


def data_as_of() -> date | None:
    if not SHARED_DB.exists():
        return None
    try:
        conn = sqlite3.connect(f"file:{SHARED_DB}?mode=ro", uri=True, timeout=30)
        try:
            value = conn.execute("SELECT MAX(as_of_date) FROM market_daily_metrics").fetchone()[0]
        finally:
            conn.close()
        return date.fromisoformat(value) if value else None
    except Exception:
        return None


def days_to_fetch(now: datetime) -> int:
    latest = data_as_of()
    if latest is None:
        return MAX_BACKFILL_DAYS
    missing = weekdays_between(latest, last_completed_session(now))
    return max(1, min(MAX_BACKFILL_DAYS, missing))


def is_stale(now: datetime) -> bool:
    latest = data_as_of()
    if latest is None or not (PUBLISH_DIR / "spa" / "nav.json").exists():
        return True
    return latest < last_completed_session(now)


# ---------------------------------------------------------------- run

def run_step(args: list[str], log_handle) -> int:
    cmd = [sys.executable, "-W", "ignore", "-m", "gofin", "--market", MARKET, *args]
    log_handle.write(f"\n$ {' '.join(cmd[1:])}\n")
    log_handle.flush()
    env = {**os.environ, "GOFIN_MARKET": MARKET, "PYTHONUNBUFFERED": "1"}
    proc = subprocess.run(cmd, cwd=GOFIN_HOME, stdout=log_handle, stderr=subprocess.STDOUT, env=env)
    return proc.returncode


def finalize_publish() -> None:
    """Same publish assembly GoFin's CI performs after build-nav."""
    spa_dir = PUBLISH_DIR / "spa"
    spa_dir.mkdir(parents=True, exist_ok=True)
    (PUBLISH_DIR / "index.html").write_text(
        '<meta http-equiv="refresh" content="0;url=/spa/">\n', encoding="utf-8"
    )
    for name in ("index.html", "router.js"):
        source = GOFIN_HOME / "spa" / name
        if source.exists():
            shutil.copyfile(source, spa_dir / name)


def tail(path: Path, lines: int) -> list[str]:
    try:
        content = path.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError:
        return []
    # yfinance chatter from GoFin's universe refresh probing candidate tickers
    noise = ("HTTP Error 404",)
    kept = [line for line in content
            if line.strip() and not line.startswith(noise) and "symbol may be delisted" not in line]
    return kept[-lines:]


def do_export() -> dict:
    summary = export_signals(GOFIN_HOME, MARKET, EXPORT_FILE)
    write_status(dataAsOf=summary["dataAsOf"], symbolCount=summary["symbolCount"],
                 exportedAt=utc_now())
    return summary


def do_run(trigger: str) -> None:
    now = datetime.now(TZ)
    days = days_to_fetch(now)
    started = utc_now()
    log(f"Run started ({trigger}), fetching {days} day(s)")
    write_status(state="running", trigger=trigger, startedAt=started, finishedAt=None,
                 exitCode=None, days=days, message=f"Fetching {days} day(s) of market data")

    LOG_FILE.parent.mkdir(parents=True, exist_ok=True)
    exit_code = 1
    message = ""
    try:
        with LOG_FILE.open("w", encoding="utf-8") as handle:
            handle.write(f"GoFin run {started} trigger={trigger} market={MARKET} days={days}\n")
            exit_code = run_step(["run", "--days", str(days)], handle)
            # Build pages even after a partial failure: GoFin still renders the radars that worked.
            nav_code = run_step(["build-nav"], handle)
            finalize_publish()
        summary = do_export()
        if exit_code == 0 and nav_code == 0:
            message = f"Updated {summary['symbolCount']} symbols through {summary['dataAsOf']}"
        else:
            failed = [line.strip() for line in tail(LOG_FILE, 200) if "failed" in line.lower()]
            message = "Some radars failed: " + "; ".join(failed[-3:]) if failed else "GoFin exited with an error"
            exit_code = exit_code or nav_code
    except Exception as exc:  # keep the runner alive whatever happens
        message = f"Runner error: {exc}"
        traceback.print_exc()

    write_status(state="succeeded" if exit_code == 0 else "failed", finishedAt=utc_now(),
                 exitCode=exit_code, message=message, logTail=tail(LOG_FILE, LOG_TAIL_LINES),
                 lastSuccessAt=utc_now() if exit_code == 0 else _status.get("lastSuccessAt"))
    log(f"Run finished: exit={exit_code} {message}")


def take_request() -> bool:
    if not REQUEST_FILE.exists():
        return False
    try:
        REQUEST_FILE.unlink()
    except OSError:
        pass
    return True


def main() -> None:
    if not (GOFIN_HOME / "gofin" / "cli.py").exists():
        log(f"GoFin source not found at {GOFIN_HOME}; set GOFIN_DIR in .env to your GoFin checkout")
    for directory in (CONTROL_DIR, CONTROL_DIR / "export", CONTROL_DIR / "logs"):
        directory.mkdir(parents=True, exist_ok=True)
        os.chmod(directory, 0o777)  # the backend runs as a non-root user and writes run-request

    load_previous_status()
    now = datetime.now(TZ)
    write_status(state=_status.get("state") or "idle",
                 nextScheduledRun=next_scheduled_run(now).isoformat())

    try:
        if (GOFIN_HOME / "data" / MARKET).exists():
            do_export()  # serve what already exists while any start-up run is going
    except Exception as exc:
        log(f"Initial export failed: {exc}")

    if RUN_ON_START == "always" or (RUN_ON_START == "stale" and is_stale(now)):
        do_run("startup")

    next_run = next_scheduled_run(datetime.now(TZ))
    write_status(nextScheduledRun=next_run.isoformat())
    log(f"Waiting; next scheduled run {next_run.isoformat()}")

    last_beat = 0.0
    while True:
        if time.monotonic() - last_beat >= HEARTBEAT_SECONDS:
            write_status(heartbeatAt=utc_now())
            last_beat = time.monotonic()
        now = datetime.now(TZ)
        trigger = None
        if take_request():
            trigger = "manual"
        elif now >= next_run:
            trigger = "schedule"
        if trigger:
            do_run(trigger)
            take_request()  # requests made during the run are satisfied by it
            next_run = next_scheduled_run(datetime.now(TZ))
            write_status(nextScheduledRun=next_run.isoformat())
        time.sleep(POLL_SECONDS)


if __name__ == "__main__":
    main()
