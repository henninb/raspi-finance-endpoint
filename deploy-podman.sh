#!/bin/bash

# Podman deployment script: rsync + SSH heredoc approach
# Parallel to deploy-proxmox.sh but uses rsync file sync and direct podman
# commands rather than CONTAINER_HOST tunneling.

REMOTE_HOST="debian-dockerserver"
REMOTE_USER="henninb"
REMOTE_DIR="/home/${REMOTE_USER}/raspi-finance-endpoint"
HOST_IP="192.168.10.10"
ENV_FILE="env.prod"

log() {
  echo "$(date +"%Y-%m-%d %H:%M:%S") - $*"
}

log_error() {
  echo "$(date +"%Y-%m-%d %H:%M:%S") - ERROR: $*" >&2
}

# Function to validate and create SSL keystore
validate_and_create_keystore() {
  local cert_path="ssl/bhenning.fullchain.pem"
  local key_path="ssl/bhenning.privkey.pem"
  local keystore_path="src/main/resources/bhenning-letsencrypt.p12"
  local keystore_password="${SSL_KEY_STORE_PASSWORD:-changeit}"
  local keystore_alias="bhenning"

  log "Validating SSL certificates and keystore..."

  if [ ! -d "ssl" ]; then
    log_error "SSL directory 'ssl/' not found!"
    log_error "Please ensure Let's Encrypt certificates are copied to ssl/ directory."
    return 1
  fi

  if [ ! -f "$cert_path" ]; then
    log_error "SSL certificate not found: $cert_path"
    return 1
  fi

  if [ ! -f "$key_path" ]; then
    log_error "SSL private key not found: $key_path"
    return 1
  fi

  log "Checking certificate expiration..."
  if ! openssl x509 -in "$cert_path" -noout -checkend 86400 >/dev/null 2>&1; then
    log_error "SSL certificate is expired or will expire within 24 hours!"
    openssl x509 -in "$cert_path" -noout -dates 2>/dev/null | grep -E "notAfter|notBefore" || true
    return 1
  fi

  local cert_expiry
  cert_expiry=$(openssl x509 -in "$cert_path" -noout -enddate 2>/dev/null | cut -d= -f2)
  log "✓ Certificate is valid until: $cert_expiry"

  log "Validating certificate and private key match..."
  local cert_hash key_hash
  cert_hash=$(openssl x509 -in "$cert_path" -noout -pubkey 2>/dev/null | openssl sha256 2>/dev/null)
  key_hash=$(openssl pkey -in "$key_path" -pubout 2>/dev/null | openssl sha256 2>/dev/null)

  if [ "$cert_hash" != "$key_hash" ]; then
    log_error "SSL certificate and private key do not match!"
    return 1
  fi
  log "✓ Certificate and private key match"

  if [ -f "$keystore_path" ]; then
    log "Existing keystore found, validating..."
    if keytool -list -keystore "$keystore_path" -alias "$keystore_alias" -storepass "$keystore_password" >/dev/null 2>&1; then
      local keystore_cert_hash
      keystore_cert_hash=$(keytool -exportcert -keystore "$keystore_path" -alias "$keystore_alias" -storepass "$keystore_password" -rfc 2>/dev/null | openssl x509 -noout -pubkey 2>/dev/null | openssl sha256 2>/dev/null)
      if [ "$cert_hash" = "$keystore_cert_hash" ]; then
        log "✓ Existing keystore is valid and up-to-date"
        return 0
      else
        log "Keystore certificate doesn't match current certificate, regenerating..."
        rm -f "$keystore_path"
      fi
    else
      log "Existing keystore is invalid or corrupted, regenerating..."
      rm -f "$keystore_path"
    fi
  fi

  log "Creating new PKCS12 keystore..."
  if ! openssl pkcs12 -export -in "$cert_path" -inkey "$key_path" -out "$keystore_path" -name "$keystore_alias" -passout "pass:$keystore_password" 2>/dev/null; then
    log_error "Failed to create PKCS12 keystore!"
    return 1
  fi

  if [ ! -f "$keystore_path" ]; then
    log_error "Keystore file was not created: $keystore_path"
    return 1
  fi

  log "Verifying keystore integrity..."
  if ! keytool -list -keystore "$keystore_path" -alias "$keystore_alias" -storepass "$keystore_password" >/dev/null 2>&1; then
    log_error "Keystore verification failed!"
    return 1
  fi

  chmod 600 "$keystore_path" 2>/dev/null || {
    log_error "Warning: Could not set secure permissions on keystore file"
  }

  log "✓ PKCS12 keystore created successfully: $keystore_path"

  local cert_subject
  cert_subject=$(openssl x509 -in "$cert_path" -noout -subject 2>/dev/null | sed 's/subject=//')
  log "✓ Certificate subject: $cert_subject"

  return 0
}

