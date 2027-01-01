#!/usr/bin/env bash
# Creates the portal wallet tenant, KMS, x509 store, and one issuer service per wallet.
# Reads ES_ADMIN_TOKEN from the environment and does not print it.
set -euo pipefail

: "${ES_ADMIN_TOKEN:?Set ES_ADMIN_TOKEN to an Enterprise bearer token}"

ES_BASE_URL="${ES_BASE_URL:-https://enterprise.demo.walt.id}"
ES_ORGANIZATION="${ES_ORGANIZATION:-waltid}"
ES_TENANT="${ES_TENANT:-portal-wallets}"

host="$(ES_BASE_URL="$ES_BASE_URL" python3 - <<'PY'
import os
from urllib.parse import urlparse
print(urlparse(os.environ["ES_BASE_URL"]).hostname or "")
PY
)"

if [[ "$host" == "$ES_ORGANIZATION."* ]]; then
  API_BASE="${ES_BASE_URL%/}"
else
  API_BASE="https://${ES_ORGANIZATION}.${host}"
fi

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

request() {
  local method="$1"
  local url="$2"
  local body="${3:-}"
  local output="$tmp/body"
  local code
  if [[ -n "$body" ]]; then
    code="$(curl -sS -o "$output" -w "%{http_code}" -X "$method" \
      -H "Authorization: Bearer ${ES_ADMIN_TOKEN}" \
      -H "Accept: application/json" \
      -H "Content-Type: application/json" \
      --data-binary "$body" \
      "$url")"
  else
    code="$(curl -sS -o "$output" -w "%{http_code}" -X "$method" \
      -H "Authorization: Bearer ${ES_ADMIN_TOKEN}" \
      -H "Accept: application/json" \
      "$url")"
  fi
  python3 - "$code" "$output" "$method" "$url" <<'PY'
import json, pathlib, sys
code, path, method, url = sys.argv[1:]
text = pathlib.Path(path).read_text()
def redact(value):
    if isinstance(value, dict):
        return {key: "[redacted]" if key in {"d", "key", "jwk", "privateKeyPem"} else redact(item) for key, item in value.items()}
    if isinstance(value, list):
        return [redact(item) for item in value]
    return value
try:
    parsed = json.loads(text) if text else {}
except Exception:
    parsed = {}
message = parsed.get("message", "") if isinstance(parsed, dict) else ""
if code.startswith("2") or "already exists" in message:
    label = "already exists" if "already exists" in message else code
    print(f"{method} {url} -> {label}")
else:
    try:
        detail = json.dumps(redact(json.loads(text)))[:500]
    except Exception:
        detail = text[:500]
    print(f"{method} {url} -> {code} {detail}", file=sys.stderr)
    sys.exit(1)
PY
}

# Save an issuer resource to a file, or {} when Enterprise confirms that the target does not exist.
# Any other failure stops the script.
read_optional() {
  local target="$1"
  local url="${API_BASE}/v2/${target}/issuer-service-api/$2"
  local output="$3"
  local code
  code="$(curl -sS -o "$output" -w "%{http_code}" \
    -H "Authorization: Bearer ${ES_ADMIN_TOKEN}" \
    -H "Accept: application/json" \
    "$url")"
  python3 - "$code" "$output" "$url" "$target" <<'PY'
import json, pathlib, sys
code, path, url, target = sys.argv[1:]
file = pathlib.Path(path)
try:
    body = json.loads(file.read_text())
except ValueError:
    body = None
if code == "200" and isinstance(body, dict):
    sys.exit(0)
# A proxy or an unknown route can also answer 404, so require Enterprise's message for this target.
if code == "404" and isinstance(body, dict) and body.get("message") == f"Target entry not found for path '{target}'":
    file.write_text("{}")
    sys.exit(0)
print(f"GET {url} -> {code}; stopping because the current state is unknown", file=sys.stderr)
sys.exit(1)
PY
}

