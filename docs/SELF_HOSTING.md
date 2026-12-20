# Self-hosting StockPulse on your Mac

This setup replaces Railway: the whole stack runs on your own Mac, around the clock,
and only you can reach it, from any of your devices, through
[Tailscale](https://tailscale.com) (free for personal use). Nothing is opened to the
internet or your home network.

```
phone / laptop ──(Tailscale, HTTPS)──> Mac: tailscale serve ──> 127.0.0.1:3010 nginx (React build)
                                                                      └─ /api ──> backend :8181 ──> Postgres/Timescale, Redis
                                                                                   gofin runner, nightly db-backup
```

## 1. Start the stack

```bash
cp .env.example .env              # first time only: set APP_PASSWORD and APP_SESSION_SECRET
./scripts/selfhost.sh up          # builds the production frontend and starts everything
./scripts/selfhost.sh status
```

Open http://localhost:3010 on the Mac. It uses the same Docker volumes as the development
stack, so your existing data carries over. To go back to the hot-reload dev stack, run
`docker compose up -d`.

## 2. Keep the Mac awake and the stack running (one-time)

- **Docker Desktop → Settings → General:** turn on *Start Docker Desktop when you sign in
  to your computer*. Under *Resources*, give it at least 6 GB of memory.
- **Never sleep on power.** In *System Settings → Battery → Options* (or *Energy* on a
  desktop Mac), turn on *Prevent automatic sleeping on power adapter when the display is
  off*. From a terminal, `sudo pmset -c sleep 0` does the same. Let the display sleep: that's fine.
- **Desktop Macs:** also turn on *Start up automatically after a power failure*
  (`sudo pmset -a autorestart 1`).
- **After a reboot**, Docker Desktop starts only once you sign in, and FileVault
  requires that sign-in, so after a power cut or update restart, log in once. The
  containers then come back by themselves (`restart: unless-stopped`).
- Keep a MacBook plugged in and its lid open, or use clamshell mode with an external display.

## 3. Reach it from your phone and laptop

1. Install Tailscale on the Mac (https://tailscale.com/download/mac) and sign in.
2. Install Tailscale on your phone/laptop and sign in with the **same account**.
3. On the Mac: `./scripts/selfhost.sh share`. This publishes the site on your tailnet only,
   at an HTTPS address like `https://<mac-name>.<tailnet>.ts.net`. If Tailscale asks you to
   enable HTTPS certificates for your tailnet, accept.
4. Add that address to the allowed origins in `.env`, then run `./scripts/selfhost.sh up`:
   `APP_CORS_ORIGINS=http://localhost:3010,http://127.0.0.1:3010,https://<mac-name>.<tailnet>.ts.net`
   Without it, signing in from the Tailscale address fails with 403.
5. Open that address on any of your devices and sign in with `APP_PASSWORD`.

Your devices reach the site only while they're connected to Tailscale. To stop sharing,
run `tailscale serve reset`.

## 4. Backups

The `db-backup` container dumps the database into `./backups` once a day and keeps
14 days of dumps (`BACKUP_KEEP_DAYS`). `./scripts/selfhost.sh backup` takes one now. The data
lives only on this Mac, so copy `./backups` somewhere else as well, for example iCloud
Drive or an external disk.

To restore a dump (TimescaleDB needs its pre/post-restore steps):

```bash
docker exec -i stockpulse_db psql -U postgres -d stockpulse -c "SELECT timescaledb_pre_restore();"
docker exec -i stockpulse_db pg_restore -U postgres -d stockpulse --clean --if-exists < backups/stockpulse-YYYYMMDD-HHMM.dump
docker exec -i stockpulse_db psql -U postgres -d stockpulse -c "SELECT timescaledb_post_restore();"
```

## 5. Leaving Railway

1. If the Railway database has data you want, dump it first, using the connection
   string from Railway's Postgres service → *Connect*:
   `pg_dump -Fc "<railway DATABASE_URL>" > backups/railway.dump`. Then restore it as above.
2. In the Railway dashboard, delete the StockPulse services (or the whole project).
   Stopping them isn't enough to end the charges for volumes and the database.

## Updating

```bash
git pull
./scripts/selfhost.sh up
```

## Troubleshooting

| Symptom | Check |
|---|---|
| Site down | `./scripts/selfhost.sh status`; `./scripts/selfhost.sh logs stockpulse-java` |
| Can't reach it from the phone | Tailscale is connected on both devices; `tailscale serve status` on the Mac |
| Signed out on every visit | `APP_SESSION_SECRET` is set in `.env` (otherwise restarts sign you out) |
| Stack gone after a reboot | Sign in on the Mac; Docker Desktop's start-at-login setting |