setup_ssh() {
  log "Testing SSH connectivity to ${REMOTE_HOST}..."
  if ! ssh -q -o BatchMode=yes -o ConnectTimeout=5 "${REMOTE_HOST}" exit 2>/dev/null; then
    log_error "Cannot connect to ${REMOTE_HOST} via SSH"
    log "Please ensure:"
    log "  1. ${REMOTE_HOST} is defined in ~/.ssh/config"
    log "  2. SSH service is running on the target host"
    log "  3. SSH key authentication is configured"
    exit 1
  fi
  log "✓ SSH connectivity verified for ${REMOTE_HOST}"

  if ! ssh-add -l >/dev/null 2>&1; then
    local key_path="$HOME/.ssh/id_rsa"
    if [ -f "$key_path" ]; then
      log "Starting SSH agent and adding default key..."
      eval "$(ssh-agent -s)"
      export SSH_AUTH_SOCK SSH_AGENT_PID
      ssh-add "$key_path" 2>/dev/null || log "SSH key requires passphrase - please run: ssh-add $key_path"
    fi
  else
    log "✓ SSH agent is running with keys loaded"
  fi

  CURRENT_UID="$(ssh "${REMOTE_HOST}" id -u 2>/dev/null)"
  CURRENT_GID="$(ssh "${REMOTE_HOST}" id -g 2>/dev/null)"
  USERNAME="$(ssh "${REMOTE_HOST}" whoami 2>/dev/null)"

  if [ -z "$CURRENT_UID" ] || [ -z "$CURRENT_GID" ] || [ -z "$USERNAME" ]; then
    log_error "Failed to retrieve user information from ${REMOTE_HOST}"
    exit 1
  fi

  export CURRENT_UID CURRENT_GID USERNAME
  log "✓ Remote user: ${USERNAME} (UID=${CURRENT_UID}, GID=${CURRENT_GID})"
}

create_remote_secrets() {
  log "Creating Podman secrets on ${REMOTE_HOST}..."
  printf '%s' "$DATASOURCE_PASSWORD"    | ssh "${REMOTE_USER}@${REMOTE_HOST}" "podman secret create --replace DATASOURCE_PASSWORD -"
  printf '%s' "$SSL_KEY_PASSWORD"       | ssh "${REMOTE_USER}@${REMOTE_HOST}" "podman secret create --replace SSL_KEY_PASSWORD -"
  printf '%s' "$SSL_KEY_STORE_PASSWORD" | ssh "${REMOTE_USER}@${REMOTE_HOST}" "podman secret create --replace SSL_KEY_STORE_PASSWORD -"
  printf '%s' "$BASIC_AUTH_PASSWORD"    | ssh "${REMOTE_USER}@${REMOTE_HOST}" "podman secret create --replace BASIC_AUTH_PASSWORD -"
  printf '%s' "$JWT_KEY"                | ssh "${REMOTE_USER}@${REMOTE_HOST}" "podman secret create --replace JWT_KEY -"
  printf '%s' "$INFLUXDB_TOKEN"         | ssh "${REMOTE_USER}@${REMOTE_HOST}" "podman secret create --replace INFLUXDB_TOKEN -"
  log "✓ All Podman secrets created on ${REMOTE_HOST}"
}

