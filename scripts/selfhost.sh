#!/usr/bin/env bash
# Run StockPulse 24/7 on this machine. See docs/SELF_HOSTING.md.
#
#   ./scripts/selfhost.sh up       build and start (or update) the self-hosted stack
#   ./scripts/selfhost.sh down     stop it (data is kept)
#   ./scripts/selfhost.sh status   containers, health, Tailscale URL, sleep settings
#   ./scripts/selfhost.sh logs [service]
#   ./scripts/selfhost.sh backup   take a database backup now
#   ./scripts/selfhost.sh share    publish the site to your tailnet with Tailscale Serve
set -euo pipefail

cd "$(dirname "$0")/.."
COMPOSE=(docker compose -f docker-compose.yml -f docker-compose.selfhost.yml)

tailscale_cli() {
  if command -v tailscale >/dev/null 2>&1; then
    tailscale "$@"
  elif [ -x /Applications/Tailscale.app/Contents/MacOS/Tailscale ]; then
    /Applications/Tailscale.app/Contents/MacOS/Tailscale "$@"
  else
    return 127
  fi
}

case "${1:-status}" in
  up)
    if [ ! -f .env ]; then
      echo "No .env found. Copy .env.example to .env and set APP_PASSWORD / APP_SESSION_SECRET first." >&2
      exit 1
    fi
    mkdir -p backups
    "${COMPOSE[@]}" up -d --build --remove-orphans
    echo
    echo "StockPulse is starting: http://localhost:3010 (backend takes ~30s to become healthy)"
    echo "Remote access: ./scripts/selfhost.sh share"
    ;;
  down)
    "${COMPOSE[@]}" down
    ;;
  logs)
    shift
    "${COMPOSE[@]}" logs -f --tail=100 "$@"
    ;;
  backup)
    mkdir -p backups
    file="backups/stockpulse-$(date +%Y%m%d-%H%M)-manual.dump"
    docker exec stockpulse_db pg_dump -U postgres -Fc stockpulse > "$file"
    echo "Wrote $file ($(du -h "$file" | cut -f1))"
    ;;
  share)
    if ! tailscale_cli status >/dev/null 2>&1; then
      echo "Tailscale isn't installed or signed in. Install it from https://tailscale.com/download/mac," >&2
      echo "sign in, then run this again." >&2
      exit 1
    fi
    # HTTPS on your tailnet only (not the public internet), proxied to the local site.
    tailscale_cli serve --bg 3010
    tailscale_cli serve status
    ;;
  status)
    "${COMPOSE[@]}" ps --format 'table {{.Name}}\t{{.Status}}\t{{.Ports}}'
    echo
    if curl -fsS -o /dev/null --max-time 3 http://localhost:3010/; then
      echo "Site:      http://localhost:3010  (up)"
    else
      echo "Site:      http://localhost:3010  (NOT responding)"
    fi
    if tailscale_cli serve status >/dev/null 2>&1; then
      echo "Tailscale: $(tailscale_cli serve status 2>/dev/null | grep -m1 -o 'https://[^ ]*' || echo 'signed in, not serving; run: ./scripts/selfhost.sh share')"
    else
      echo "Tailscale: not installed or not signed in"
    fi
    latest=$(ls -t backups/stockpulse-*.dump 2>/dev/null | head -1 || true)
    echo "Backup:    ${latest:-none yet}"
    if command -v pmset >/dev/null 2>&1; then
      sleep_ac=$(pmset -g custom 2>/dev/null | awk '/AC Power/{ac=1} ac && $1=="sleep"{print $2; exit}')
      echo "Mac sleep on power adapter: ${sleep_ac:-unknown} (0 = never; see docs/SELF_HOSTING.md)"
    fi
    ;;
  *)
    sed -n '2,10p' "$0"
    exit 1
    ;;
esac
