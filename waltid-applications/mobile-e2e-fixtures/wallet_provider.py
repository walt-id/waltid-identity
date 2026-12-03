"""Loopback-only OpenID4VCI fixture for the mobile Wallet Provider onboarding checks."""

import base64
import datetime
import json
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, utils
from cryptography.x509.oid import NameOID


def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def unb64(value):
    return base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))


def packed(value):
    return json.dumps(value, separators=(",", ":")).encode()


def sign(key, claims, **headers):
    encoded = b64(packed({"alg": "ES256", **headers})) + "." + b64(packed(claims))
    r, s = utils.decode_dss_signature(key.sign(encoded.encode(), ec.ECDSA(hashes.SHA256())))
    return encoded + "." + b64(r.to_bytes(32, "big") + s.to_bytes(32, "big"))


def inspect(jwt):
    header, payload, signature = jwt.split(".")
    return json.loads(unb64(header)), json.loads(unb64(payload)), unb64(signature)


def verify(key, jwt, typ=None):
    header, claims, signature = inspect(jwt)
    if header["alg"] != "ES256" or (typ and header.get("typ") != typ):
        raise ValueError("unexpected proof algorithm or type")
    key.verify(
        utils.encode_dss_signature(int.from_bytes(signature[:32], "big"), int.from_bytes(signature[32:], "big")),
        jwt.rsplit(".", 1)[0].encode(),
        ec.ECDSA(hashes.SHA256()),
    )
    return claims


def restore(jwk):
    if jwk["kty"] != "EC" or jwk["crv"] != "P-256" or "d" in jwk:
        raise ValueError("expected public P-256 JWK")
    return ec.EllipticCurvePublicNumbers(
        int.from_bytes(unb64(jwk["x"]), "big"),
        int.from_bytes(unb64(jwk["y"]), "big"),
        ec.SECP256R1(),
    ).public_key()


PROVIDER_PORT = 39206
REQUIRED_PORT = 39207
ORDINARY_PORT = 39208
SERVICE_PATH = "/v2/demo.wallet.provider/wallet-provider-api/units"
# Public test marker accepted only by this loopback fixture. Signing keys and offers are ephemeral.
FIXTURE_AUTH = "Bearer fixture-session"
NONCE = uuid.uuid4().hex
CONFIG = "fixture-credential"
WIA_TYPE = "oauth-client-attestation+jwt"
KA_TYPE = "key-attestation+jwt"
provider_key = ec.generate_private_key(ec.SECP256R1())
issuer_key = ec.generate_private_key(ec.SECP256R1())
name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Demo Wallet Provider")])
now = datetime.datetime.now(datetime.timezone.utc)
certificate = (
    x509.CertificateBuilder()
    .issuer_name(name)
    .subject_name(name)
    .not_valid_before(now - datetime.timedelta(minutes=1))
    .not_valid_after(now + datetime.timedelta(hours=2))
    .serial_number(x509.random_serial_number())
    .public_key(provider_key.public_key())
    .sign(provider_key, hashes.SHA256())
)
chain = [base64.b64encode(certificate.public_bytes(serialization.Encoding.DER)).decode()]
units = {}
tokens = {}
used_codes = set()