log "=== Podman Deployment to ${REMOTE_HOST} ==="

# --- Load secrets from gopass ---
if ! command -v gopass >/dev/null 2>&1; then
  log_error "gopass is not installed."
  exit 1
fi
log "Loading secrets from gopass..."
DATASOURCE_PASSWORD=$(gopass show -o raspi-finance-endpoint/postgresql)    || { log_error "Failed to retrieve secret 'raspi-finance-endpoint/postgresql'"; exit 1; }
SSL_KEY_PASSWORD=$(gopass show -o raspi-finance-endpoint/ssl-key)           || { log_error "Failed to retrieve secret 'raspi-finance-endpoint/ssl-key'"; exit 1; }
SSL_KEY_STORE_PASSWORD=$(gopass show -o raspi-finance-endpoint/ssl-keystore) || { log_error "Failed to retrieve secret 'raspi-finance-endpoint/ssl-keystore'"; exit 1; }
BASIC_AUTH_PASSWORD=$(gopass show -o raspi-finance-endpoint/basic-auth)     || { log_error "Failed to retrieve secret 'raspi-finance-endpoint/basic-auth'"; exit 1; }
JWT_KEY=$(gopass show -o raspi-finance-endpoint/jwt-key)                    || { log_error "Failed to retrieve secret 'raspi-finance-endpoint/jwt-key'"; exit 1; }
INFLUXDB_TOKEN=$(gopass show -o raspi-finance-endpoint/influxdb-token)      || { log_error "Failed to retrieve secret 'raspi-finance-endpoint/influxdb-token'"; exit 1; }
export DATASOURCE_PASSWORD SSL_KEY_PASSWORD SSL_KEY_STORE_PASSWORD \
       BASIC_AUTH_PASSWORD JWT_KEY INFLUXDB_TOKEN
log "✓ Secrets loaded from gopass"

# --- Step 0: SSL validation ---
log "Step 0: SSL Certificate and Keystore Validation"
if ! validate_and_create_keystore; then
  log_error "SSL keystore validation/creation failed!"
  log_error ""
  log_error "Please ensure:"
  log_error "  1. Let's Encrypt certificates are current and not expired"
  log_error "  2. Certificate files exist in ssl/ directory:"
  log_error "     - ssl/bhenning.fullchain.pem"
  log_error "     - ssl/bhenning.privkey.pem"
  log_error "  3. SSL_KEY_STORE_PASSWORD is available in gopass"
  log_error "  4. OpenSSL and keytool are installed"
  exit 1
fi
log "✓ SSL keystore validation completed"

# --- Step 1: SSH setup ---
log "Step 1: SSH Setup"
setup_ssh

# --- Step 2: Gradle build ---
log "Step 2: Building application with Gradle..."
export JAVA_HOME="/usr/lib/jvm/java-21-openjdk"
export PATH="${JAVA_HOME}/bin:${PATH}"
if ! ./gradlew clean build -x test; then
  log_error "Gradle build failed"
  exit 1
fi
log "✓ Gradle build succeeded"

# --- Step 3: rsync ---
log "Step 3: Syncing project files to ${REMOTE_USER}@${REMOTE_HOST}:${REMOTE_DIR}..."
ssh "${REMOTE_USER}@${REMOTE_HOST}" "mkdir -p ${REMOTE_DIR}"
rsync -av \
  --exclude='.git/' \
  --exclude='influxdb-data/' \
  --exclude='grafana-data/' \
  --exclude='logs/' \
  --exclude='build/' \
  --exclude='.gradle/' \
  ./ "${REMOTE_USER}@${REMOTE_HOST}:${REMOTE_DIR}/"
ssh "${REMOTE_USER}@${REMOTE_HOST}" "mkdir -p ${REMOTE_DIR}/build/libs"
rsync -av build/libs/raspi-finance-endpoint.jar "${REMOTE_USER}@${REMOTE_HOST}:${REMOTE_DIR}/build/libs/"
log "✓ Files synced to ${REMOTE_DIR}"