# Save a profile's signing key and certificate chain to a file, or {} when either is missing.
save_signer() {
  python3 - "$1" "$2" <<'PY'
import json, sys
profile = json.load(open(sys.argv[1]))
complete = (profile.get("issuerKeyId") or "").strip() and profile.get("x5Chain")
json.dump({key: profile[key] for key in ("issuerKeyId", "x5Chain")} if complete else {}, open(sys.argv[2], "w"))
PY
}

org_body="$(python3 - <<'PY'
import json
print(json.dumps({"_id": "portal-wallets", "profile": {"name": "Portal wallets"}}))
PY
)"
org_code="$(curl -sS -o "$tmp/org" -w "%{http_code}" -X POST \
  -H "Authorization: Bearer ${ES_ADMIN_TOKEN}" \
  -H "Accept: application/json" \
  -H "Content-Type: application/json" \
  --data-binary "$org_body" \
  "${ES_BASE_URL%/}/v1/organization/create" || true)"
if [[ "$org_code" =~ ^2 ]]; then
  ES_ORGANIZATION="portal-wallets"
  if [[ "$host" != portal-wallets.* ]]; then
    API_BASE="https://portal-wallets.${host}"
  fi
  echo "POST ${ES_BASE_URL%/}/v1/organization/create -> ${org_code}"
else
  echo "Organization creation returned ${org_code}; using ${ES_ORGANIZATION} at ${API_BASE}"
fi

root="${ES_ORGANIZATION}.${ES_TENANT}"
request POST "${API_BASE}/v1/${root}/resource-api/tenants/create" '{"name":"Portal wallets"}'
request POST "${API_BASE}/v1/${root}.kms/resource-api/services/create" "{\"type\":\"kms\",\"_id\":\"${root}.kms\"}"
request POST "${API_BASE}/v1/${root}.kms.issuer-key/kms-service-api/keys/generate" '{"backend":"jwk","keyType":"secp256r1","name":"portal-issuer"}'
request POST "${API_BASE}/v1/${root}.x509/resource-api/services/create" "{\"type\":\"x509-store\",\"_id\":\"${root}.x509\"}"

KEY_ID="${root}.kms.issuer-key"
KMS_ID="${root}.kms"
IACA_KEY_ID="${KMS_ID}.portal-mdoc-iaca"
X509_SERVICE_ID="${root}.portal-x509"
request POST "${API_BASE}/v1/${IACA_KEY_ID}/kms-service-api/keys/generate" '{"backend":"jwk","keyType":"secp256r1","name":"Portal mdoc IACA"}'
request POST "${API_BASE}/v1/${X509_SERVICE_ID}/resource-api/services/create" "{\"type\":\"x509-service\",\"_id\":\"${X509_SERVICE_ID}\"}"
# The X.509 service can only sign with keys from a KMS that it depends on.
request POST "${API_BASE}/v1/${X509_SERVICE_ID}/x509-service-api/dependencies/add" "{\"dependency\":\"${KMS_ID}\"}"

# Generate an AT document signer for the existing KMS key. Only the leaf goes in x5Chain.
iaca_body="$(python3 - "$IACA_KEY_ID" <<'PYTHON'
import json, sys
print(json.dumps({
    "certificateData": {
        "country": "AT",
        "commonName": "Portal Demo IACA",
        "issuerAlternativeNameConf": {"uri": "https://walt.id"},
        "crlDistributionPointUri": "https://walt.id/crl",
    },
    "iacaKeyDesc": {"type": "kms-hosted-key-descriptor", "keyIdPath": sys.argv[1]},
}))
PYTHON
)"
request POST "${API_BASE}/v1/${X509_SERVICE_ID}/x509-service-api/iso/iacas" "$iaca_body"
cp "$tmp/body" "$tmp/iaca.json"
signer_body="$(python3 - "$tmp/iaca.json" "$IACA_KEY_ID" "$KEY_ID" <<'PYTHON'
import json, sys
from pathlib import Path
iaca_path, iaca_key, signer_key = sys.argv[1:]
print(json.dumps({
    "iacaSigner": {
        "type": "iaca-pem-cert-descriptor",
        "iacaKeyDesc": {"type": "kms-hosted-key-descriptor", "keyIdPath": iaca_key},
        "iacaPemEncodedCertificate": json.loads(Path(iaca_path).read_text())["certificatePEM"],
    },
    "certificateData": {
        "country": "AT",
        "commonName": "Portal Demo Document Signer",
        "issuerAltNameUri": "https://walt.id",
        "crlDistributionPointUri": "https://walt.id/crl",
    },
    "dsKeyDescriptor": {"type": "kms-hosted-key-descriptor", "keyIdPath": signer_key},
}))
PYTHON
)"
request POST "${API_BASE}/v1/${X509_SERVICE_ID}/x509-service-api/iso/document-signers" "$signer_body"

