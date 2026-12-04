# Docker Deployment Guide: Hostinger VPS

This guide deploys the Playville CRM Spring Boot API and its MySQL database to
a Hostinger VPS with 4 vCPU and 16 GB RAM. It uses the repository's Docker
Compose configuration and the existing GitHub Actions workflow. The API listens
on port `8080` with the `/api/v1` context path. Put a reverse proxy in front of
it for a production domain and HTTPS.

## Resource allocation

Compose applies these maximum container limits:

| Service | Memory limit | CPU limit | JVM heap |
| --- | ---: | ---: | ---: |
| Spring Boot app | 3 GiB | 2.0 CPUs | 2 GiB max |
| MySQL | 4 GiB | 1.5 CPUs | N/A |
| Caddy (HTTPS) | 256 MiB | unlimited | N/A |

These limits assume a plan with at least 2 vCPUs and 8 GB RAM (for example
Hostinger KVM 2 or larger). Docker refuses to start a container whose `cpus`
value exceeds the VPS's vCPU count, so on a smaller plan reduce `cpus` and
`mem_limit` in `docker-compose.prod.yml` (and `-Xmx` in `JAVA_TOOL_OPTIONS`).

The limits total about 7.25 GiB, leaving capacity for Ubuntu, Docker,
monitoring, and short-lived maintenance tasks. CPU limits are ceilings, not
reserved CPU. The Compose limits are the settings that control containers at
runtime; Maven settings do not control the packaged application's JVM.

## 1. Prepare the VPS

- Use a supported Ubuntu LTS image and a non-root sudo user.
- Point the intended domain's DNS record to the VPS IP address.
- Ensure Docker Engine and the Docker Compose plugin are available. Hostinger's
  Docker Manager can be used to inspect/manage Docker, but the GitHub Actions
  deployment below requires SSH access and the `docker compose` CLI against the
  same Docker Engine.
- Allow SSH and HTTP/HTTPS in the VPS firewall. Do not open MySQL port `3306`;
  the host's `3307` mapping is bound to loopback, and the app reaches the
  database over the private Compose network.

Verify Docker and inspect available host resources:

```bash
docker --version
docker compose version
free -h
df -h
```

Swap is not required for this 16 GB VPS. A small 2 GB swap file can be used as
an emergency buffer, but it is not a substitute for investigating sustained
memory pressure.

## 2. Configure production secrets

Clone the repository on the VPS and create the environment file:

```bash
sudo mkdir -p /home/deploy/apps
sudo chown deploy:deploy /home/deploy/apps
git clone https://github.com/AnandPiyush90/Playville-Crm.git /home/deploy/apps/playville-crm
cd /home/deploy/apps/playville-crm
cp .env.example .env
nano .env
chmod 600 .env
```

Replace all sample credentials with unique production values. Never reuse
development values in production. At minimum set:

```dotenv
COMPOSE_FILE=docker-compose.prod.yml   # makes every `docker compose` command below use the production file
SPRING_PROFILES_ACTIVE=prod
MYSQL_DATABASE=playville
MYSQL_PASSWORD=...                     # strong, unique
MYSQL_ROOT_PASSWORD=...                # strong, different from MYSQL_PASSWORD
PLAYVILLE_JWT_SECRET=...               # openssl rand -base64 48
PLAYVILLE_EMAIL_ENCRYPTION_KEY=...     # openssl rand -base64 32 (never change it after branch email settings are saved)
PLAYVILLE_IMAGE=ghcr.io/anandpiyush90/playville-crm:latest   # CI rewrites this to the exact commit on each deploy
PLAYVILLE_FRONTEND_BASE_URL=https://crm.playville.in
PLAYVILLE_PUBLIC_DISCLAIMER_URL=https://crm.playville.in/public/disclaimer
PLAYVILLE_CORS_ALLOWED_ORIGINS=https://crm.playville.in
PLAYVILLE_API_DOMAIN=api.playville.in
PLAYVILLE_ACME_EMAIL=you@playville.in
```

