# DEPLOY-01: run the whole app on one server.  `make help` lists the commands.
# Layout:  <dir>/backend (this repo)  and  <dir>/frontend (the web repo), this file in backend/deploy.
SHELL := /bin/sh
.DEFAULT_GOAL := help
ENV_FILES := --env-file deploy.env --env-file backend.env --env-file frontend.env
COMPOSE := docker compose $(ENV_FILES) -f docker-compose.yml
UNIT := $(shell grep -E '^STACK_NAME=' deploy.env 2>/dev/null | cut -d= -f2- || true)
UNIT := $(if $(UNIT),$(UNIT),app)-backup
SCHEDULE := $(shell grep -E '^BACKUP_SCHEDULE=' deploy.env 2>/dev/null | cut -d= -f2- | tr -d '"')
SCHEDULE := $(if $(SCHEDULE),$(SCHEDULE),*-*-* 02:30:00)

.PHONY: help init check up down restart status logs update deploy build backup backups restore gdrive-setup install \
        uninstall backup-status psql

help: ## list the commands
	@grep -E '^[a-z-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "  make %-14s %s\n", $$1, $$2}'

init: ## first run: create deploy.env, backend.env and frontend.env from the examples (edit them, then make up)
	@for f in deploy backend frontend; do \
	  if [ -f $$f.env ]; then echo "$$f.env exists, kept"; else cp $$f.env.example $$f.env && chmod 600 $$f.env && echo "created $$f.env: fill it in"; fi; \
	done

check: ## check Docker, the env files and required values
	@command -v docker >/dev/null || { echo "Docker is not installed: https://docs.docker.com/engine/install/"; exit 1; }
	@docker compose version >/dev/null 2>&1 || { echo "Docker Compose v2 plugin is missing"; exit 1; }
	@for f in deploy.env backend.env frontend.env; do [ -f $$f ] || { echo "missing deploy/$$f: run make init"; exit 1; }; done
	@missing=""; for k in DB_NAME DB_USER DB_PASSWORD JWT_SECRET JWT_ACCESS_EXPIRATION JWT_REFRESH_EXPIRATION APP_NAME TENANT_BASE_DOMAIN TENANT_PLATFORM_DOMAINS PLATFORM_API_BASE_URL PLATFORM_ENCRYPTION_KEY PLATFORM_CORS_ALLOWED_ORIGINS PLATFORM_ADMIN_EMAIL PLATFORM_ADMIN_PASSWORD BILLING_ENCRYPTION_KEY BILLING_CARD_FINGERPRINT_KEY BILLING_CALLBACK_BASE_URL GOOGLE_CLIENT_ID GOOGLE_CLIENT_SECRET OAUTH2_CALLBACK_BASE_URL OAUTH2_REDIRECT_URIS FRONTEND_CHANGE_PASSWORD_URL CLOUDINARY_CLOUD_NAME CLOUDINARY_API_KEY CLOUDINARY_API_SECRET ADMIN_EMAIL ADMIN_PASSWORD PROMETHEUS_SCRAPE_TOKEN; do \
	  grep -Eq "^$$k=.+" backend.env || missing="$$missing $$k"; done; \
	for k in APP_NAME NEXT_PUBLIC_TENANT_BASE_DOMAIN NEXT_PUBLIC_API_BASE_URL; do \
	  grep -Eq "^$$k=.+" frontend.env || missing="$$missing frontend:$$k"; done; \
	[ -z "$$missing" ] || { echo "empty values:$$missing"; exit 1; }
	@[ -d "$$(grep -E '^FRONTEND_DIR=' deploy.env | cut -d= -f2- || true)" ] || [ -d ../../frontend ] || { echo "frontend repo not found (set FRONTEND_DIR in deploy.env)"; exit 1; }
	@$(COMPOSE) config -q && echo "ok: configuration is valid"

build: check ## build the API and web images
	$(COMPOSE) build

up: check ## build if needed and start everything (database, Redis, API, web); waits until the API answers
	$(COMPOSE) up -d --build
	@printf "waiting for the API"; port=$$(grep -E '^API_PORT=' deploy.env | cut -d= -f2-); port=$${port:-8080}; \
	for i in $$(seq 1 60); do curl -fs http://127.0.0.1:$$port/actuator/health >/dev/null 2>&1 && { echo " up"; exit 0; }; printf "."; sleep 5; done; \
	echo " the API did not answer in 5 minutes: make logs S=backend"; exit 1