portrait_file="$repo_root/waltid-applications/waltid-wallet-demo-test-fixtures/resources/files/synthetic-portrait.jpg"
python3 - "$tmp/issuers.json" "$KEY_ID" "$KMS_ID" "$tmp/body" "$portrait_file" <<'PY'
import base64, copy, json, sys
from pathlib import Path
path, key_id, kms_id, signer_path, portrait_path = sys.argv[1:]
signer = json.loads(Path(signer_path).read_text())["certificatePEM"]
portrait = base64.b64encode(Path(portrait_path).read_bytes()).decode("ascii")
proof = {
    "jwt": {"proof_signing_alg_values_supported": ["ES256"]},
}
card_base = "https://issuer2.demo.walt.id/static/credential-cards"
def display(name, description, color, image):
    return {
        "name": name,
        "locale": "en",
        "description": description,
        "background_color": color,
        "text_color": "#FFFFFF",
        "background_image": {"uri": f"{card_base}/{image}"},
        "logo": {"uri": f"{card_base}/waltid-mark.png", "alt_text": "walt.id"},
    }
def claim(path, name):
    return {"path": path, "display": [{"name": name, "locale": "en"}]}
configurations = {
    "pid-mdoc": {
        "format": "mso_mdoc",
        "scope": "pid-mdoc",
        "doctype": "eu.europa.ec.eudi.pid.1",
        "credential_signing_alg_values_supported": [-7],
        "cryptographic_binding_methods_supported": ["cose_key"],
        "proof_types_supported": proof,
        "credential_metadata": {
            "display": [display("PID", "Person Identification Data", "#0573F0", "pid-mdoc.png")],
            "claims": [
                claim(["eu.europa.ec.eudi.pid.1", "family_name"], "Family name"),
                claim(["eu.europa.ec.eudi.pid.1", "given_name"], "Given name"),
                claim(["eu.europa.ec.eudi.pid.1", "birth_date"], "Birth date"),
            ],
        },
    },
    "pid-sd-jwt": {
        "format": "dc+sd-jwt",
        "scope": "pid-sd-jwt",
        "vct": "urn:eudi:pid:1",
        "credential_signing_alg_values_supported": ["ES256"],
        "cryptographic_binding_methods_supported": ["jwk"],
        "proof_types_supported": proof,
        "credential_metadata": {
            "display": [display("PID", "Person Identification Data (SD-JWT)", "#1D4ED8", "pid-sd-jwt.png")],
            "claims": [
                claim(["family_name"], "Family name"),
                claim(["given_name"], "Given name"),
                claim(["birthdate"], "Birth date"),
            ],
        },
    },
    "mdl": {
        "format": "mso_mdoc",
        "scope": "mdl",
        "doctype": "org.iso.18013.5.1.mDL",
        "credential_signing_alg_values_supported": [-7],
        "cryptographic_binding_methods_supported": ["cose_key"],
        "proof_types_supported": proof,
        "credential_metadata": {
            "display": [display("Mobile Driving Licence", "ISO 18013-5 mobile driving licence", "#0F766E", "mdl.png")],
            "claims": [
                claim(["org.iso.18013.5.1", "family_name"], "Family name"),
                claim(["org.iso.18013.5.1", "given_name"], "Given name"),
                claim(["org.iso.18013.5.1", "birth_date"], "Birth date"),
                claim(["org.iso.18013.5.1", "age_in_years"], "Age in years"),
                claim(["org.iso.18013.5.1", "driving_privileges"], "Driving privileges"),
            ],
        },
    },
    "sca-payment": {
        "format": "dc+sd-jwt",
        "scope": "sca-payment",
        "vct": "urn:eudi:sca:payment:1",
        "credential_signing_alg_values_supported": ["ES256"],
        "cryptographic_binding_methods_supported": ["jwk"],
        "proof_types_supported": proof,
        "credential_metadata": {
            "display": [display("SCA Payment", "SD-JWT payment credential", "#0F172A", "payment-card.png")],
            "claims": [
                claim(["card_scheme"], "Card scheme"),
                claim(["card_last4"], "Last four digits"),
                claim(["card_holder_name"], "Card holder"),
            ],
        },
    },
}
profiles = {
    "pid-mdoc": {
        "name": "PID mDOC",
        "credentialConfigurationId": "pid-mdoc",
        "issuerKeyId": key_id,
        "credentialData": {
            "eu.europa.ec.eudi.pid.1": {
                "family_name": "Musterfrau",
                "given_name": "Anna",
                "birth_date": "1990-01-01",
            }
        },
        "mDocNameSpacesDataMappingConfig": {
            "eu.europa.ec.eudi.pid.1": {
                "entriesConfigMap": {
                    "birth_date": {"type": "string", "conversionType": "stringToFullDate"}
                }
            }
        },
    },
    "pid-sd-jwt": {
        "name": "PID SD-JWT",
        "credentialConfigurationId": "pid-sd-jwt",
        "issuerKeyId": key_id,
        "credentialData": {
            "family_name": "Musterfrau",
            "given_name": "Anna",
            "birthdate": "1990-01-01",
        },
        "selectiveDisclosure": {
            "fields": {
                "family_name": {"sd": True},
                "given_name": {"sd": True},
                "birthdate": {"sd": True},
            },
            "decoyMode": "NONE",
            "decoys": 0,
        },
    },
    "mdl": {
        "name": "mDL",
        "credentialConfigurationId": "mdl",
        "issuerKeyId": key_id,
        "x5Chain": [{
            "type": "pem-encoded-x509-certificate-descriptor",
            "pemEncodedCertificate": signer,
        }],
        "msoData": {
            "validFrom": "<timestamp>",
            "validUntil": "<timestamp-in:365d>",
            "expectedUpdate": "<timestamp-in:180d>",
        },
        "credentialData": {
            "org.iso.18013.5.1": {
                "family_name": "Musterfrau",
                "given_name": "Anna",
                "birth_date": "1990-01-01",
                "issue_date": "2025-01-15",
                "expiry_date": "2035-01-15",
                "issuing_country": "AT",
                "issuing_authority": "AT DMV",
                "document_number": "DL-AT-2025-00018428",
                "portrait": portrait,
                "un_distinguishing_sign": "A",
                "driving_privileges": [{"vehicle_category_code": "B"}],
            }
        },
        "mDocNameSpacesDataMappingConfig": {
            "org.iso.18013.5.1": {
                "entriesConfigMap": {
                    "birth_date": {"type": "string", "conversionType": "stringToFullDate"},
                    "issue_date": {"type": "string", "conversionType": "stringToFullDate"},
                    "expiry_date": {"type": "string", "conversionType": "stringToFullDate"},
                    "portrait": {"type": "string", "conversionType": "base64StringToByteString"},
                }
            }
        },
    },
    "sca-payment": {
        "name": "SCA Payment",
        "credentialConfigurationId": "sca-payment",
        "issuerKeyId": key_id,
        "credentialData": {
            "card_scheme": "demo",
            "card_last4": "4242",
            "card_holder_name": "Anna Musterfrau",
        },
        "selectiveDisclosure": {
            "fields": {
                "card_scheme": {"sd": True},
                "card_last4": {"sd": True},
                "card_holder_name": {"sd": True},
            },
            "decoyMode": "NONE",
            "decoys": 0,
        },
    },
}
# Valera requires nationality, expiry and issuing authority details in both PID formats.
pid_namespace = "eu.europa.ec.eudi.pid.1"
valera_configurations = {id: copy.deepcopy(configurations[id]) for id in ("pid-mdoc", "pid-sd-jwt")}
valera_configurations["pid-mdoc"]["credential_metadata"]["claims"] += [
    claim([pid_namespace, "nationality"], "Nationality"),
    claim([pid_namespace, "expiry_date"], "Expiry date"),
    claim([pid_namespace, "issuing_authority"], "Issuing authority"),
    claim([pid_namespace, "issuing_country"], "Issuing country"),
]
valera_configurations["pid-sd-jwt"]["credential_metadata"]["claims"] += [
    claim(["nationalities"], "Nationalities"),
    claim(["date_of_expiry"], "Expiry date"),
    claim(["issuing_authority"], "Issuing authority"),
    claim(["issuing_country"], "Issuing country"),
]
valera_profiles = {id: copy.deepcopy(profiles[id]) for id in ("pid-mdoc", "pid-sd-jwt")}
valera_profiles["pid-mdoc"]["credentialData"][pid_namespace].update({
    "nationality": ["AT"],
    "expiry_date": "2030-12-31",
    "issuing_authority": "Demo PID Authority",
    "issuing_country": "AT",
})
valera_profiles["pid-mdoc"]["mDocNameSpacesDataMappingConfig"][pid_namespace]["entriesConfigMap"]["expiry_date"] = {
    "type": "string", "conversionType": "stringToFullDate",
}
sd_jwt_details = {
    "nationalities": ["AT"],
    "date_of_expiry": "2030-12-31",
    "issuing_authority": "Demo PID Authority",
    "issuing_country": "AT",
}
valera_profiles["pid-sd-jwt"]["credentialData"].update(sd_jwt_details)
valera_profiles["pid-sd-jwt"]["selectiveDisclosure"]["fields"].update(
    {name: {"sd": True} for name in sd_jwt_details}
)
valera_profiles["pid-sd-jwt"]["selectiveDisclosure"]["fields"]["nationalities"]["arrayChildren"] = {
    "wildcard": {"sd": True},
}
json.dump({
    "configurations": configurations,
    "profiles": profiles,
    "valera": {"configurations": valera_configurations, "profiles": valera_profiles},
    "kms": kms_id,
    "tokenKeyId": key_id,
}, open(path, "w"))
PY

