# Deployment Guide: Hostinger VPS (Docker + GitHub Actions)

This guide deploys PlayVille CRM to a Hostinger VPS. The Spring Boot API is in this repository and
the Angular UI is in `playville-crm-ui`. It covers the one-time server setup, the CI/CD pipelines,
the first deployment, and day-to-day operations.

## 1. Architecture

```
                      Internet (only 80/443 open)
                                │
                     ┌──────────▼──────────┐
                     │ caddy (HTTPS, LE)   │  https://crm.example.com
                     └───┬─────────────┬───┘
               /api/*    │             │   everything else
            ┌────────────▼───┐   ┌─────▼─────────────┐
            │ app            │   │ web               │
            │ Spring Boot    │   │ nginx + Angular   │
            │ :8080 /api/v1  │   │ :8080 (static)    │
            └───────┬────────┘   └───────────────────┘
                    │
            ┌───────▼────────┐   phpmyadmin (optional, profile db-admin,
            │ db  MySQL 8.4  │   127.0.0.1:8081 via SSH tunnel only)
            │ volume         │
            │ mysql_data     │
            └────────────────┘
```

- **One domain** serves both the UI and the API. The UI calls the API with relative URLs
  (`/api/v1/...`), so the browser makes same-origin requests: no CORS and no UI code changes.
- All five services form one Docker Compose project named `playville`, the same project Docker
  Manager already shows. Only Caddy publishes ports to the internet. MySQL (`3307`), the API
  (`8080`) and phpMyAdmin (`8081`) are bound to `127.0.0.1`.
- Images are built on GitHub Actions and pushed to GitHub Container Registry (GHCR), so the VPS
  never runs Maven or npm. The VPS only pulls images.

| Repository | Pipeline on push to `main` | Image | Compose service |
| --- | --- | --- | --- |
| `Playville-Crm` | tests → image → deploy | `ghcr.io/anandpiyush90/playville-crm:<sha>` | `app` |
| `playville-crm-ui` | image (Angular prod build) → deploy | `ghcr.io/anandpiyush90/playville-crm-ui:<sha>` | `web` |

Each deploy job connects over SSH and runs `deploy/deploy.sh <app|web> <image>` on the VPS. The script:

1. takes a lock, so the two pipelines never deploy at the same time;
2. pulls the new image;
3. backs up MySQL (API deploys only, because Flyway migrations run at startup);
4. writes the image tag to `.env` and recreates only that service;
5. waits until the service is healthy, and otherwise **rolls back** to the previous image and fails the job;
6. starts or reloads Caddy, and removes images older than 14 days.

The backend pipeline also uploads `docker-compose.prod.yml` (saved as `docker-compose.yml`), the
`deploy/` scripts and `deploy/caddy/Caddyfile`. The VPS needs no git checkout and no GitHub source
access.

Resource limits (the plan needs at least 2 vCPU and 8 GB RAM, such as KVM 2):

| Service | Memory limit | CPU limit |
| --- | ---: | ---: |
| app (JVM heap max 2 GiB) | 3 GiB | 2.0 |
| db | 4 GiB | 1.5 |
| caddy | 256 MiB | unlimited |
| web | 128 MiB | unlimited |

On a smaller plan, lower `cpus`, `mem_limit` and `-Xmx` in `docker-compose.prod.yml`. Docker refuses
to start a container whose `cpus` value is higher than the VPS's vCPU count.

## 2. Inspect what is on the VPS today

Docker Manager currently runs a `playville` project with `playville-db-1` (`3307:3306`) and
`playville-phpmyadmin-1` (`8081:80`). Before you change anything, SSH in as root and record its state:

```bash
# Where Docker Manager keeps this project's compose file (normally /docker/playville)
docker inspect playville-db-1 --format '{{ index .Config.Labels "com.docker.compose.project.working_dir" }}'

# Published ports: 0.0.0.0 means reachable from the internet
docker ps --format 'table {{.Names}}\t{{.Ports}}'

# Volume holding the database: should be playville_mysql_data
docker inspect playville-db-1 --format '{{range .Mounts}}{{.Type}} {{.Name}} -> {{.Destination}}{{"\n"}}{{end}}'

# Credentials the database volume was initialised with
docker inspect playville-db-1 --format '{{range .Config.Env}}{{println .}}{{end}}' | grep MYSQL_

docker compose version   # --wait needs Compose v2.17 or newer
nproc; free -h; df -h
```