down: ## stop everything (data is kept)
	$(COMPOSE) down

restart: ## restart every service (S=backend to restart one)
	$(COMPOSE) restart $(S)

status: ## what is running, and the last backups
	@$(COMPOSE) ps
	@echo; echo "last local backups:"; ls -1t $$(grep -E '^BACKUP_DIR=' deploy.env | cut -d= -f2- || true) backups 2>/dev/null | grep '\.dump$$' | head -3 || true
	@systemctl list-timers $(UNIT).timer --no-pager 2>/dev/null | head -3 || true

logs: ## follow the logs (S=backend, S=frontend, S=postgres ...)
	$(COMPOSE) logs -f --tail=200 $(S)

update: ## deploy the latest main of both repos (backup first; each app rolls back if it does not come up)
	@git -C .. fetch -q origin main
	@./scripts/deploy.sh backend "$$(git -C .. rev-parse origin/main)"
	@F=$$(grep -E '^FRONTEND_DIR=' deploy.env | cut -d= -f2- | grep . || echo ../../frontend); \
	git -C "$$F" fetch -q origin main && ./scripts/deploy.sh frontend "$$(git -C "$$F" rev-parse origin/main)"
	docker image prune -f

deploy: ## deploy one app at one commit of main: make deploy APP=backend SHA=<commit> (what CI runs)
	@[ -n "$(APP)" ] && [ -n "$(SHA)" ] || { echo "usage: make deploy APP=backend|frontend SHA=<full commit id>"; exit 1; }
	@./scripts/deploy.sh "$(APP)" "$(SHA)"

backup: ## back up the database now (local copy + encrypted Google Drive upload)
	@./scripts/backup.sh

backups: ## list the backups (local and on Google Drive)
	@. ./scripts/lib.sh; load_env; echo "local ($$BACKUP_DIR):"; ls -lh "$$BACKUP_DIR" 2>/dev/null | grep '\.dump$$' || true; \
	if [ -f rclone/rclone.conf ]; then echo; echo "Google Drive ($$BACKUP_FOLDER, encrypted):"; rclone lsl backup:; fi

restore: ## restore the database: make restore FILE=<name>.dump (local or on Google Drive)
	@[ -n "$(FILE)" ] || { echo "usage: make restore FILE=<name>.dump   (see make backups)"; exit 1; }
	@printf "This REPLACES the live database with $(FILE) (a safety copy is taken first). Type yes: "; read a; [ "$$a" = yes ]
	@./scripts/restore.sh "$(FILE)"

gdrive-setup: ## one-time: link Google Drive for the backups
	@./scripts/gdrive-setup.sh

install: ## one-time (sudo): start Docker at boot and schedule the daily backup
	sudo systemctl enable --now docker
	@printf '[Unit]\nDescription=Database backup to Google Drive\nAfter=docker.service\nRequires=docker.service\n\n[Service]\nType=oneshot\nUser=%s\nWorkingDirectory=%s\nExecStart=/usr/bin/make -C %s backup\n' \
	  "$$(id -un)" "$(CURDIR)" "$(CURDIR)" | sudo tee /etc/systemd/system/$(UNIT).service >/dev/null
	@printf '[Unit]\nDescription=Daily database backup\n\n[Timer]\nOnCalendar=%s\nPersistent=true\nRandomizedDelaySec=300\n\n[Install]\nWantedBy=timers.target\n' \
	  "$(SCHEDULE)" | sudo tee /etc/systemd/system/$(UNIT).timer >/dev/null
	sudo systemctl daemon-reload
	sudo systemctl enable --now $(UNIT).timer
	@echo "Docker starts at boot (containers come back on their own); backups run at: $(SCHEDULE)"

uninstall: ## remove the backup schedule (the app keeps running)
	-sudo systemctl disable --now $(UNIT).timer
	sudo rm -f /etc/systemd/system/$(UNIT).service /etc/systemd/system/$(UNIT).timer
	sudo systemctl daemon-reload

backup-status: ## when the backup last ran and how it went
	@systemctl list-timers $(UNIT).timer --no-pager || true
	@journalctl -u $(UNIT).service -n 30 --no-pager 2>/dev/null || sudo journalctl -u $(UNIT).service -n 30 --no-pager

psql: ## open a database shell
	@. ./scripts/lib.sh; load_env; $(COMPOSE) exec postgres psql -U "$$DB_USER" -d "$$DB_NAME"