valera_target=""
for issuer in eudi-reference france-identite d-you valera; do
  issuer_target="${root}.${issuer}"
  existing="$tmp/existing-${issuer}.json"
  signer="$tmp/signer-${issuer}.json"
  printf '{}' > "$signer"
  if [[ "$issuer" == "valera" ]]; then
    # mdoc issuance needs a certificate chain. Keep Valera's own signer, or share the EUDI Reference issuer's.
    for signer_target in "$issuer_target" "$eudi_target"; do
      read_optional "${signer_target}.pid-mdoc" credentials/profiles "$tmp/signer-profile.json"
      save_signer "$tmp/signer-profile.json" "$signer"
      if [[ "$(cat "$signer")" != "{}" ]]; then
        break
      fi
    done
    if [[ "$(cat "$signer")" == "{}" ]]; then
      echo "Skipping the Valera issuer: ${eudi_target}.pid-mdoc has no issuerKeyId or x5Chain. Configure its signer, then rerun this script." >&2
      continue
    fi
  fi
  read_optional "$issuer_target" configuration/view "$existing"
  issuer_body="$(python3 - "$tmp/issuers.json" "$issuer_target" "$issuer" "$existing" "$tmp/existing-eudi-reference.json" <<'PY'
import json, sys
data = json.load(open(sys.argv[1]))
target, issuer, existing_path, eudi_path = sys.argv[2:]
existing = json.load(open(existing_path))
configurations = data["configurations"]
if issuer == "france-identite":
    configurations = {"pid-mdoc": configurations["pid-mdoc"]}