class Fixture(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def send_json(self, body, status=200):
        raw = packed(body)
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    @property
    def origin(self):
        return "http://" + self.headers["Host"]

    @property
    def required(self):
        return self.server.server_port == REQUIRED_PORT

    def do_GET(self):
        path = urlsplit(self.path).path
        print(f"{self.server.server_port} GET {path}", flush=True)
        if path == "/health":
            return self.send_json({"ready": True})
        if path == "/offer-body" and self.server.server_port != PROVIDER_PORT:
            offer = {
                "credential_issuer": self.origin,
                "credential_configuration_ids": [CONFIG],
                "grants": {"urn:ietf:params:oauth:grant-type:pre-authorized_code": {"pre-authorized_code": uuid.uuid4().hex}},
            }
            return self.send_json(offer)
        if path == "/.well-known/openid-credential-issuer":
            return self.send_json({
                "credential_issuer": self.origin,
                "credential_endpoint": self.origin + "/credential",
                "nonce_endpoint": self.origin + "/nonce",
                "display": [{"name": "Attestation Test Issuer" if self.required else "Ordinary Test Issuer", "locale": "en-US"}],
                "credential_configurations_supported": {CONFIG: {
                    "format": "jwt_vc_json",
                    "display": [{"name": "Provider Test Credential" if self.required else "Ordinary Test Credential", "locale": "en-US"}],
                    "credential_definition": {"type": ["VerifiableCredential", "TestCredential"]},
                    "cryptographic_binding_methods_supported": ["jwk"],
                    "proof_types_supported": {"jwt": {
                        "proof_signing_alg_values_supported": ["ES256"],
                        **({"key_attestations_required": {}} if self.required else {}),
                    }},
                }},
            })
        if path in ("/.well-known/oauth-authorization-server", "/.well-known/openid-configuration"):
            return self.send_json({
                "issuer": self.origin,
                "token_endpoint": self.origin + "/token",
                "response_types_supported": ["code"],
                "grant_types_supported": ["urn:ietf:params:oauth:grant-type:pre-authorized_code"],
                "authorization_details_types_supported": ["openid_credential"],
                "pre-authorized_grant_anonymous_access_supported": not self.required,
                "client_attestation_signing_alg_values_supported": ["ES256"],
                "client_attestation_pop_signing_alg_values_supported": ["ES256"],
                "token_endpoint_auth_methods_supported": ["attest_jwt_client_auth"] if self.required else ["none"],
            })
        return self.send_json({"error": "not_found"}, 404)

    def do_POST(self):
        path = urlsplit(self.path).path
        print(f"{self.server.server_port} POST {path}", flush=True)
        raw = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        try:
            if self.server.server_port == PROVIDER_PORT:
                return self.provider(path, raw)
            if path == "/token":
                return self.token(raw)
            if path == "/nonce":
                return self.send_json({"c_nonce": NONCE})
            if path == "/credential":
                return self.credential(raw)
        except Exception as error:
            print(f"{self.server.server_port} {path}: rejected {type(error).__name__}", flush=True)
            return self.send_json({"error": "invalid_request"}, 400)
        return self.send_json({"error": "not_found"}, 404)

    def provider(self, path, raw):
        if self.headers.get("Authorization") != FIXTURE_AUTH:
            print("provider: rejected authentication before activation", flush=True)
            return self.send_json({"error": "unauthorized"}, 401)
        body = json.loads(raw)
        if path == SERVICE_PATH:
            if body.get("unit_id") is not None or body["composition"] != "wia_ka" or body["mint"] != "wia":
                raise ValueError("unexpected activation input")
            unit = "fixture-unit-" + uuid.uuid4().hex[:12]
            units[unit] = (body["client_id"], body["instance_jwk"])
            print("provider: assigned " + unit, flush=True)
            return self.send_json({"unit_id": unit, "state": "operational", "wia": self.wia(unit)})
        if not path.startswith(SERVICE_PATH + "/"):
            return self.send_json({"error": "not_found"}, 404)
        unit, action = path.removeprefix(SERVICE_PATH + "/").split("/")
        if unit not in units:
            raise ValueError("unknown provider-issued unit")
        if action == "wua" and body["need"] == "wia":
            return self.send_json({"unit_id": unit, "wia": self.wia(unit)})
        if action not in ("wua", "refresh") or body["credential_issuer"].split(":")[-1] != str(REQUIRED_PORT):
            raise ValueError("unexpected attestation scope")
        keys = body.get("sign_attested_keys") or body["attested_keys"]
        moment = int(time.time())
        ka = sign(provider_key, {
            "iss": self.origin,
            "iat": moment,
            "exp": moment + 300,
            "nonce": body["nonce"],
            "attested_keys": keys,
            "unit": unit,
        }, typ=KA_TYPE, x5c=chain)
        print("provider: signed issuer-bound key attestation for " + unit, flush=True)
        return self.send_json({"unit_id": unit, "ka": ka})

    def wia(self, unit):
        client, jwk = units[unit]
        moment = int(time.time())
        return sign(provider_key, {
            "iss": self.origin,
            "sub": client,
            "cnf": {"jwk": jwk},
            "iat": moment,
            "exp": moment + 300,
            "unit": unit,
        }, typ=WIA_TYPE, x5c=chain)

    def token(self, raw):
        client = None
        unit = None
        if self.required:
            attestation = self.headers.get("OAuth-Client-Attestation")
            pop = self.headers.get("OAuth-Client-Attestation-PoP")
            if not attestation or not pop:
                print("required issuer: rejected token request without attestation", flush=True)
                return self.send_json({"error": "invalid_client"}, 401)
            wia = verify(provider_key.public_key(), attestation, WIA_TYPE)
            unit = wia["unit"]
            client, key = units[unit]
            if wia["cnf"]["jwk"] != key or wia["sub"] != client or wia["exp"] <= time.time():
                raise ValueError("invalid instance attestation")
            pop_claims = verify(restore(key), pop)
            if pop_claims["aud"] != self.origin or pop_claims["iss"] != client:
                raise ValueError("invalid instance PoP binding")
            print("required issuer: verified provider signature and instance PoP", flush=True)
        code = parse_qs(raw.decode())["pre-authorized_code"][0]
        if code in used_codes:
            return self.send_json({"error": "invalid_grant"}, 400)
        used_codes.add(code)
        access = uuid.uuid4().hex
        tokens[access] = (self.server.server_port, unit, client)
        return self.send_json({"access_token": access, "token_type": "Bearer"})

    def credential(self, raw):
        access = self.headers["Authorization"].split()[-1]
        port, unit, _ = tokens.pop(access)
        if port != self.server.server_port:
            raise ValueError("wrong token audience")
        proof = json.loads(raw)["proofs"]["jwt"][0]
        header, _, _ = inspect(proof)
        holder = header.get("jwk")
        if self.required:
            ka = verify(provider_key.public_key(), header["key_attestation"], KA_TYPE)
            if ka["nonce"] != NONCE or ka["unit"] != unit or ka["exp"] <= time.time():
                raise ValueError("invalid key attestation binding")
            holder = holder or ka["attested_keys"][0]
            if holder not in ka["attested_keys"]:
                raise ValueError("attested key does not match proof key")
        elif "key_attestation" in header:
            raise ValueError("ordinary issuance received an unnecessary attestation")
        claims = verify(restore(holder), proof)
        if claims.get("aud") != self.origin or claims.get("nonce") != NONCE:
            raise ValueError("wrong proof audience or nonce")
        moment = int(time.time())
        credential = sign(issuer_key, {
            "iss": self.origin,
            "sub": "fixture-holder",
            "iat": moment,
            "jti": "urn:uuid:" + str(uuid.uuid4()),
            "vc": {
                "@context": ["https://www.w3.org/2018/credentials/v1"],
                "type": ["VerifiableCredential", "TestCredential"],
                "credentialSubject": {"id": "fixture-holder", "name": "Demo Holder"},
                "cnf": {"jwk": holder},
            },
        })
        print("required issuer: verified provider signature, nonce and proof key, then issued"
              if self.required else "ordinary issuer: verified unattested proof and issued", flush=True)
        return self.send_json({"credentials": [{"credential": credential}]})


servers = [ThreadingHTTPServer(("127.0.0.1", port), Fixture) for port in (PROVIDER_PORT, REQUIRED_PORT, ORDINARY_PORT)]
for server in servers:
    threading.Thread(target=server.serve_forever, daemon=True).start()
print("loopback provider and two issuer fixtures ready", flush=True)
threading.Event().wait()