# --- Step 3.5: Create Podman secrets on remote ---
create_remote_secrets

# --- Step 3.6: Deploy InfluxDB admin token file ---
log "Step 3.6: Deploying InfluxDB admin token to ${REMOTE_HOST}..."
if [ -z "$INFLUXDB_TOKEN" ]; then
  log_error "INFLUXDB_TOKEN is not set"
  exit 1
fi
ssh "${REMOTE_USER}@${REMOTE_HOST}" "mkdir -p ${REMOTE_DIR}/influxdb3 && printf '{\"token\": \"%s\", \"name\": \"_admin\"}' '${INFLUXDB_TOKEN}' > ${REMOTE_DIR}/influxdb3/admin-token && chmod 644 ${REMOTE_DIR}/influxdb3/admin-token"
log "✓ InfluxDB admin token deployed to ${REMOTE_HOST}:${REMOTE_DIR}/influxdb3/admin-token"

# --- Step 4: Remote deployment ---
log "Step 4: Building and deploying containers on ${REMOTE_HOST}..."
ssh -T "${REMOTE_USER}@${REMOTE_HOST}" \
  REMOTE_DIR="${REMOTE_DIR}" \
  CURRENT_UID="${CURRENT_UID}" \
  CURRENT_GID="${CURRENT_GID}" \
  USERNAME="${USERNAME}" \
  HOST_IP="${HOST_IP}" \
  ENV_FILE="${ENV_FILE}" \
  'bash -s' << 'ENDSSH'
set -e

cd "${REMOTE_DIR}"

echo "Creating finance-lan network if needed..."
if ! podman network ls --filter "name=^finance-lan$" -q | grep -q .; then
  podman network create finance-lan
  echo "✓ Created finance-lan network"
else
  echo "✓ finance-lan network already exists"
fi

export XDG_RUNTIME_DIR=${XDG_RUNTIME_DIR:-/run/user/$(id -u)}
export DBUS_SESSION_BUS_ADDRESS=${DBUS_SESSION_BUS_ADDRESS:-unix:path=/run/user/$(id -u)/bus}

# The containers are run only by their Quadlet services (Restart=always), so stop
# the services first: a plain podman stop/rm would just make systemd restart them.
echo "Stopping services..."
for service in raspi-finance-endpoint influxdb-server; do
  if systemctl --user is-active --quiet "${service}.service"; then
    echo "  Stopping ${service}.service..."
    systemctl --user stop "${service}.service"
  fi
done

# Containers started outside systemd by older deploys (podman run) have no
# PODMAN_SYSTEMD_UNIT label; remove them so the services own the names.
for container in raspi-finance-endpoint influxdb-server; do
  if podman container exists "${container}"; then
    echo "  Removing ${container}, which was started outside systemd..."
    podman stop -t 30 "${container}" >/dev/null 2>&1 || true
    podman rm -f "${container}" >/dev/null 2>&1 || true
  fi
done

echo "Removing old raspi-finance-endpoint image..."
podman rmi -f raspi-finance-endpoint 2>/dev/null || true

echo "Cleaning up dangling images..."
dangling=$(podman images -q -f dangling=true 2>/dev/null)
if [ -n "${dangling}" ]; then
  podman rmi -f ${dangling} 2>/dev/null || true
fi

echo "Building raspi-finance-endpoint image..."
# --pull=newer: refresh the eclipse-temurin base image when a newer patch exists.
# --format docker: OCI images drop HEALTHCHECK; docker format keeps it.
if ! podman build \
  --pull=newer \
  --format docker \
  --build-arg APP=raspi-finance-endpoint \
  --build-arg TIMEZONE=America/Chicago \
  --build-arg USERNAME="${USERNAME}" \
  --build-arg CURRENT_UID="${CURRENT_UID}" \
  --build-arg CURRENT_GID="${CURRENT_GID}" \
  -t raspi-finance-endpoint .; then
  echo "ERROR: podman build failed"
  exit 1
