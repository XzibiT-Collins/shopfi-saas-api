# Deploy kit (DEPLOY-01)

Runs the whole app on one Linux server with Docker: Postgres, Redis, the API and the web app. Every container
restarts by itself after a crash, a Docker restart or a reboot. The database is backed up every night, kept on the
server for 7 days and uploaded **encrypted** to Google Drive for 30 days.

## First time (about 15 minutes)

1. Install Docker Engine with the Compose plugin (https://docs.docker.com/engine/install/ubuntu/) and add your user
   to the `docker` group (`sudo usermod -aG docker $USER`, then log in again).
2. Put both repos side by side:
   ```
   mkdir -p /opt/app && cd /opt/app
   git clone <api repo url> backend
   git clone <web repo url> frontend
   cd backend/deploy
   ```
3. `make init`, then fill in `deploy.env`, `backend.env` and `frontend.env` (`make check` says what is missing).
   Generate secrets with `openssl rand -base64 48`. **Keep `BILLING_ENCRYPTION_KEY`, `BILLING_CARD_FINGERPRINT_KEY`,
   `BACKUP_PASSPHRASE` and `BACKUP_SALT` in your password manager**: without them stored payment keys and the Drive
   backups cannot be read, and they must never change once real stores exist.
4. `make up`: builds and starts everything and waits until the API answers.
5. `make gdrive-setup`: links the Google account that should hold the backups (one time; follow the prompts).
6. `make install`: starts Docker at boot and schedules the nightly backup (asks for sudo).
7. `make backup` once and check `make backups` lists it on Google Drive.

The web app listens on `127.0.0.1:3000` and the API on `127.0.0.1:8080`. Put nginx (or Caddy) in front with HTTPS for
`<base domain>`, `*.<base domain>` (needs a wildcard certificate: DNS challenge) and `api.<base domain>`, and pass the
`Host` and `X-Forwarded-*` headers.

## Every day

| Command | What it does |
|---|---|
| `make status` | what is running, the last backups, the next scheduled backup |
| `make logs S=backend` | follow one service's logs (`frontend`, `postgres`, `redis`) |
| `make update` | pull main of both repos, back up, rebuild and restart |
| `make restart S=backend` | restart one service |
| `make backup` / `make backups` | back up now / list backups (server and Drive) |
| `make backup-status` | when the nightly backup last ran and its output |
| `make restore FILE=<name>.dump` | replace the database with a backup (takes a safety copy first; fetches from Drive if needed) |
| `make down` | stop everything (data is kept in Docker volumes) |
| `make psql` | database shell |

## How the pieces work

- `docker-compose.yml`: the four services, `restart: unless-stopped`; data in the `postgres_data` and `redis_data`
  volumes. Postgres and Redis are not published outside Docker.
- `scripts/backup.sh`: `pg_dump -Fc` of the whole database (every store's schema), checked by reading it back, then
  `rclone copy` to the encrypted `backup:` remote (Google Drive folder `BACKUP_FOLDER`, scope `drive.file`, so rclone
  only sees its own files). Old copies are pruned on both sides.
- `scripts/restore.sh`: safety dump, stop API and web, recreate the database, `pg_restore`, start again.
- rclone runs in a container, so the server only needs Docker. Its config (Google token + encrypted remote) is in
  `deploy/rclone/`, mode 600, never committed.
- To read a Drive backup on another machine: install rclone, create the same two remotes (`gdrive`, then `backup` as
  crypt with the same passphrase and salt) and `rclone copy backup:<name>.dump .`.

## CI/CD (CICD-01)

Both repos run GitHub Actions on every pull request and every push to `main`:

- **API** (`.github/workflows/ci.yml`): the full test suite in 4 batches against real PostgreSQL 16 and Redis 7 (fails on any
  failed *or skipped* test), the brand check, a build of the production image, and a syntax check of these scripts.
- **Web** (`.github/workflows/ci.yml`): lint, type check, unit tests, production build, the Playwright suite and a build of
  the production image.

When a push to `main` passes, job `deploy` connects to the server over SSH and deploys **exactly that commit** of that
repo (`scripts/deploy.sh`):

1. refuses anything that is not a commit on `origin/main`;
2. API only: backs up the database first (a failed backup stops the deploy);
3. checks out the commit, rebuilds and restarts only that service;
4. waits up to 5 minutes for `/actuator/health` (API) or `/healthz` (web); if it does not come up, it checks out the
   previous commit, rebuilds it and fails the CI job, so you get an email from GitHub.

Deploys never overlap (one `deploy-production` group in GitHub and a lock on the server), a newer push never cancels a run
on `main`, and a dropped connection does not stop a deploy half-way. A rolled-back API keeps any database migration the
failed version applied (migrations are additive); the backup from step 2 is there if one is not.

### One-time setup

On the server, as the user that runs the app:

```
ssh-keygen -t ed25519 -N '' -f ~/ci_deploy_key -C ci-deploy
# allow this key to run ONLY the deploy script, nothing else (one line):
echo "command=\"$(pwd)/scripts/ci-deploy.sh\",no-port-forwarding,no-agent-forwarding,no-X11-forwarding,no-pty $(cat ~/ci_deploy_key.pub)" >> ~/.ssh/authorized_keys
ssh-keyscan -p 22 <server address>        # output = DEPLOY_KNOWN_HOSTS
```

In **each** repo on GitHub: Settings → Environments → New environment `production`, add the secrets

| Secret | Value |
|---|---|
| `DEPLOY_HOST` | server address |
| `DEPLOY_USER` | the user above |
| `DEPLOY_PORT` | SSH port (optional, default 22) |
| `DEPLOY_SSH_KEY` | contents of `~/ci_deploy_key` (then delete that file from the server) |
| `DEPLOY_KNOWN_HOSTS` | the `ssh-keyscan` output (pins the server's identity) |

then Settings → Variables → Actions → New repository variable `DEPLOY_ENABLED` = `true`. Until it is set, CI runs the
tests but never deploys. To approve each deploy by hand, add yourself as a required reviewer of the `production`
environment. Also protect `main` (Settings → Branches): require the CI checks to pass before merging.

Deploy or roll back by hand on the server: `make deploy APP=backend SHA=<commit>` (any commit on main).
