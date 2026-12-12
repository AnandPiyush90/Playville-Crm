#!/usr/bin/env bash
# Nightly MySQL backup for the production Docker deployment.
#
# Cron example (as the deploy user, runs at 02:30 server time):
#   30 2 * * * bash /docker/playville/deploy/backup-db.sh >> /home/deploy/backups/backup.log 2>&1
#
# Backups are written to BACKUP_DIR and pruned after KEEP_DAYS. Copy them off the server as well
# (for example with rclone or Hostinger's snapshot feature); a backup on the same disk does not
# survive the loss of the VPS.
set -euo pipefail

cd "$(dirname "$0")/.."

BACKUP_DIR="${BACKUP_DIR:-$HOME/backups/playville}"
KEEP_DAYS="${KEEP_DAYS:-14}"
# On the VPS, CI uploads docker-compose.prod.yml as docker-compose.yml, so plain `docker compose` is prod.
COMPOSE=(docker compose)

mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR"

target="$BACKUP_DIR/playville-$(date +%F-%H%M).sql.gz"

# MYSQL_PWD keeps the root password off the process list. --single-transaction gives a consistent
# InnoDB snapshot without locking tables while the app is running.
"${COMPOSE[@]}" exec -T db sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -u root --single-transaction --routines --triggers --events "$MYSQL_DATABASE"' \
  | gzip > "$target.partial"

mv "$target.partial" "$target"
chmod 600 "$target"

find "$BACKUP_DIR" -name 'playville-*.sql.gz' -mtime +"$KEEP_DAYS" -delete

echo "$(date -Is) backup written: $target ($(du -h "$target" | cut -f1))"