fi
echo "✓ Image built: raspi-finance-endpoint"

echo "Creating influxdb volume..."
# influxdb3-data replaced influxdb-data on 2026-12-14: the old volume had grown to 32 GB of
# tiny parquet files (InfluxDB 3 Core has no compactor) and could not start under the memory cap.
podman volume create influxdb3-data 2>/dev/null || true
INFLUXDB_VOLUME="influxdb3-data"
echo "  Using influxdb volume: ${INFLUXDB_VOLUME}"

echo "Writing Quadlet files for auto-start on boot..."
mkdir -p ~/.config/containers/systemd

cat > ~/.config/containers/systemd/influxdb-server.container << EOF
[Unit]
Description=InfluxDB Server
Wants=network-online.target
After=network-online.target

[Container]
Image=influxdb:3-core
# Pull=newer: pick up new 3.x Core releases on start (default only pulls when missing).
Pull=newer
ContainerName=influxdb-server
HostName=influxdb-server
PublishPort=192.168.10.10:8086:8086
Volume=${INFLUXDB_VOLUME}:/var/lib/influxdb3:rw
Volume=${REMOTE_DIR}/influxdb3/admin-token:/run/influxdb3/admin-token:ro
Network=finance-lan
Environment=INFLUXDB3_ADMIN_TOKEN_FILE=/run/influxdb3/admin-token
# INFLUXDB3_DATA_DIR (3.12+): the image sets its own default for it, which overrides the
# deprecated INFLUXDB3_DB_DIR and would leave data outside the volume.
Environment=INFLUXDB3_DATA_DIR=/var/lib/influxdb3
EnvironmentFile=${REMOTE_DIR}/env.influx
Secret=INFLUXDB_TOKEN,type=env
# Memory: InfluxDB 3 sizes its caches as a % of host RAM by default (~90% combined), which
# thrashed this 8 GB host on 2026-12-14. Absolute sizes keep it inside the 2 GB cap below.
# Sizes need a unit suffix (3.12+ rejects bare numbers).
Exec=serve --node-id influxdb-server --http-bind 0.0.0.0:8086 --package-manager disabled --disable-authz ping --exec-mem-pool-size 512mb --file-cache-size 256mb --force-snapshot-mem-size 512mb --snapshot-concurrency-limit 2 --wal-replay-concurrency-limit 2
NoNewPrivileges=true
DropCapability=ALL
Tmpfs=/tmp:noexec,nosuid,size=50m
# Hard cap: if InfluxDB outgrows it, only this container is OOM-killed, never the host.
PodmanArgs=--memory=2g --memory-swap=2g

[Service]
Restart=always
RestartSec=10
TimeoutStartSec=120

[Install]
WantedBy=default.target
EOF

cat > ~/.config/containers/systemd/raspi-finance-endpoint.container << EOF
[Unit]
Description=Raspi Finance Endpoint
Wants=network-online.target
After=network-online.target influxdb-server.service postgresql-server.service

[Container]
Image=localhost/raspi-finance-endpoint
# Built locally by this script; never try to pull it from a registry.
Pull=never
ContainerName=raspi-finance-endpoint
HostName=hornsup-endpoint
PublishPort=192.168.10.10:8443:8443
Volume=${REMOTE_DIR}/json_in:/opt/raspi-finance-endpoint/json_in:rw
Volume=${REMOTE_DIR}/ssl:/opt/raspi-finance-endpoint/ssl:ro
Network=finance-lan
Secret=DATASOURCE_PASSWORD,type=env
Secret=SSL_KEY_PASSWORD,type=env
Secret=SSL_KEY_STORE_PASSWORD,type=env
Secret=BASIC_AUTH_PASSWORD,type=env
Secret=JWT_KEY,type=env
Secret=INFLUXDB_TOKEN,type=env
EnvironmentFile=${REMOTE_DIR}/env.prod
AddHost=hornsup:${HOST_IP}
AddHost=finance-db.lan:${HOST_IP}
NoNewPrivileges=true
DropCapability=ALL
AddCapability=CHOWN
AddCapability=SETGID
AddCapability=SETUID
User=${CURRENT_UID}:${CURRENT_GID}
Tmpfs=/tmp:noexec,nosuid,size=100m
# Time for Spring Boot to shut down gracefully on SIGTERM before it is killed.
StopTimeout=30

