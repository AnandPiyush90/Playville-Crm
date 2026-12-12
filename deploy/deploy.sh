#!/usr/bin/env bash
# Deploys one service of the production stack to a new image. Called over SSH by both CI pipelines:
#   playville-crm     -> deploy.sh app ghcr.io/<owner>/playville-crm:<sha>
#   playville-crm-ui  -> deploy.sh web ghcr.io/<owner>/playville-crm-ui:<sha>
#
# Runs in the VPS app folder (the parent of this script), which holds .env and docker-compose.yml
# (CI uploads docker-compose.prod.yml under that name). Steps:
#   1. take a lock, so the two pipelines never deploy at the same time;
#   2. pull the new image before touching anything;
#   3. back up the database (app deploys only: they may run Flyway migrations);
#   4. record the image in .env and recreate the service, waiting until it is healthy;
#   5. if it does not become healthy, put the previous image back and fail the pipeline;
#   6. start/reload Caddy once both the API and UI images exist on this host.
set -euo pipefail

cd "$(dirname "$0")/.."

service="${1:?usage: deploy.sh <app|web> <image>}"
image="${2:?usage: deploy.sh <app|web> <image>}"

case "$service" in
  app) var=PLAYVILLE_IMAGE;    other_var=PLAYVILLE_UI_IMAGE ;;
  web) var=PLAYVILLE_UI_IMAGE; other_var=PLAYVILLE_IMAGE ;;
  *) echo "unknown service '$service' (expected app or web)" >&2; exit 2 ;;
esac

if [[ ! "$image" =~ ^[a-z0-9./_-]+:[A-Za-z0-9._-]+$ ]]; then
  echo "invalid image reference: $image" >&2
  exit 2
fi

[ -f .env ] || { echo ".env not found in $(pwd)" >&2; exit 1; }
[ -f docker-compose.yml ] || { echo "docker-compose.yml not found in $(pwd)" >&2; exit 1; }

exec 9>.deploy.lock
flock -w 600 9 || { echo "another deployment is still running" >&2; exit 1; }

env_value() { grep -E "^$1=" .env | tail -n 1 | cut -d= -f2- || true; }

set_env_value() {
  if grep -qE "^$1=" .env; then
    sed -i "s|^$1=.*|$1=$2|" .env
  else
    printf '%s=%s\n' "$1" "$2" >> .env
  fi
}

wait_up() { docker compose up -d --wait --wait-timeout 300 "$@"; }

previous="$(env_value "$var")"

# A variable in the shell overrides .env for Compose; keep it in step with .env from here on.
export "$var=$image"

echo "==> Pulling $image"
docker compose pull "$service"

# grep without -q: with pipefail, -q's early exit can SIGPIPE `docker compose ps` and fail the test.
if [ "$service" = app ] && docker compose ps --status running --services | grep -x db > /dev/null; then
  echo "==> Backing up the database before the app deployment"
  bash deploy/backup-db.sh
fi

set_env_value "$var" "$image"

echo "==> Starting $service"
if ! wait_up "$service"; then
  echo "!! $service did not become healthy; recent logs:" >&2
  docker compose logs --tail=150 "$service" >&2 || true
  if [ -n "$previous" ] && [ "$previous" != "$image" ]; then
    echo "!! Rolling back to $previous" >&2
    set_env_value "$var" "$previous"
    export "$var=$previous"
    wait_up "$service" || echo "!! rollback did not become healthy either; investigate now" >&2
  fi
  exit 1
fi

other_image="$(env_value "$other_var")"
if docker image inspect "$other_image" > /dev/null 2>&1; then
  echo "==> Starting/reloading Caddy"
  wait_up caddy
  docker compose exec -T caddy caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile
else
  echo "warning: $other_var ($other_image) is not on this host yet, so Caddy was not started." >&2
  echo "warning: run the other pipeline once; it will start Caddy." >&2
fi

# Keep two weeks of old images for manual rollback; drop the rest so the disk does not fill up.
docker image prune -af --filter "until=336h" > /dev/null || true

docker compose ps
echo "==> Deployed $service: $image"
