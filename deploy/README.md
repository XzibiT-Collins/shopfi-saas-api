# Deploy kit (DEPLOY-01)

Runs the whole app on one Linux server with Docker: Postgres, Redis, the API and the web app. Every container
restarts by itself after a crash, a Docker restart or a reboot. The database is backed up every night, kept on the
server for 7 days and uploaded **encrypted** to Google Drive for 30 days.

## First time (about 15 minutes)

1. Install Docker Engine with the Compose plugin (https://docs.docker.com/engine/install/ubuntu/) and add your user
   to the `docker` group (`sudo usermod -aG docker $USER`, then log in again).
2. Put both repos side by side:
   ```
   sudo install -d -o $USER -m 700 /opt/app && cd /opt/app      # 700: no other user (CI runners) can read the code
   git clone <api repo url> backend
   git clone <web repo url> frontend
   cd backend/deploy
   ```
3. `make init` (it also generates the Redis password), then fill in `deploy.env`, `backend.env` and `frontend.env` (`make check` says what is missing).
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

1. refuses anything that is not the **newest** commit of `origin/production` (`DEPLOY_BRANCH` in `deploy.env`): a
   re-run of an older CI job is refused, so CI can never take the app back to an older release (a person can, below);
2. builds the image `<STACK_NAME>-backend:<commit>` (or `-frontend`) from a clean export of the commit. If the build
   fails, nothing changes: the running version is untouched;
3. API only: backs up the database (a failed backup stops the deploy);
4. starts the new image and waits up to 5 minutes for `/actuator/health` (API) or `/healthz` (web). If it does not come
   up, it starts the previous image again (no rebuild) and fails the CI job, so GitHub emails you. The failed
   container's output stays on the server (`<backup folder>/deploys/*-container.log`), never in the Actions log;
5. records the release in `.state/<app>`, keeps the newest `KEEP_RELEASES` (3) images, moves the server's checkout
   to the commit and clears Docker build cache older than a week.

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
   For each repo this creates its own system user `ghrunner-<repo>-<hash>`, checks that user **cannot read either checkout**
   (it stops and says how to fix the permissions if it can: keep the folder holding both checkouts at mode 700, owned by
   the deploy user), downloads the pinned runner release (checked against its SHA-256), registers the runner with the
   label `prod-deploy`, starts it as a systemd service (it survives reboots) and installs its deploy rule.
   `make runner-status` shows them; the runners also show as Idle on GitHub. Running it again is safe: it repairs a
   half-finished install and keeps an existing registration. To upgrade the runner, change the pinned version in
   `scripts/runner.sh` and run it again (the runners do not update themselves).
3. In each repo: Settings → Variables → Actions → New repository variable `DEPLOY_ENABLED` = `true`. Until it is set, CI
   runs the tests but never deploys.
4. Protect both branches (Settings → Branches / Rules): `main` and `production` require pull requests or restrict who can
   push, require the CI checks to pass, and block force pushes and deletion. Whoever can push to `production` can put
   code live. Branch protection does **not** keep other branches off the runner: see Security below.
5. Optional: to approve each API deploy by hand, add yourself as a required reviewer of the `production` environment in
   the API repo (environments are not available on private repos on the free plan, so the web job does not use one).

The server pulls both repos with `git fetch`, so the private web repo needs read access from the server: add a read-only
**deploy key** (Settings → Deploy keys) for the deploy user and clone with the SSH URL.

The API health check includes the mail server: an SMTP outage during a deploy makes it roll back. Set
`MANAGEMENT_HEALTH_MAIL_ENABLED=false` in `backend.env` if you prefer it not to.

### Security: who can use the runner, and what it can do

A self-hosted runner runs whatever a workflow file tells it to, and the workflow file comes from the branch or pull
request being built. So:

- **Anyone who can push any branch** of a repo, or open a pull request from a branch of the same repo, can write a job
  for `runs-on: [self-hosted, prod-deploy]` and run it on this server. Protecting `production` does not prevent that.
  Only give write access to people you would trust with the server.
- **Forks (the API repo is public).** A pull request from a fork can also edit the workflow. GitHub's default only asks
  for approval for *first-time* contributors. Before installing the runner, set Settings → Actions → General → *Fork
  pull request workflows from outside collaborators* to **Require approval for all external contributors** and never
  approve a run you have not read, or better, make the API repo private (GitHub advises against self-hosted runners on
  public repositories).
- Never add a job that runs on `prod-deploy` (or `self-hosted`) for `pull_request` events.
- The runners are **not ephemeral**: a job can leave files or processes behind for the next one, under that runner's
  user. Treat everything a runner user can touch as untrusted.

What a misused runner can still do is limited:

- Each repo's runner has its own user, `ghrunner-<repo>-<hash>`, so the public repo's runner cannot touch the private one's
  work folder. Neither user is in the `docker` group (Docker access is root access on the server).
- They cannot read the checkouts (install checks it), `deploy/*.env` (mode 600) or the backups (mode 700). Keep it that
  way: **the checkouts must never be readable by the runner users**.
- The runner's own files are root-owned: a job cannot change the runner program or its systemd unit.
- Their only extra right is one sudoers rule each (`/etc/sudoers.d/<STACK_NAME>-deploy-<repo>-<hash>`): run
  `scripts/ci-deploy.sh` as the deploy user (`/usr/local/bin/prod-deploy` is the wrapper the workflows call). It
  accepts exactly `backend|frontend <40-character commit>`, and only the commit `production` points at right now. So a
  misused runner can at most redeploy the current production commit; it cannot roll back or deploy anything else.
- The workflows hold no secrets and the deploy job checks nothing out. Redis requires a password (`REDIS_PASSWORD`,
  generated by `make init`); Postgres is only on the internal Docker network.
- A runner user can still reach the app's published ports on `127.0.0.1` (3000, 8080) like any local user. To shut the
  runners out of those and of the Docker networks entirely, add an owner-match firewall rule per runner user (optional,
  not done by the kit; persist it with `iptables-persistent` or your firewall tool):
  ```
  for u in $(getent passwd | cut -d: -f1 | grep '^ghrunner-'); do
    sudo iptables -I OUTPUT -m owner --uid-owner "$u" -d 127.0.0.0/8 -p tcp -m multiport --dports 3000,8080 -j REJECT
    sudo iptables -I OUTPUT -m owner --uid-owner "$u" -d 172.16.0.0/12 -j REJECT
  done
  ```
  (172.16.0.0/12 is Docker's default range; check yours with `docker network inspect`.) The runners keep their
  internet access, which they need to talk to GitHub.

**Upgrading a server set up before the Redis password** (`REDIS_PASSWORD`): run `make init` (it adds a generated
password to `backend.env` and keeps everything else), then `make up` (recreates Redis and the API with it). Cached
sessions and codes in Redis are kept.

The registration token is passed on the command line and is briefly visible to other users of the server in the process
list; it expires after an hour and only registers a runner. The runners never update themselves (`--disableupdate`):
GitHub stops sending jobs to a runner that is too far behind, so bump the pinned version when GitHub warns about it.
Deploys started by CI run in the deploy user's own systemd instance (`systemd-run --user`; `make runner-install`
turns on lingering for the deploy user so that instance always exists), not inside the runner's service, so stopping or
restarting a runner cannot cut a deploy half-way. `make runner-install` and `make runner-remove` also wait for a
running deploy before they stop or restart a runner, and a re-run that changes nothing does not restart it. A server
reboot during a deploy can still interrupt one: check `make status` afterwards and `make deploy` again if needed.

Remove a runner with `make runner-remove REPO=<owner>/<repo> TOKEN=<removal token>` (same Settings page, Remove). This also
removes its user and deploy rule; when the last one is gone, `prod-deploy` is removed too.

Deploy or roll back by hand on the server: `make deploy APP=backend SHA=<commit>` (any commit on `production`,
including older ones), `make update` (the latest `production` of both repos), `make rollback APP=frontend`.
