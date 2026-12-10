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
