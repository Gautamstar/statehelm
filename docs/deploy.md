# Deploying Statehelm with Docker Compose

This guide covers running Statehelm locally, deploying the public demo behind a Cloudflare Tunnel, backing up PostgreSQL, upgrading, and verifying security settings before launch.

## Prerequisites

- Docker Engine with Docker Compose v2+
- A `.env` file copied from `.env.example`

```sh
cp .env.example .env
```

All container images in `Dockerfile`, `docker-compose.yml`, and `docker-compose.demo.yml` are pinned to exact versions (no `latest` tags).

## Local Run

The base `docker-compose.yml` starts three services:

- `postgres` (PostgreSQL 16.8) bound to `127.0.0.1:5433` on the host (avoiding port 5432 if another local Postgres is running)
- `app` (Statehelm Spring Boot JAR + Studio UI) bound to `127.0.0.1:8080`
- `prometheus` (Prometheus 3.2.1) bound to `127.0.0.1:9090`, scraping `app:8080/actuator/prometheus`

Start the stack:

```sh
docker compose up -d --build
```

If `ui/` has not been built or you want a backend-only image, pass `BUILD_UI=false`:

```sh
BUILD_UI=false docker compose up -d --build
```

Check health and endpoints:

- App health: `http://127.0.0.1:8080/actuator/health`
- Studio UI: `http://127.0.0.1:8080/`
- AWS Step Functions RPC endpoint: `http://127.0.0.1:8080/` (`POST`, `X-Amz-Target: AWSStepFunctions.<Action>`)
- Prometheus: `http://127.0.0.1:9090`

Stop the stack (preserving the `pgdata` volume):

```sh
docker compose down
```

## Public Demo Run (Cloudflare Tunnel)

The `docker-compose.demo.yml` overlay layers on top of `docker-compose.yml`:

- Sets `STATEHELM_DEMO_ENABLED=true` (`statehelm.demo.enabled=true`)
- Sets `STATEHELM_BIND_ADDRESS=0.0.0.0` so `cloudflared` and `prometheus` reach `app:8080` on the internal Docker network
- Forces `STATEHELM_AUTH_MODE=DEV_BYPASS` with `STATEHELM_DEMO_ALLOW_ANONYMOUS=true` (the Studio UI has no SigV4 credentials, so the demo is anonymous by design; the demo guards protect it), forces `STATEHELM_TARGETS_ALLOW_PRIVATE_ADDRESSES=false`, and disables SQS
- Removes all host port mappings for `postgres`, `prometheus`, and `app` so `cloudflared` is the only ingress path
- Applies CPU and memory limits to `app` (default `1.0` CPU, `512M` memory)
- Adds `cloudflared` (`tunnel --no-autoupdate run`) using `TUNNEL_TOKEN`

Configure `.env` for demo mode (set a strong `STATEHELM_DB_PASSWORD` and `TUNNEL_TOKEN`; the overlay sets the auth mode itself), then start:

```sh
docker compose -f docker-compose.yml -f docker-compose.demo.yml up -d --build
```

Verify no ports are published on the host:

```sh
docker compose -f docker-compose.yml -f docker-compose.demo.yml ps
```

The `PORTS` column should show no host bindings (`0.0.0.0:...` or `127.0.0.1:...`).

## Creating a Cloudflare Tunnel and Setting `TUNNEL_TOKEN`

These steps require a Cloudflare account with a domain managed by Cloudflare DNS (cannot be verified offline).

1. Sign in to the Cloudflare Zero Trust dashboard and go to **Networks > Tunnels**.
2. Click **Create a tunnel**, select **Cloudflared**, give the tunnel a name (for example `statehelm-demo`), and click **Save tunnel**.
3. On the **Install and run a connector** page, copy the token from the `cloudflared service install <TOKEN>` command. Do not run the host install command; Docker will run `cloudflared`.
4. Add the token to your `.env` file on the server (never commit `.env`):
   ```sh
   TUNNEL_TOKEN=eyJhIjoi...
   ```
5. Click **Next** to open the **Public Hostname** tab and add a route:
   - **Subdomain / Domain**: choose the public hostname (for example `demo.statehelm.dev`)
   - **Service Type**: `HTTP`
   - **URL**: `app:8080`
6. Save the tunnel. Cloudflare creates the DNS CNAME record automatically.
7. Start the demo stack with `docker compose -f docker-compose.yml -f docker-compose.demo.yml up -d --build` and confirm the tunnel status shows **Healthy** in the Cloudflare dashboard.

