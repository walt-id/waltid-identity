#!/usr/bin/env bash
# Local OSS issuer and real OIDF wallet, with the repository's synthetic upstream login.
set -euo pipefail
umask 077
cd "$(dirname "$0")"
runner=$PWD
unified=$(cd ../../.. && pwd)
suite=${CONFORMANCE_SUITE_SOURCE_DIR:-$unified/conformance-suite}
revision=23353b36957d6466010de767c812d2c91ed37638
for name in ${!OPENID4VCI_CONFORMANCE_@}; do
  case "$name" in
    *_FILTER_*|*_MODULES|*_MODULE_GROUPS|*_VARIANTS|*_VARIANT_ID|*_DISCOVERY_ONLY|*_MATRIX|*_ISSUANCE_MODE|*_PROOF_MODES)
      [[ -z "${!name}" ]] || { echo "Full issuer run does not accept $name" >&2; exit 2; } ;;
  esac
done
[[ "$(git -C "$suite" rev-parse HEAD)" == "$revision" && -z "$(git -C "$suite" status --porcelain)" ]] || {
  echo "CONFORMANCE_SUITE_SOURCE_DIR must contain clean suite revision $revision" >&2; exit 1;
}
jar=$suite/target/fapi-test-suite.jar
jar_matches_suite() {
  local properties
  [[ -f "$jar" ]] && properties=$(unzip -p "$jar" BOOT-INF/classes/git.properties) &&
    grep -Fxq "git.commit.id=$revision" <<< "$properties" &&
    grep -Fxq 'git.dirty=false' <<< "$properties"
}
if ! jar_matches_suite; then
  (cd "$suite" && mvn -B -Dmaven.test.skip -Dpmd.skip package)
fi
jar_matches_suite || { echo "Suite JAR does not match the clean checkout" >&2; exit 1; }
mkdir -p build/reports/haip-issuer
run=$(mktemp -d "$runner/build/reports/haip-issuer/run-XXXXXXXX")
echo "Local evidence: $run"
export HAIP_ISSUER_REPORT_DIR="$run"
python3 "$runner/haip_issuer_provenance.py" "$run" "$(git -C "$runner" rev-parse --show-toplevel)" "$unified" "$suite"
mongo=$(docker run --detach --rm --publish 127.0.0.1::27017 mongo:6.0.28)
pids=()
cleanup() {
  for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done
  docker stop "$mongo" >/dev/null
  python3 "$runner/haip-issuer-summary.py" "$run"
}
trap cleanup EXIT
mongoport=$(docker port "$mongo" 27017/tcp)
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj '/CN=localhost' \
  -addext 'subjectAltName=DNS:localhost,IP:127.0.0.1' -keyout "$run/local.key" -out "$run/local.pem" 2>/dev/null
keytool -importcert -noprompt -storepass changeit -keystore "$run/trust.p12" -file "$run/local.pem"
cat > "$run/Caddyfile" <<CADDY
{
  admin off
  auto_https disable_redirects
  persist_config off
}
(local) {
  bind 127.0.0.1
  tls "$run/local.pem" "$run/local.key"
}
https://localhost:8443, https://localhost:8444 {
  import local
  map {http.request.tls.version} {suiteTlsVersion} {
    tls1.2 TLSv1.2
    tls1.3 TLSv1.3
    default {http.request.tls.version}
  }
  reverse_proxy 127.0.0.1:18086 {
    header_up X-Forwarded-Port {http.request.port}
    header_up X-Ssl-Cipher {http.request.tls.cipher_suite}
    header_up X-Ssl-Protocol {suiteTlsVersion}
  }
}
https://localhost:9443 {
  import local
  reverse_proxy 127.0.0.1:7005
}
CADDY
caddy run --config "$run/Caddyfile" > "$run/proxy.log" 2>&1 &
pids+=("$!")
java -Xmx2g -Djavax.net.ssl.trustStore="$run/trust.p12" -Djavax.net.ssl.trustStorePassword=changeit \
  -jar "$jar" --spring.profiles.active=dev --server.address=127.0.0.1 --server.port=18086 \
  --spring.mongodb.uri="mongodb://$mongoport/test_suite" --fintechlabs.base_url=https://localhost:8443 \
  --fintechlabs.base_mtls_url=https://localhost:8444 --oidc.google.clientid=fixture --oidc.google.secret=fixture \
  --oidc.gitlab.clientid=fixture --oidc.gitlab.secret=fixture > "$run/suite.log" 2>&1 &
pids+=("$!")
for ((i=0;i<90;i++)); do
  kill -0 "${pids[@]}"
  if curl -fsS --cacert "$run/local.pem" https://localhost:8443/api/server -o "$run/server.json" 2>/dev/null; then break; fi
  sleep 1
done
jq -e '.version=="5.3.4" and .revision=="23353b3"' "$run/server.json" >/dev/null
export CONFORMANCE_EXTRA_CA_PEM="$run/local.pem"
export OPENID4VCI_CONFORMANCE_BROWSER_AUTOMATION=true
export OPENID4VCI_CONFORMANCE_AUTH_TIMEOUT_SECONDS=20
export OPENID4VCI_CONFORMANCE_KEY_ATTESTER_JWKS_FILE="$runner/src/test/resources/keys/attester-key.json"
cd "$unified"
./gradlew --no-configuration-cache :waltid-services:waltid-openid4vp-conformance-runners:haipFullPlanIssuerTest
