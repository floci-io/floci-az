#!/usr/bin/env bash
set -euo pipefail

emulator_image=$1
suite_image=$2
results=$(cd "$3" && pwd)
runtime=$4
seed="$(cd "$(dirname "$0")/../.." && pwd)/compatibility-tests/sdk-test-node/tests/teams/directory.json"

work_dir=$(mktemp -d)
emulator=
cleanup() {
  status=$?
  if [[ -n "$emulator" ]]; then
    if [[ "$status" != 0 ]]; then
      docker logs --tail 80 "$emulator" >&2 || true
    fi
    docker rm -fv "$emulator" >/dev/null || true
  fi
  rm -rf "$work_dir"
}
trap cleanup EXIT

# One temporary certificate lets Node trust the emulator and the emulator trust the receiver.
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
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -config "$work_dir/cert.conf" \
  -keyout "$work_dir/key.pem" -out "$work_dir/cert.pem"
keytool -importcert -noprompt -alias floci-bot-compat -file "$work_dir/cert.pem" \
  -keystore "$work_dir/trust.p12" -storetype PKCS12 -storepass changeit
# The files are mounted individually for the unprivileged container user. The host directory is private.
chmod 644 "$work_dir/"{cert.pem,key.pem,trust.p12}

trust=(-Djavax.net.ssl.trustStore=/fixtures/trust.p12 -Djavax.net.ssl.trustStoreType=PKCS12
  -Djavax.net.ssl.trustStorePassword=changeit)
if [[ "$runtime" == native ]]; then
  command=(/app/application "${trust[@]}")
else
  command=(java --enable-native-access=ALL-UNNAMED "${trust[@]}" -jar /app/quarkus-app/quarkus-run.jar)
fi

endpoint=https://127.0.0.1:4577
callback=https://127.0.0.1:8443
emulator=$(docker run -d --network none \
  -v "$seed:/fixtures/directory.json:ro" \
  -v "$work_dir/cert.pem:/fixtures/cert.pem:ro" \
  -v "$work_dir/key.pem:/fixtures/key.pem:ro" \
  -v "$work_dir/trust.p12:/fixtures/trust.p12:ro" \
  -e FLOCI_AZ_BASE_URL="$endpoint" \
  -e FLOCI_AZ_TLS_ENABLED=true \
  -e FLOCI_AZ_TLS_HTTPS_PORT=0 \
  -e FLOCI_AZ_TLS_CERT_PATH=/fixtures/cert.pem \
  -e FLOCI_AZ_TLS_KEY_PATH=/fixtures/key.pem \
  -e FLOCI_AZ_SERVICES_ENTRA_SEED_FILE=/fixtures/directory.json \
  -e FLOCI_AZ_SERVICES_ENTRA_TOKEN_LIFETIME_SECONDS=4 \
  -e FLOCI_AZ_SERVICES_BOT_SERVICE_ENABLED=true \
  -e FLOCI_AZ_SERVICES_BOT_SERVICE_TEST_API_ENABLED=true \
  -e FLOCI_AZ_SERVICES_BOT_SERVICE_SERVICE_URL="$endpoint" \
  -e FLOCI_AZ_SERVICES_BOT_SERVICE_CALLBACK_ENDPOINTS="$callback/api/messages,$callback/redirect" \
  -e FLOCI_AZ_SERVICES_EVENT_HUB_ENABLED=false \
  -e FLOCI_AZ_SERVICES_SERVICE_BUS_ENABLED=false \
  -e FLOCI_AZ_SERVICES_APP_SERVICE_ENABLED=false \
  -e FLOCI_AZ_SERVICES_IOTHUB_MQTT_ENABLED=false \
  -e FLOCI_AZ_SERVICES_POSTGRES_ENABLED=false \
  -e FLOCI_AZ_SERVICES_MYSQL_ENABLED=false \
  -e FLOCI_AZ_SERVICES_MARIADB_ENABLED=false \
  -e FLOCI_AZ_SERVICES_REDIS_ENABLED=false \
  -e FLOCI_AZ_SERVICES_ACR_ENABLED=false \
  -e FLOCI_AZ_PARITY="${FLOCI_AZ_PARITY:-compat}" \
  "$emulator_image" "${command[@]}")

health=starting
for ((attempt = 0; attempt < 90; attempt++)); do
  health=$(docker inspect -f '{{if .State.Running}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$emulator")
  if [[ "$health" != starting ]]; then
    break
  fi
  sleep 1
done
if [[ "$health" != healthy ]]; then
  echo "The Teams emulator did not become healthy (last status: $health)" >&2
  exit 1
fi

# Share the emulator's loopback so the SDK and callback receiver can only reach this fixture.
docker run --rm --network "container:$emulator" \
  -e FLOCI_AZ_ENDPOINT="$endpoint" \
  -e FLOCI_AZ_TEAMS_COMPAT=1 \
  -e BOT_CALLBACK_CERT=/fixtures/cert.pem \
  -e BOT_CALLBACK_KEY=/fixtures/key.pem \
  -e NODE_EXTRA_CA_CERTS=/fixtures/cert.pem \
  -v "$work_dir/cert.pem:/fixtures/cert.pem:ro" \
  -v "$work_dir/key.pem:/fixtures/key.pem:ro" \
  -v "$results:/results" \
  "$suite_image" -- --runInBand --runTestsByPath tests/teams.test.ts
