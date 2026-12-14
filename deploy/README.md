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
4. `make up`: builds and starts everything and waits until the API answers. For automatic deploys on every push
   to `production`, see CI/CD below.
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
| `make update` | deploy the latest `production` of both repos by hand (CI does this on every push to `production`) |
| `make rollback APP=backend` | go back one release, from the image on the server (no rebuild) |
| `make runner-status` | the CI runners and the commit each app runs |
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

Both repos run GitHub Actions (on GitHub's machines) on every pull request and every push to `main` or `production`:

- **API** (`.github/workflows/ci.yml`): the full test suite in 4 batches against real PostgreSQL 16 and Redis 7 (fails on any
  failed *or skipped* test), the brand check, a build of the production image, and a syntax check of these scripts.
- **Web** (`.github/workflows/ci.yml`): lint, type check, unit tests, production build, the Playwright suite and a build of
  the production image.

**Releasing = pushing to `production`.** Work goes into `main` through pull requests as before. To release, bring
`production` up to `main` (`git push origin main:production`, or a pull request from `main` into `production`). When
that push passes its tests, job `deploy` runs **on this server** (a self-hosted GitHub runner) and deploys exactly that
commit of that repo (`scripts/deploy.sh`):

1. refuses anything that is not a commit on `origin/production` (`DEPLOY_BRANCH` in `deploy.env`);
2. builds the image `<STACK_NAME>-backend:<commit>` (or `-frontend`) from a clean export of the commit. If the build
   fails, nothing changes: the running version is untouched;
3. API only: backs up the database (a failed backup stops the deploy);
4. starts the new image and waits up to 5 minutes for `/actuator/health` (API) or `/healthz` (web). If it does not come
   up, it starts the previous image again (no rebuild) and fails the CI job, so GitHub emails you;
5. records the release in `.state/<app>`, keeps the newest `KEEP_RELEASES` (3) images and moves the server's checkout
   to the commit.

`make up`, `make restart` and the containers' own restarts after a reboot always use the recorded image, so a reboot
never rebuilds or changes the version. `make rollback APP=backend` goes back one release in seconds from the image
already on the server. A rolled-back API keeps any database migration the newer version applied (migrations are
additive); the backup from step 3 is there if one is not.

Deploys never overlap (one `deploy-production` group per repo and a lock on the server shared by both). A cancelled or
timed-out CI job does not stop a deploy half-way: it runs in its own session and finishes (or rolls back); its output is
in `<backup folder>/deploys/` (newest 100 kept).

Changes to `deploy/` itself (Makefile, scripts, `docker-compose.yml`) arrive with the checkout move in step 5: the deploy
that brings them still runs with the previous files, so a compose change takes effect on the next deploy or `make up`.

### One-time setup

1. Create the branch: `git push origin main:production` in each repo.
2. On the server, as the deploy user, from this `deploy/` folder, once **per repo** (both repos share the server):
   ```
   make runner-install REPO=<owner>/<api repo>  TOKEN=<token>
   make runner-install REPO=<owner>/<web repo>  TOKEN=<token>
   ```
   Get each token from the repo's Settings → Actions → Runners → New self-hosted runner (it is valid for one hour).
   This downloads the pinned runner release (checked against its SHA-256), creates the system user `ghrunner`, registers
   the runner with the label `prod-deploy`, starts it as a systemd service (it survives reboots) and installs the deploy
   rule. `make runner-status` shows it; the runner also shows as Idle on GitHub.
3. In each repo: Settings → Variables → Actions → New repository variable `DEPLOY_ENABLED` = `true`. Until it is set, CI
   runs the tests but never deploys.
4. Protect both branches (Settings → Branches / Rules): `main` and `production` require pull requests or restrict who can
   push, require the CI checks to pass, and block force pushes and deletion. Whoever can push to `production` can put
   code live.
5. Optional: to approve each API deploy by hand, add yourself as a required reviewer of the `production` environment in
   the API repo (environments are not available on private repos on the free plan, so the web job does not use one).

The server pulls both repos with `git fetch`, so the private web repo needs read access from the server: add a read-only
**deploy key** (Settings → Deploy keys) for the deploy user and clone with the SSH URL.

The API health check includes the mail server: an SMTP outage during a deploy makes it roll back. Set
`MANAGEMENT_HEALTH_MAIL_ENABLED=false` in `backend.env` if you prefer it not to.

### Security: why the runner cannot do much

> **The API repo is public.** A self-hosted runner executes whatever a workflow tells it to. GitHub lets a pull request
> from a fork run workflows, and the fork can edit the workflow file. Before installing the runner:
> - Settings → Actions → General → *Fork pull request workflows from outside collaborators*: choose **Require approval
>   for all external contributors**, and never approve a run you have not read.
> - Never add a job that runs on `prod-deploy` (or `self-hosted`) for `pull_request` events.
> - Consider making the API repo private; GitHub advises against self-hosted runners on public repositories.

The design limits the damage if a workflow is abused anyway:

- The runner runs as `ghrunner`, a system user that is **not** in the `docker` group. Docker access is root access on the
  server, so the runner never gets it.
- `ghrunner` cannot read `deploy/*.env` (mode 600) or the backups (mode 700).
- Its only extra right is one sudoers rule (`/etc/sudoers.d/<STACK_NAME>-deploy`): run `scripts/ci-deploy.sh` as the
  deploy user. `/usr/local/bin/prod-deploy` is the wrapper the workflows call.
- `ci-deploy.sh` accepts exactly `backend|frontend <40-character commit>` and `deploy.sh` deploys only commits already
  on `production`. So a misused runner can at most redeploy a released version.
- The workflows hold no secrets and the deploy job checks nothing out.

The registration token is passed on the command line and is briefly visible to other users of the server in the process
list; it expires after an hour and only registers a runner. The runner keeps itself up to date from GitHub; the pinned
version and digests in `scripts/runner.sh` cover the first download only.

Remove a runner with `make runner-remove REPO=<owner>/<repo> TOKEN=<removal token>` (same Settings page, Remove). When
the last one is gone, the deploy rule and `prod-deploy` are removed too.

Deploy or roll back by hand on the server: `make deploy APP=backend SHA=<commit>` (any commit on `production`),
`make update` (the latest `production` of both repos), `make rollback APP=frontend`.