Act on the results:

- **If the ports show `0.0.0.0:3307` or `0.0.0.0:8081`, MySQL and phpMyAdmin are open to the
  internet.** Docker publishes ports with its own iptables rules, which bypass `ufw`. Close them now:
  `docker rm -f playville-phpmyadmin-1`. MySQL moves to a loopback-only port at the first deployment.
- **Volume:** if the database volume is not named `playville_mysql_data`, the new compose file
  would start an empty database. Set the volume's name in `docker-compose.prod.yml` before deploying:
  ```yaml
  volumes:
    mysql_data:
      name: <existing-volume-name>
      external: true
  ```
- **Credentials:** `MYSQL_*` values only take effect when a volume is first initialised. If the
  volume has data, `.env` must use the same `MYSQL_DATABASE`, `MYSQL_USER`, `MYSQL_PASSWORD` and
  `MYSQL_ROOT_PASSWORD` as the existing container.
- **Back up the existing database** before you change anything:
  ```bash
  docker exec playville-db-1 sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -u root --single-transaction --routines --triggers --events --all-databases' \
    | gzip > /root/playville-pre-cicd-$(date +%F).sql.gz
  cp -a /docker/playville /root/playville-docker-manager-backup   # the old compose file
  ```

## 3. One-time VPS setup

### 3.1 Deploy user and SSH key

CI should not log in as root. Create a `deploy` user that can run Docker:

```bash
adduser --disabled-password --gecos "" deploy
usermod -aG docker deploy
install -d -m 700 -o deploy -g deploy /home/deploy/.ssh
```

On your own machine, generate a key pair used only by CI:

```bash
ssh-keygen -t ed25519 -C "github-actions-playville" -f playville_deploy -N ""
```

Append `playville_deploy.pub` to `/home/deploy/.ssh/authorized_keys` on the VPS (owner `deploy`,
mode `600`). The private key `playville_deploy` becomes the `VPS_SSH_KEY` secret (section 4).
Check the login with `ssh -i playville_deploy deploy@<VPS_IP> docker ps`.

Pin the host key for CI by running `ssh-keyscan -H <VPS_IP>` from a machine you trust. Its output
becomes the optional `VPS_KNOWN_HOSTS` secret.

### 3.2 App folder

Use the folder Docker Manager already uses, so the panel keeps showing this project. Give it to
`deploy`:

```bash
mkdir -p /docker/playville/deploy/caddy
chown -R deploy:deploy /docker/playville
```

Remove the old Docker Manager `docker-compose.yml` from that folder (you backed it up in section 2).
The first backend deployment uploads the new one. **From now on, change the stack in git, not in
the Docker Manager editor:** every backend deployment overwrites `docker-compose.yml` and the
Caddyfile. Docker Manager is still fine for viewing status, logs and stats, and for restarts.

### 3.3 Production `.env`

As `deploy`, create `/docker/playville/.env` with `chmod 600`. Start from `.env.example` and set at least:

```dotenv
SPRING_PROFILES_ACTIVE=prod

MYSQL_DATABASE=playville                 # existing volume: must match it (section 2)
MYSQL_USER=playville
MYSQL_PASSWORD=...                       # strong, unique
MYSQL_ROOT_PASSWORD=...                  # strong, different

PLAYVILLE_IMAGE=ghcr.io/anandpiyush90/playville-crm:latest        # CI rewrites to the deployed SHA
PLAYVILLE_UI_IMAGE=ghcr.io/anandpiyush90/playville-crm-ui:latest  # CI rewrites to the deployed SHA

PLAYVILLE_DOMAIN=crm.example.com
PLAYVILLE_ACME_EMAIL=you@example.com
PLAYVILLE_FRONTEND_BASE_URL=https://crm.example.com
PLAYVILLE_PUBLIC_DISCLAIMER_URL=https://crm.example.com/public/disclaimer
PLAYVILLE_CORS_ALLOWED_ORIGINS=https://crm.example.com

PLAYVILLE_JWT_SECRET=...                 # openssl rand -base64 48
PLAYVILLE_EMAIL_ENCRYPTION_KEY=...       # openssl rand -base64 32 — never change after email settings are saved
SWAGGER_UI_ENABLED=false
```