**Brand-new empty database only.** Flyway creates the branches but no staff
accounts. To create the first admin, also set these before the first start,
then delete them from `.env` after you have logged in (they are ignored once
any staff account exists):

```dotenv
PLAYVILLE_BOOTSTRAP_ADMIN_USERNAME=admin
PLAYVILLE_BOOTSTRAP_ADMIN_PASSWORD=...  # at least 12 characters
PLAYVILLE_BOOTSTRAP_ADMIN_EMAIL=you@playville.in
```

Log in to GHCR on the VPS once so it can pull the private image:
`echo "$GHCR_READ_TOKEN" | docker login ghcr.io -u <github-user> --password-stdin`.

Keep `.env` private and never commit it. The CI/CD deploy job always uses
`docker-compose.prod.yml` explicitly.

Configure `PLAYVILLE_DOCKER_SMTP_HOST` and `PLAYVILLE_DOCKER_SMTP_PORT` for a
real email provider, along with `PLAYVILLE_SMTP_USERNAME`,
`PLAYVILLE_SMTP_PASSWORD`, `PLAYVILLE_SMTP_AUTH`, and
`PLAYVILLE_SMTP_STARTTLS`. The bundled Mailpit service is a development/test
mail sink, not an email delivery service. Its host SMTP and web UI ports are
bound to loopback only and are not publicly accessible. Also set the production
frontend URLs and origins:

```dotenv
PLAYVILLE_FRONTEND_BASE_URL=https://your-domain.example
PLAYVILLE_PUBLIC_DISCLAIMER_URL=https://your-domain.example/public/disclaimer
PLAYVILLE_CORS_ALLOWED_ORIGINS=https://your-domain.example
```

The Compose configuration activates the `prod` Spring profile, connects the
application to MySQL at `db:3306`, and runs Flyway migrations when the app
starts. If this is a new empty installation, start the database first and then
the app. If bringing over the live GoDaddy database, follow the migration steps
below before starting the app.

### Migrate existing GoDaddy data

Migrate the complete application database, including its tables, indexes,
foreign keys, routines/triggers where used, and `flyway_schema_history`. Avoid
copying only customer rows: CRM records depend on related branches, staff,
packages, purchases, check-ins, and other linked tables. Do a rehearsal restore
before the production cutover if possible.

1. Record the source MySQL version and database name. Check whether
  `flyway_schema_history` exists and note the latest successful migration.
  Take a normal backup first. For the final cutover, put the old application
  into maintenance/read-only mode or stop writes so the dump is consistent.
  `--single-transaction` gives a consistent snapshot for InnoDB tables; it
  does not protect writes to non-transactional tables.
2. On the GoDaddy VPS, create a full logical dump. Replace the database name
  and user with the actual source values. `-p` prompts for the password; do
  not put passwords directly in the command or commit a dump to Git.

  ```bash
  set -o pipefail
  mysqldump --single-transaction --quick --routines --triggers --events \
    --hex-blob --default-character-set=utf8mb4 \
    -u SOURCE_DB_USER -p SOURCE_DB_NAME \
    | gzip -1 > playville-prod.sql.gz
  gzip -t playville-prod.sql.gz
  sha256sum playville-prod.sql.gz
  ```

  If the source database is in Docker, run `mysqldump` inside its MySQL
  container and write the output to a file on the VPS. Do not expose MySQL to
  the internet just to transfer the data.
3. Copy the compressed dump to the Hostinger VPS over SSH and verify its
  checksum against the source:

  ```bash
  scp playville-prod.sql.gz deploy@HOSTINGER_HOST:/home/deploy/
  sha256sum /home/deploy/playville-prod.sql.gz
  ```
4. On Hostinger, set the production database name and credentials in `.env`
  before the first database start. Then start **only MySQL**. Do not start the
  app yet: Flyway runs at app startup and must see the restored database, not
  an empty schema.

  ```bash
  cd /home/deploy/apps/playville-crm
  docker compose up -d db
  docker compose ps db
  ```

  This must be a fresh `mysql_data` volume. The MySQL image applies
  `MYSQL_DATABASE` only when initializing an empty volume; changing that value
  does not rename or reset an existing database. Do not delete a volume that
  contains data you need.