[Service]
Restart=always
RestartSec=10
TimeoutStartSec=120
TimeoutStopSec=60

[Install]
WantedBy=default.target
EOF

echo "✓ Quadlet files written to ~/.config/containers/systemd/"

systemctl --user daemon-reload
for service in influxdb-server raspi-finance-endpoint; do
  if ! systemctl --user cat "${service}.service" >/dev/null 2>&1; then
    echo "ERROR: Quadlet did not generate ${service}.service; generator output:" >&2
    /usr/libexec/podman/quadlet -dryrun -user 2>&1 | tail -20 >&2 || true
    exit 1
  fi
done
echo "✓ Systemd user daemon reloaded; services generated"

mkdir -p "${REMOTE_DIR}/json_in"

# Start through systemd only: the services own the containers, restart them if they
# exit (Restart=always) and bring them back at boot (WantedBy=default.target).
for service in influxdb-server raspi-finance-endpoint; do
  echo "Starting ${service}.service..."
  systemctl --user reset-failed "${service}.service" 2>/dev/null || true
  systemctl --user start "${service}.service"
  for _ in $(seq 1 20); do
    if podman container exists "${service}" && \
       [ "$(podman inspect -f '{{.State.Running}}' "${service}" 2>/dev/null)" = "true" ]; then
      break
    fi
    sleep 1
  done
  if ! systemctl --user is-active --quiet "${service}.service"; then
    echo "ERROR: ${service}.service failed to start" >&2
    systemctl --user --no-pager --lines=20 status "${service}.service" >&2 || true
    exit 1
  fi
  echo "✓ ${service}.service is active"
done

# Retention is stored in the database, not the unit, so a fresh volume starts with none
# (keep forever). Create the metrics database with 30d retention, or set it if it exists.
# Output is discarded so the token never reaches the deploy log.
echo "Setting InfluxDB metrics retention to 30d..."
retention_set=false
for _ in $(seq 1 30); do
  if podman exec influxdb-server sh -c 'export INFLUXDB3_AUTH_TOKEN="$INFLUXDB_TOKEN" INFLUXDB3_HOST_URL=http://127.0.0.1:8086; influxdb3 create database metrics --retention-period 30d >/dev/null 2>&1 || influxdb3 update database --database metrics --retention-period 30d >/dev/null 2>&1'; then
    retention_set=true
    break
  fi
  sleep 2
done
if [ "$retention_set" = true ]; then
  echo "✓ InfluxDB metrics retention is 30d"
else
  echo "WARNING: could not set InfluxDB metrics retention; data will be kept forever" >&2
fi

if [ "$(loginctl show-user "$(id -un)" -p Linger --value 2>/dev/null)" != "yes" ]; then
  echo "WARNING: linger is off; the services will not start at boot until you log in." >&2
  echo "         Fix with: sudo loginctl enable-linger ${USERNAME}" >&2
fi

podman ps -a
ENDSSH

# --- Step 5: Verify ---
log "Step 5: Verifying deployment..."
sleep 5

log "Checking container status..."
app_status=$(ssh "${REMOTE_HOST}" "podman ps --filter name=raspi-finance-endpoint --format '{{.Status}}'" 2>/dev/null)
influx_status=$(ssh "${REMOTE_HOST}" "podman ps --filter name=influxdb-server --format '{{.Status}}'" 2>/dev/null)

if echo "$app_status" | grep -q "Up"; then
  log "✓ raspi-finance-endpoint is running: $app_status"
else
  log_error "✗ raspi-finance-endpoint is not running"
  log "Check logs: ssh ${REMOTE_HOST} 'podman logs raspi-finance-endpoint'"
  exit 1