Cloudflare forwards the client IP in the `CF-Connecting-IP` header, which Statehelm demo mode uses for per-client rate limiting.

## Backing Up and Restoring `pgdata`

### Logical backup with `pg_dump` (recommended while running)

```sh
mkdir -p backups
docker compose exec -T postgres \
  pg_dump -U "${STATEHELM_DB_USER:-statehelm}" -d "${POSTGRES_DB:-statehelm}" -Fc \
  > "backups/statehelm-$(date -u +%Y%m%dT%H%M%SZ).dump"
```

Restore from a `.dump` file (stop `app` first to avoid concurrent writes):

```sh
docker compose stop app
docker compose exec -T postgres \
  pg_restore -U "${STATEHELM_DB_USER:-statehelm}" -d "${POSTGRES_DB:-statehelm}" --clean --if-exists \
  < backups/statehelm-YYYYMMDDTHHMMSSZ.dump
docker compose start app
```

### Offline volume archive (full `pgdata` directory)

Stop the stack first so PostgreSQL files are consistent:

```sh
docker compose stop app postgres
docker run --rm \
  -v "$(docker compose config --format json | jq -r '.volumes.pgdata.name'):/data:ro" \
  -v "$(pwd)/backups:/backup" \
  alpine:3.21 tar czf "/backup/pgdata-$(date -u +%Y%m%dT%H%M%SZ).tar.gz" -C /data .
docker compose start postgres app
```

## Upgrading

1. Back up PostgreSQL using `pg_dump` (see above).
2. Pull the new revision of the repository:
   ```sh
   git pull --ff-only
   ```
3. Rebuild and recreate the containers:
   ```sh
   # Local
   docker compose up -d --build

   # Demo
   docker compose -f docker-compose.yml -f docker-compose.demo.yml up -d --build
   ```
4. Flyway runs pending SQL migrations automatically at application startup before the engine begins claiming jobs. Watch startup logs and confirm `/actuator/health` reports `UP`:
   ```sh
   docker compose logs -f app
   docker compose exec app wget -qO- http://127.0.0.1:8080/actuator/health
   ```
5. If an upgrade fails, check out the previous Git commit, restore the `pg_dump` backup taken in step 1 if a migration ran, and re-run `docker compose up -d --build`.

## Pre-Launch Security Checklist

Complete every item before pointing a public hostname at the demo stack:

- [ ] **Auth mode:** for a non-demo public instance, `STATEHELM_AUTH_MODE=SIGV4` and `DEV_BYPASS` appears nowhere. For the public demo, `docker-compose.demo.yml` runs `DEV_BYPASS` with `STATEHELM_DEMO_ALLOW_ANONYMOUS=true`; that is safe only with `STATEHELM_DEMO_ENABLED=true` and the Cloudflare Tunnel as the only way in (no published host ports).
- [ ] **Demo mode enabled:** `STATEHELM_DEMO_ENABLED=true` is active in the `app` container and startup logs confirm demo guards and example seeding ran.
- [ ] **No exposed DB or internal ports:** `docker compose -f docker-compose.yml -f docker-compose.demo.yml config` shows no `ports:` entries on `postgres`, `prometheus`, or `app`, and `ss -tulpn` (or `lsof -iTCP -sTCP:LISTEN`) on the host confirms ports 5432, 5433, 8080, and 9090 are not listening on public interfaces.
- [ ] **Rate limits active:** Demo mode per-client rate limits (keyed on `CF-Connecting-IP`) and execution/input size caps are enabled. Verify with rapid requests that excess calls return `429`.
- [ ] **SSRF guard locked:** `STATEHELM_TARGETS_ALLOW_PRIVATE_ADDRESSES` is `false` (default). Verify requests targeting `http://169.254.169.254` or `http://127.0.0.1` fail safely with `States.TaskFailed`.
- [ ] **SQS disabled:** `STATEHELM_SQS_ENABLED=false`.
- [ ] **Secrets hygiene:** `STATEHELM_DB_PASSWORD` is a strong generated password, `TUNNEL_TOKEN` is stored only in `.env` with `chmod 600 .env`, and `.env` is not tracked by Git.
- [ ] **Resource limits:** `app` has CPU and memory limits configured in `docker-compose.demo.yml` and runs as the non-root `statehelm` user.