Branch email (SMTP) settings are configured per branch in the app and stored encrypted with
`PLAYVILLE_EMAIL_ENCRYPTION_KEY`.

**Brand-new empty database only.** To create the first admin on first start, add these three lines.
Remove them after your first login:

```dotenv
PLAYVILLE_BOOTSTRAP_ADMIN_USERNAME=admin
PLAYVILLE_BOOTSTRAP_ADMIN_PASSWORD=...   # at least 12 characters
PLAYVILLE_BOOTSTRAP_ADMIN_EMAIL=you@example.com
```

### 3.4 DNS and firewall

1. In your domain's DNS, create an `A` record for `crm.example.com` pointing to the VPS IP. Wait
   until `nslookup crm.example.com` returns that IP. Caddy can only get a certificate once it does.
2. In hPanel → VPS → **Security → Firewall**, allow only TCP 22, TCP 80, TCP 443 and UDP 443. You
   can also enable `ufw` with the same rules.
3. Harden SSH in `/etc/ssh/sshd_config`: set `PasswordAuthentication no` and `PermitRootLogin
   prohibit-password` (add your own key first). Install `fail2ban` and `unattended-upgrades`.

### 3.5 Backups

```bash
crontab -e   # as deploy
30 2 * * * bash /docker/playville/deploy/backup-db.sh >> /home/deploy/backups/backup.log 2>&1
```

Run `mkdir -p /home/deploy/backups` first. The script keeps 14 days of dumps in
`~/backups/playville`. Every API deployment also takes a backup before it starts. Copy backups off
the VPS too (rclone to cloud storage, or Hostinger snapshots), and test a restore from time to time.

## 4. GitHub setup (both repositories)

1. **Read token for the VPS:** create a classic personal access token with only the
   `read:packages` scope. A fine-grained token or a machine account also works.
2. In **each** repository (`Playville-Crm` and `playville-crm-ui`), go to Settings → Environments,
   create an environment named `production` and add these secrets:

   | Secret | Value |
   | --- | --- |
   | `VPS_HOST` | VPS IP address or hostname |
   | `VPS_USER` | `deploy` |
   | `VPS_SSH_KEY` | contents of the private key `playville_deploy` |
   | `VPS_KNOWN_HOSTS` | output of `ssh-keyscan -H <VPS_IP>` (optional but recommended) |
   | `VPS_APP_DIR` | `/docker/playville` |
   | `GHCR_USERNAME` | your GitHub username |
   | `GHCR_READ_TOKEN` | the `read:packages` token |

   Optional: add yourself as a *required reviewer* on the environment, so each deployment waits
   for your approval.
3. Publishing uses the built-in `GITHUB_TOKEN`; nothing else is needed. If a push to GHCR fails
   with `permission_denied`, open the package's settings → *Manage Actions access* and give the
   repository write access.

## 5. First deployment

Do these steps in order. The UI pipeline uses `deploy.sh`, which the backend pipeline uploads.

1. **Backend:** merge to `main`, or run *Actions → CI/CD → Run workflow* in `Playville-Crm`. This
   uploads the compose and Caddy files, then starts `db` and `app`. The `db` container is recreated
   from the new compose file on the same volume, so expect a short database restart. The job ends
   with the warning *Caddy was not started* because the UI image doesn't exist yet. That is expected.
2. **UI:** run the workflow in `playville-crm-ui`. This starts `web`, then starts Caddy, which gets
   the Let's Encrypt certificate.