5. Import the dump into the configured target database. This dump command omits
  `--databases`, so the import command explicitly selects the target database.

  ```bash
  gzip -dc /home/deploy/playville-prod.sql.gz \
    | docker compose exec -T db sh -c \
     'exec mysql --default-character-set=utf8mb4 -u root -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE"'
  ```

6. Check that the imported business records and Flyway metadata are present.
  Compare counts for important tables on both servers, such as customers,
  children, purchases, check-ins, and staff. Verify that the latest successful
  Flyway version matches what was recorded on GoDaddy. The specific table names
  depend on the source schema.

  ```bash
  docker compose exec -T db sh -c \
    'exec mysql -u root -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE" -e "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank"'
  ```

  If the source has no `flyway_schema_history` table, stop here and determine
  the exact migration version represented by its schema before starting the
  app. This project's default baseline version is `0`; applying it blindly to
  an already populated schema can make Flyway rerun V1 and fail on tables that
  already exist. Do not delete Flyway history, run `flyway repair`, or guess a
  baseline version to get past an error.
7. Start the app only after the import and checks succeed:

  ```bash
  docker compose up -d app
  docker compose logs --tail=200 app
  ```

  Confirm Flyway validates the existing history and applies only pending
  migrations. Test login and representative read/write workflows against the
  new server before moving production traffic. If validation reports a
  checksum or schema error, stop the app and investigate before changing the
  history table or allowing writes on the new server.
8. For cutover, keep the old server available but stop writes to it. Switch the
  production proxy/DNS to Hostinger after smoke tests pass. Retain the verified
  dump and old VPS until the new server has been stable and backups have been
  tested. Do not run both copies as writable production systems.

For the ordinary empty-database setup, initialize MySQL and then start the app:

```bash
docker compose up -d db
docker compose up -d app
docker compose ps
```

## 3. Configure GitHub Actions deployment

The workflow in `.github/workflows/ci-cd.yml` runs tests, builds and publishes
the image to GitHub Container Registry (GHCR), then pulls and restarts the app
over SSH. Builds run on GitHub Actions, so deployment does not consume VPS CPU
and memory for Maven or image compilation.

Create a GitHub environment named `production` and add these environment
secrets:

- `VPS_HOST`: VPS hostname or IP address.
- `VPS_USER`: non-root SSH user that can run Docker without `sudo`.
- `VPS_SSH_KEY`: private Ed25519 key; its public key must be in that user's
  `~/.ssh/authorized_keys`.
- `VPS_APP_DIR`: absolute checkout path, such as
  `/home/deploy/apps/playville-crm`.
- `GHCR_USERNAME`: GitHub username or machine-account username.
- `GHCR_READ_TOKEN`: token with read-only access to the GHCR package.

The workflow's `GITHUB_TOKEN` publishes the image. `GHCR_READ_TOKEN` is used
only by the VPS to pull the private image. Do not put either token in `.env` or
commit it to the repository.

Before the first deployment, confirm the checkout, `.env`, and database exist
on the VPS. Push to `main` or run the workflow manually. The workflow deploys
the immutable commit-tagged image and updates only the app container; it does
not recreate MySQL or remove its data volume.

If using Docker Manager to inspect or manage the stack, make sure it points at
this same Compose project and Docker Engine. Avoid creating a second copy of
the stack from the panel, and do not remove the `mysql_data` volume.

## 4. Build and start manually

The VPS has enough capacity for a manual image build, though CI is preferred
because it runs tests before publishing the image:

```bash
docker compose build --pull app
docker compose up -d
docker compose ps
docker compose logs -f app
```

Wait for Spring Boot to report that it has started. Check the API documentation
endpoint locally on the VPS:

```bash
curl -i http://127.0.0.1:8080/api/v1/swagger-ui.html
```

The endpoint may redirect to Swagger UI. The login endpoint is
`/api/v1/auth/login`.

## 5. Updates, backup, and rollback

