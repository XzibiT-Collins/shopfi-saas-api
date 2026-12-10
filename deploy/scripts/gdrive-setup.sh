#!/bin/sh
# DEPLOY-01: one-time Google Drive link for the backups.
#  1. "gdrive": a Google Drive remote (scope drive.file: rclone only sees the files it created itself).
#  2. "backup": an rclone crypt remote on top of it, in the folder BACKUP_FOLDER. Files are encrypted on this server
#     before upload with BACKUP_PASSPHRASE / BACKUP_SALT from deploy.env. Lose those two and the Drive copies are
#     unreadable: keep them in your password manager.
set -eu
cd "$(dirname "$0")/.."
. ./scripts/lib.sh
load_env
pass=$(env_get deploy.env BACKUP_PASSPHRASE); salt=$(env_get deploy.env BACKUP_SALT)
[ ${#pass} -ge 16 ] && [ ${#salt} -ge 16 ] || die "gdrive-setup: set BACKUP_PASSPHRASE and BACKUP_SALT (16+ characters each) in deploy/deploy.env first"
mkdir -p rclone && chmod 700 rclone

if ! rclone listremotes 2>/dev/null | grep -qx 'gdrive:'; then
  cat <<'MSG'

Linking Google Drive. rclone will ask a few questions; answer:
  name> gdrive            Storage> drive          client_id/secret> (press Enter)
  scope> drive.file       service_account_file> (Enter)    Edit advanced config> n
  Use web browser to automatically authenticate> n
Then, on your own computer (with a browser and rclone installed: https://rclone.org/install/), run the
`rclone authorize "drive" ...` command it prints, sign in to the Google account that should hold the backups,
and paste the token back here.  Configure as a Shared Drive> n   Keep this remote> y   then q to quit.

MSG
  docker run --rm -it --user "$(id -u):$(id -g)" -v "$(pwd)/rclone:/config/rclone" rclone/rclone:latest config
fi
rclone listremotes | grep -qx 'gdrive:' || die "gdrive-setup: no remote named gdrive was saved"

opass=$(printf '%s' "$pass" | rclone obscure -)
osalt=$(printf '%s' "$salt" | rclone obscure -)
rclone config create backup crypt remote="gdrive:$BACKUP_FOLDER" password="$opass" password2="$osalt" \
  filename_encryption=standard directory_name_encryption=true --no-obscure > /dev/null
chmod 600 rclone/rclone.conf
rclone mkdir backup:
log "gdrive-setup: Google Drive linked; backups go encrypted to the folder $BACKUP_FOLDER"