3. **Verify:**
   ```bash
   cd /docker/playville
   docker compose ps                       # app, web healthy; db, caddy running
   docker compose logs --tail=200 app      # Flyway validated / applied, "Started ..."
   docker compose logs --tail=50 caddy     # "certificate obtained successfully"
   ```
   Then open `https://crm.example.com`. Log in, refresh a deep link such as `/public/disclaimer`,
   run one read and one write, and request a password-reset email to check the links in it.

If the database came from the old GoDaddy server, restore it into `db` **before** step 1 (section 8).

## 6. Everyday workflow

- Push or merge to `main` in either repository. That service rebuilds and redeploys, and the other
  service is not touched.
- **Downtime:** the UI restarts in about a second. The API is unavailable while Spring Boot starts
  and Flyway runs, typically 30–90 seconds. Deploy during quiet hours. Zero-downtime would need two
  app replicas behind Caddy, which is not set up.
- **Failed deploys:** `deploy.sh` restores the previous image automatically and fails the job, and
  the logs appear in the job output. A Flyway migration that has already been applied is **not**
  undone. Restore from the pre-deploy backup if you need to.

### Manual rollback

```bash
cd /docker/playville
grep -E '^PLAYVILLE_(UI_)?IMAGE=' .env           # current tags
bash deploy/deploy.sh app ghcr.io/anandpiyush90/playville-crm:<previous-sha>
bash deploy/deploy.sh web ghcr.io/anandpiyush90/playville-crm-ui:<previous-sha>
```

Commit SHAs are listed in each repository's Actions history.

### Database access (phpMyAdmin)

```bash
cd /docker/playville && docker compose --profile db-admin up -d phpmyadmin
# on your machine:
ssh -L 8081:127.0.0.1:8081 deploy@<VPS_IP>   # then open http://localhost:8081
docker compose --profile db-admin stop phpmyadmin   # when done
```

## 7. Operations checklist

- `docker compose ps` shows `app` and `web` as *healthy*.
- `.env` has mode `600`. Never commit it, and never run `docker compose down -v` (it deletes the database).
- Container logs rotate automatically (5 × 10 MB per service).
- Watch `docker stats`, `free -h` and `df -h`. Old images are removed after 14 days, but backups grow.
- Caddy renews certificates automatically. Keep the `caddy_data` volume.
- Never change a port mapping to `0.0.0.0` (see section 2).

## 8. Migrating existing data from the old (GoDaddy) server

Migrate the whole database, including `flyway_schema_history`, never just selected tables. Rehearse
once before the real cutover.

1. On the old server, stop writes (maintenance mode). Note the latest successful Flyway version, then dump:
   ```bash
   set -o pipefail
   mysqldump --single-transaction --quick --routines --triggers --events --hex-blob \
     --default-character-set=utf8mb4 -u SOURCE_USER -p SOURCE_DB | gzip -1 > playville-prod.sql.gz
   gzip -t playville-prod.sql.gz && sha256sum playville-prod.sql.gz
   ```
2. Copy it over: `scp playville-prod.sql.gz deploy@<VPS_IP>:/home/deploy/`. Compare checksums.
3. On Hostinger, with `.env` in place and the compose file uploaded (or copied by hand from this
   repository as `docker-compose.yml`), start **only** the database. The app must not start before
   the import, because Flyway would build a fresh schema:
   ```bash
   cd /docker/playville && docker compose up -d db
   gzip -dc /home/deploy/playville-prod.sql.gz | docker compose exec -T db sh -c \
     'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --default-character-set=utf8mb4 -u root "$MYSQL_DATABASE"'
   docker compose exec -T db sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -u root "$MYSQL_DATABASE" \
     -e "SELECT version, success FROM flyway_schema_history ORDER BY installed_rank"'
   ```
4. Compare row counts for key tables (customers, purchases, check-ins, staff) with the old server.
   If `flyway_schema_history` is missing, stop. Work out the matching baseline version first; do not
   guess it, and do not run `flyway repair`.
5. Run the deployments in section 5. Flyway should validate the history and apply only pending
   migrations. Keep the old server read-only until the new one has been stable and a backup restore
   has been tested.
