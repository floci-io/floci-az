#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"
suite_dir="$PWD"
runner="$suite_dir/../../target/quarkus-app/quarkus-run.jar"
if [[ ! -f "$runner" ]]; then
  echo 'Build the emulator first with ./mvnw package -DskipTests from the repository root.' >&2
  exit 1
fi

work_dir=$(mktemp -d)
emulator_pid=
cleanup() {
  if [[ -n "$emulator_pid" ]]; then
    kill "$emulator_pid" 2>/dev/null || true
    wait "$emulator_pid" 2>/dev/null || true
  fi
  rm -rf "$work_dir"
}
trap cleanup EXIT

cat > "$work_dir/cert.conf" <<'CONF'
[req]
distinguished_name = subject
x509_extensions = extensions
prompt = no
[subject]
CN = floci-bot-compat
[extensions]
basicConstraints = critical,CA:TRUE
keyUsage = critical,digitalSignature,keyEncipherment,keyCertSign
subjectAltName = IP:127.0.0.1
CONF

# The same temporary local certificate anchors Node and the emulator's callback client.
export BOT_CALLBACK_CERT="$work_dir/cert.pem"
export BOT_CALLBACK_KEY="$work_dir/key.pem"
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -config "$work_dir/cert.conf" \
  -keyout "$BOT_CALLBACK_KEY" -out "$BOT_CALLBACK_CERT" 2> "$work_dir/openssl.log"
keytool -importcert -noprompt -alias floci-bot-compat -file "$BOT_CALLBACK_CERT" \
  -keystore "$work_dir/trust.p12" -storepass changeit > "$work_dir/keytool.log" 2>&1

export FLOCI_AZ_PORT="${FLOCI_AZ_PORT:-4577}"
export BOT_CALLBACK_PORT="${BOT_CALLBACK_PORT:-8443}"
export FLOCI_AZ_ENDPOINT="https://127.0.0.1:$FLOCI_AZ_PORT"
export FLOCI_AZ_BASE_URL="$FLOCI_AZ_ENDPOINT"
export FLOCI_AZ_TLS_ENABLED=true
export FLOCI_AZ_TLS_HTTPS_PORT=0
export FLOCI_AZ_TLS_CERT_PATH="$BOT_CALLBACK_CERT"
export FLOCI_AZ_TLS_KEY_PATH="$BOT_CALLBACK_KEY"
export FLOCI_AZ_STORAGE_PERSISTENT_PATH="$work_dir/data"
export FLOCI_AZ_SERVICES_ENTRA_SEED_FILE="$suite_dir/directory.json"
export FLOCI_AZ_SERVICES_ENTRA_TOKEN_LIFETIME_SECONDS=4
export FLOCI_AZ_SERVICES_BOT_SERVICE_ENABLED=true
export FLOCI_AZ_SERVICES_BOT_SERVICE_TEST_API_ENABLED=true
export FLOCI_AZ_SERVICES_BOT_SERVICE_SERVICE_URL="$FLOCI_AZ_ENDPOINT"
callback="https://127.0.0.1:$BOT_CALLBACK_PORT"
export FLOCI_AZ_SERVICES_BOT_SERVICE_CALLBACK_ENDPOINTS="$callback/api/messages,$callback/redirect"
export FLOCI_AZ_SERVICES_EVENT_HUB_ENABLED=false
export FLOCI_AZ_SERVICES_SERVICE_BUS_ENABLED=false
export FLOCI_AZ_SERVICES_APP_SERVICE_ENABLED=false
export FLOCI_AZ_SERVICES_IOTHUB_MQTT_ENABLED=false
export FLOCI_AZ_SERVICES_POSTGRES_ENABLED=false
export FLOCI_AZ_SERVICES_MYSQL_ENABLED=false
export FLOCI_AZ_SERVICES_MARIADB_ENABLED=false
export FLOCI_AZ_SERVICES_REDIS_ENABLED=false
export FLOCI_AZ_SERVICES_ACR_ENABLED=false
export NODE_EXTRA_CA_CERTS="$BOT_CALLBACK_CERT"
export NO_PROXY=127.0.0.1,localhost

(cd "$work_dir" && exec java -Djava.net.preferIPv4Stack=true "-Djavax.net.ssl.trustStore=$work_dir/trust.p12" \
  -Djavax.net.ssl.trustStorePassword=changeit -jar "$runner") > "$work_dir/emulator.log" 2>&1 &
emulator_pid=$!
ready=false
for ((attempt = 1; attempt <= 60; attempt++)); do
  if curl --silent --fail --max-time 1 "http://127.0.0.1:$FLOCI_AZ_PORT/_floci/init" \
      | jq -e '.completed.ready == true' > /dev/null; then
    ready=true
    break
  fi
  if ! kill -0 "$emulator_pid" 2>/dev/null; then
    break
  fi
  sleep 1
done

if [[ "$ready" != true ]] || ! npm test; then
  tail -80 "$work_dir/emulator.log" >&2
  exit 1
fi