The GitHub Actions workflow updates the app after a successful build. For a
manual source deployment:

```bash
git pull --ff-only
docker compose build --pull app
docker compose up -d app
docker compose logs --tail=200 app
```

Back up the database before migrations or significant releases, and schedule a
nightly backup with cron:

```bash
bash deploy/backup-db.sh                      # one-off backup to ~/backups/playville
crontab -e
# add:
30 2 * * * bash /home/deploy/apps/playville-crm/deploy/backup-db.sh >> /home/deploy/backups/backup.log 2>&1
```

The script keeps 14 days of compressed dumps (`KEEP_DAYS`). Copy them off the
VPS as well (rclone to cloud storage, or Hostinger snapshots), and test a
restore periodically:

```bash
gunzip -c ~/backups/playville/playville-YYYY-MM-DD-HHMM.sql.gz \
  | docker compose exec -T db sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -u root "$MYSQL_DATABASE"'
```

MySQL data is stored in the `mysql_data` Docker volume. Never run
`docker compose down -v` on a live installation; it deletes that data.

To roll back the app to a previously published commit image, use its commit
SHA as the image tag:

```bash
export PLAYVILLE_IMAGE=ghcr.io/anandpiyush90/playville-crm:PREVIOUS_COMMIT_SHA
docker compose pull app
docker compose up -d app
```

If a migration has already changed the schema, restore the database backup and
follow the migration's rollback procedure before reverting application code.

## 6. Reverse proxy and HTTPS

`docker-compose.prod.yml` includes a Caddy service (`deploy/Caddyfile`) that
terminates HTTPS, obtains and renews Let's Encrypt certificates automatically,
redirects HTTP to HTTPS, and forwards requests to the app over the internal
Docker network. The app and database ports stay bound to `127.0.0.1`.

1. Create a DNS `A` record for the API hostname (for example
   `api.playville.in`) pointing at the VPS public IP, and wait for it to resolve.
2. Set in `.env`:

   ```dotenv
   PLAYVILLE_API_DOMAIN=api.playville.in
   PLAYVILLE_ACME_EMAIL=you@playville.in
   PLAYVILLE_CORS_ALLOWED_ORIGINS=https://crm.playville.in
   ```

   The frontend must call `https://api.playville.in/api/v1`. CORS must list the
   exact frontend origin; never use a wildcard origin with credentials.
3. Allow only SSH, HTTP and HTTPS through the firewall, then start everything:

   ```bash
   sudo ufw allow OpenSSH
   sudo ufw allow 80/tcp
   sudo ufw allow 443/tcp
   sudo ufw allow 443/udp
   sudo ufw enable
   docker compose up -d
   docker compose logs --tail=100 caddy
   ```

Docker publishes ports with its own iptables rules, which bypass `ufw`. That
is why every port except Caddy's `80`/`443` is bound to `127.0.0.1` in the
compose file; keep it that way.

Caddy replaces any client-supplied `X-Forwarded-For` header with the real
client IP, and the app (`server.forward-headers-strategy=native`) only trusts
that header from internal Docker addresses. Login lockout, rate limiting and
audit logs therefore see the real client IP.

Also harden the VPS itself: SSH keys only (`PasswordAuthentication no`,
`PermitRootLogin no` in `/etc/ssh/sshd_config`), `fail2ban` for SSH, and
`unattended-upgrades` for security patches.

## 7. Operations checklist

- Keep `.env` permissions at `600` and restrict SSH access.
- Confirm `docker compose ps` reports the app (`healthy`), database, and Caddy as running.
- Container logs rotate automatically (5 × 10 MB per service).
- Check `docker compose logs --tail=200 app` after each deployment.
- Confirm Flyway completed without validation errors.
- Test login and an authenticated API request over HTTPS.
- Schedule off-server backups of MySQL and periodically test a restore.
- Monitor `docker stats`, `free -h`, and disk usage, including old Docker images
  and database backups.
- If the app approaches its 3 GiB limit or the host sustains swap pressure,
  inspect heap, database, and workload usage before increasing limits.