elif issuer == "valera":
    configurations = data["valera"]["configurations"]
if existing:
    # An update replaces the whole configuration, so send back everything this script does not manage.
    body = {**existing, "credentialConfigurations": {**existing["credentialConfigurations"], **configurations}}
else:
    body = {
        "type": "issuer2",
        "_id": target,
        "kms": data["kms"],
        "tokenKeyId": data["tokenKeyId"],
        "credentialConfigurations": configurations,
    }
    if issuer == "valera":
        # Share the EUDI Reference signing setup, but not its registration, which names that issuer.
        eudi = json.load(open(eudi_path))
        body.update({key: eudi[key] for key in ("kms", "tokenKeyId", "signedMetadata") if eudi.get(key)})
if issuer in ("eudi-reference", "d-you") and not body.get("batchCredentialIssuance"):
    body["batchCredentialIssuance"] = {"batch_size": 10}
print(json.dumps(body))
PY
)"
  if [[ "$(cat "$existing")" == "{}" ]]; then
    request POST "${API_BASE}/v1/${issuer_target}/resource-api/services/create" "$issuer_body"
  else
    request PUT "${API_BASE}/v2/${issuer_target}/issuer-service-api/configuration/update" "$issuer_body"
  fi
  if [[ "$issuer" == "france-identite" ]]; then
    profile_ids=(pid-mdoc)
  elif [[ "$issuer" == "valera" ]]; then
    profile_ids=(pid-mdoc pid-sd-jwt)
  else
    profile_ids=(pid-mdoc pid-sd-jwt mdl sca-payment)
  fi
  for profile in "${profile_ids[@]}"; do
    method="POST"
    printf '{}' > "$tmp/profile.json"
    if [[ "$issuer" == "valera" ]]; then
      read_optional "${issuer_target}.${profile}" credentials/profiles "$tmp/profile.json"
      save_signer "$tmp/profile.json" "$tmp/profile-signer.json"
      if [[ "$(cat "$tmp/profile-signer.json")" != "{}" ]]; then
        echo "${issuer_target}.${profile} already has a signer; left unchanged"
        continue
      fi
      # Repair a profile that was created without a complete signer.
      if [[ "$(cat "$tmp/profile.json")" != "{}" ]]; then
        method="PUT"
      fi
    fi
    profile_body="$(python3 - "$tmp/issuers.json" "$profile" "$issuer" "$tmp/profile.json" "$signer" <<'PY'
import json, sys
path, profile, issuer, existing_path, signer_path = sys.argv[1:]
data = json.load(open(path))
existing = json.load(open(existing_path))
signer = json.load(open(signer_path))
desired = (data["valera"] if issuer == "valera" else data)["profiles"][profile]
print(json.dumps({**(existing or desired), **signer}))
PY
)"
    request "$method" "${API_BASE}/v2/${issuer_target}.${profile}/issuer-service-api/credentials/profiles" "$profile_body"
  done
  case "$issuer" in
    eudi-reference) eudi_target="$issuer_target" ;;
    france-identite) france_target="$issuer_target" ;;
    d-you) dyou_target="$issuer_target" ;;
    valera) valera_target="$issuer_target" ;;
  esac
done

cat <<EOF
NUXT_ES_BASE_URL=${API_BASE}
NUXT_ES_EUDI_REF_ISSUER_TARGET=${eudi_target}
NUXT_ES_FRANCE_IDENTITE_ISSUER_TARGET=${france_target}
NUXT_ES_DYOU_ISSUER_TARGET=${dyou_target}
NUXT_ES_VALERA_ISSUER_TARGET=${valera_target}
EOF