fi

if echo "$influx_status" | grep -q "Up"; then
  log "✓ influxdb-server is running: $influx_status"
else
  log "⚠ influxdb-server is not running: $influx_status"
fi

# The container publishes 8443 on ${HOST_IP} only, so probe that address
# (localhost on the server is not bound). Spring Boot takes ~15-20s to start,
# so poll until healthy instead of checking once.
HEALTH_URL="https://${HOST_IP}:8443/actuator/health"
HEALTH_TIMEOUT="${HEALTH_TIMEOUT:-90}"
HEALTH_INTERVAL=3

log "Testing application health (waiting up to ${HEALTH_TIMEOUT}s)..."
health_ok=false
elapsed=0
while [ "$elapsed" -lt "$HEALTH_TIMEOUT" ]; do
  if ssh "${REMOTE_HOST}" "curl -k -f -s --connect-timeout 5 --max-time 10 '${HEALTH_URL}' >/dev/null 2>&1"; then
    health_ok=true
    break
  fi
  # Stop waiting if the container died during startup
  if ! ssh "${REMOTE_HOST}" "podman ps --filter name=raspi-finance-endpoint --format '{{.Status}}'" 2>/dev/null | grep -q "Up"; then
    log_error "✗ raspi-finance-endpoint exited during startup"
    ssh "${REMOTE_HOST}" "podman logs --tail 40 raspi-finance-endpoint" 2>&1 || true
    exit 1
  fi
  sleep "$HEALTH_INTERVAL"
  elapsed=$((elapsed + HEALTH_INTERVAL))
done

if [ "$health_ok" = true ]; then
  log "✓ Application health check passed after ~${elapsed}s"
else
  log "⚠ Health check did not pass within ${HEALTH_TIMEOUT}s"
  log "Check logs: ssh ${REMOTE_HOST} 'podman logs raspi-finance-endpoint'"
fi

log "Testing LAN access..."
if curl -k -f -s --connect-timeout 10 --max-time 15 "${HEALTH_URL}" >/dev/null 2>&1; then
  log "✓ LAN HTTPS access working: https://${HOST_IP}:8443/"
else
  log "⚠ LAN HTTPS access test failed (may be normal if DNS/routing not configured)"
fi

log ""
log "=== Deployment Summary ==="
log "✓ Host: ${REMOTE_HOST} (${HOST_IP})"
log "✓ Remote directory: ${REMOTE_DIR}"
log "✓ Application: $(echo "$app_status" | head -1)"
log "✓ InfluxDB: $(echo "$influx_status" | head -1)"
log ""
log "Access URLs:"
log "  HTTPS:   https://${HOST_IP}:8443/"
log "  Health:  https://${HOST_IP}:8443/actuator/health"
log "  GraphQL: https://${HOST_IP}:8443/graphql"
log "  GraphiQL: https://${HOST_IP}:8443/graphiql"
log "  Metrics: https://${HOST_IP}:8443/actuator/metrics"
log ""
log "Monitoring commands:"
log "  App logs:     ssh ${REMOTE_HOST} 'podman logs -f raspi-finance-endpoint'"
log "  InfluxDB logs: ssh ${REMOTE_HOST} 'podman logs -f influxdb-server'"
log "  Container status: ssh ${REMOTE_HOST} 'podman ps'"
log "  Network info: ssh ${REMOTE_HOST} 'podman network inspect finance-lan'"
log ""
log "Quadlet (auto-start on reboot):"
log "  Files: ssh ${REMOTE_HOST} 'ls ~/.config/containers/systemd/'"
log "  Services:     ssh ${REMOTE_HOST} 'systemctl --user status raspi-finance-endpoint influxdb-server'"
log ""
log "Troubleshooting:"
log "  Re-run deployment: ./deploy-podman.sh"
log "  App diagnostics: ssh ${REMOTE_HOST} 'curl -k -s https://${HOST_IP}:8443/actuator/health'"

exit 0
