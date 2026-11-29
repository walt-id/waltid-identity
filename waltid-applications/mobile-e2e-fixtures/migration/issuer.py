#!/usr/bin/env python3
"""Loopback-only OID4VCI issuer and OID4VP verifier for synthetic wallet migration QA."""
import argparse
import hashlib
import html
import json
import secrets
import sys
import time
from pathlib import Path
from threading import RLock
from urllib.parse import parse_qs, urlencode, urlsplit
from http.server import HTTPServer

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "status"))
from issuer import GRANT, FixtureError, Handler, Issuer, b64, encoded, unb64
from history_verifier import HistoryVerifier
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature, encode_dss_signature

TYPES = {"pass": "urn:example:migration:visitor", "pid": "urn:eudi:pid:wal1874:test", "badge": "urn:example:migration:staff"}


class MigrationIssuer(Issuer):
    def __init__(self, origin):
        self.url = origin
        self.key = ec.generate_private_key(ec.SECP256R1())
        numbers = self.key.public_key().public_numbers()
        self.jwk = {"kty": "EC", "crv": "P-256", "x": b64(numbers.x.to_bytes(32)), "y": b64(numbers.y.to_bytes(32))}
        self.lock = RLock()
        self.offers, self.tokens, self.nonces, self.presentations = {}, {}, {}, {}
        self.issued, self.verified = [], []
        self.authorization_states, self.codes, self.pending = {}, {}, {}
        self.deferred_tokens = set()
        self.mixed_remaining = {}
        self.deferred_deliveries = 0
        self.protocol_requests = {path: 0 for path in ("/token", "/credential", "/deferred")}
        self.interop_password = secrets.token_urlsafe(24)
        self.documents = {}
        self.outage, self.values = False, {}
        self.history_verifier = HistoryVerifier(origin)

    def profiles(self):
        return [{"authority": {"type": "sd-jwt-vc", "credentialIssuer": self.url, "signedIssuer": self.url,
                               "publicJwk": encoded(self.jwk).decode()},
                 "credentialType": value, "issuerName": "Migration Test Issuer", "identifierScheme": "urn:example:test-issuers",
                 "identifier": "wal1874", "issuerType": "PIDProvider" if key == "pid" else "NonQEAAProvider",
                 "supplyPointURL": self.url + "/service/" + key, "permitsValueTransfer": key == "pass"} for key, value in TYPES.items()]

    def metadata(self):
        configs = {}
        for name, value in TYPES.items():
            config = {"format": "dc+sd-jwt", "vct": value, "scope": name, "credential_signing_alg_values_supported": ["ES256"],
                      "credential_metadata": {"display": [{"name": {"pid": "Test PID", "badge": "Staff badge", "pass": "Visitor pass"}[name]}]}}
            if name != "pass":
                config.update(cryptographic_binding_methods_supported=["jwk"], proof_types_supported={"jwt": {"proof_signing_alg_values_supported": ["ES256"]}})
            configs[name] = config
        return {"credential_issuer": self.url, "display": [{"name": "Migration Test Issuer", "locale": "en"}],
                "credential_endpoint": self.url + "/credential", "deferred_credential_endpoint": self.url + "/deferred", "nonce_endpoint": self.url + "/nonce", "credential_configurations_supported": configs}

    def offer(self, configuration):
        configurations = ["pid", "badge"] if configuration == "mixed" else [configuration]
        if any(item not in TYPES for item in configurations):
            raise FixtureError("unknown_configuration")
        code = self.remember(self.offers, configuration)
        value = {"credential_issuer": self.url, "credential_configuration_ids": configurations, "grants": {GRANT: {"pre-authorized_code": code}}}
        return {"credentialOffer": "openid-credential-offer://?" + urlencode({"credential_offer": encoded(value).decode()})}

    def authorization_offer(self):
        state = self.remember(self.authorization_states, True)
        value = {"credential_issuer": self.url, "credential_configuration_ids": ["pid"],
                 "grants": {"authorization_code": {"issuer_state": state}}}
        return {"credentialOffer": "openid-credential-offer://?" + urlencode({"credential_offer": encoded(value).decode()})}

    def authorize(self, parameters):
        state = parameters["issuer_state"][0]
        self.lookup(self.authorization_states, state)
        if (parameters["response_type"] != ["code"] or parameters["code_challenge_method"] != ["S256"]
                or parameters["redirect_uri"] != ["wallet1876://callback"]):
            raise FixtureError("invalid_authorization")
        client = parameters["client_id"][0]
        code = self.remember(self.codes, (client, parameters["code_challenge"][0]))
        del self.authorization_states[state]
        query = urlencode({"code": code, "state": parameters["state"][0], "iss": self.url})
        return {"callback": "wallet1876://callback?" + query}

    def token(self, parameters):
        if parameters.get("grant_type") != ["authorization_code"]:
            return super().token(parameters)
        code = parameters["code"][0]
        client, challenge = self.lookup(self.codes, code)
        if (parameters.get("client_id") != [client] or parameters.get("redirect_uri") != ["wallet1876://callback"]
                or b64(hashlib.sha256(parameters["code_verifier"][0].encode()).digest()) != challenge):
            raise FixtureError("invalid_grant")
        del self.codes[code]
        token = self.remember(self.tokens, ("pid", client))
        self.deferred_tokens.add(token)
        return {"access_token": token, "token_type": "Bearer", "expires_in": 300}

    def credential(self, token, request):
        grant, client_id = self.lookup(self.tokens, token)
        config = request.get("credential_configuration_id")
        allowed = self.mixed_remaining.setdefault(token, {"pid", "badge"}) if grant == "mixed" else (grant,)
        if config not in allowed:
            raise FixtureError("unknown_credential_configuration")
        now = int(time.time())
        disclosure = b64(encoded([secrets.token_urlsafe(16), "given_name", "Alex"]))
        payload = {"iss": self.url, "iat": now, "exp": now + 86400, "jti": secrets.token_hex(16), "vct": TYPES[config],
                   "_sd_alg": "sha-256", "_sd": [b64(hashlib.sha256(disclosure.encode()).digest())]}
        disclosures = [disclosure]
        if config == "pid":
            for field, value in (("family_name", "Example"), ("birth_date", "2000-01-01")):
                disclosures.append(b64(encoded([secrets.token_urlsafe(16), field, value])))
            payload["age_over_18"] = True
            payload["_sd"] = [b64(hashlib.sha256(item.encode()).digest()) for item in disclosures]
        if config != "pass":
            proofs = request.get("proofs", {}).get("jwt", [])
            if len(proofs) != 1:
                raise FixtureError("invalid_proof")
            holder, nonce = self.holder(proofs[0], client_id)
            payload["cnf"] = {"jwk": holder}
            del self.nonces[nonce]
        header = {"alg": "ES256", "typ": "dc+sd-jwt"}
        signing_input = b64(encoded(header)) + "." + b64(encoded(payload))
        r, s = decode_dss_signature(self.key.sign(signing_input.encode(), ec.ECDSA(hashes.SHA256())))
        wire = signing_input + "." + b64(r.to_bytes(32) + s.to_bytes(32)) + "~" + "~".join(disclosures) + "~"
        self.issued.append(config)
        if grant == "mixed":
            allowed.remove(config)
            if not allowed:
                del self.mixed_remaining[token]
        if grant != "mixed" or not allowed:
            del self.tokens[token]
        return {"credentials": [{"credential": wire}]}

    def history_request(self, mismatch):
        nonce = secrets.token_urlsafe(24)
        client = self.history_verifier.client_id(b64, mismatch)
        state = self.remember(self.presentations, (nonce, True, client))
        return self.history_verifier.request(self.url, state, nonce, TYPES["pid"], b64, encoded, client)

    def presentation(self, bound=False):
        nonce = secrets.token_urlsafe(24)
        state = self.remember(self.presentations, (nonce, bound, None))
        endpoint = self.url + "/response"
        query = {"credentials": [{"id": "pid" if bound else "visitor", "format": "dc+sd-jwt", "meta": {"vct_values": [TYPES["pid" if bound else "pass"]]},
                                   "require_cryptographic_holder_binding": bound, "claims": [{"path": ["given_name"]}]}]}
        return {"request": "openid4vp://?" + urlencode({"client_id": "redirect_uri:" + endpoint, "response_uri": endpoint,
            "response_type": "vp_token", "response_mode": "direct_post", "nonce": nonce, "state": state,
            "dcql_query": encoded(query).decode()})}

    def verify(self, fields):
        state = fields["state"][0]
        nonce, bound, history_client = self.lookup(self.presentations, state)
        wire = json.loads(fields["vp_token"][0])["pid" if bound else "visitor"][0]
        jwt, *disclosures = wire.split("~")
        head, body, signature = jwt.split(".")
        raw = unb64(signature)
        self.key.public_key().verify(encode_dss_signature(int.from_bytes(raw[:32]), int.from_bytes(raw[32:])),
                                     (head + "." + body).encode(), ec.ECDSA(hashes.SHA256()))
        claims = json.loads(unb64(body))
        if claims["iss"] != self.url or claims["vct"] != TYPES["pid" if bound else "pass"] or claims["exp"] < time.time():
            raise FixtureError("unexpected_credential")
        if bound:
            proof = disclosures.pop()
            protected, payload, signature = proof.split(".")
            header = json.loads(unb64(protected))
            proof_claims = json.loads(unb64(payload))
            sd_hash = b64(hashlib.sha256(wire[:len(wire) - len(proof)].encode()).digest())
            if (header.get("alg") != "ES256" or header.get("typ") != "kb+jwt" or proof_claims.get("sd_hash") != sd_hash
                    or proof_claims.get("aud") != (history_client or "redirect_uri:" + self.url + "/response")
                    or proof_claims.get("nonce") != nonce or abs(time.time() - proof_claims["iat"]) > 300):
                raise FixtureError("invalid_holder_proof")
            # Verify against the key inside the original issuer-signed credential.
            holder = claims["cnf"]["jwk"]
            if holder["kty"] != "EC" or holder["crv"] != "P-256":
                raise FixtureError("unexpected_holder_key")
            public = ec.EllipticCurvePublicNumbers(int.from_bytes(unb64(holder["x"]), "big"),
                int.from_bytes(unb64(holder["y"]), "big"), ec.SECP256R1()).public_key()
            raw = unb64(signature)
            if len(raw) != 64:
                raise FixtureError("invalid_holder_proof")
            public.verify(encode_dss_signature(int.from_bytes(raw[:32], "big"), int.from_bytes(raw[32:], "big")),
                          (protected + "." + payload).encode(), ec.ECDSA(hashes.SHA256()))
        if not any(b64(hashlib.sha256(value.encode()).digest()) in claims["_sd"] and
                   json.loads(unb64(value))[1:] == ["given_name", "Alex"] for value in disclosures if value):
            raise FixtureError("missing_disclosure")
        if history_client:
            names = {k for k in claims if k not in ("iss", "iat", "exp", "jti", "vct", "cnf", "_sd", "_sd_alg")}
            for disclosure in filter(None, disclosures):
                if b64(hashlib.sha256(disclosure.encode()).digest()) not in claims["_sd"]:
                    raise FixtureError("unverified_disclosure")
                names.add(json.loads(unb64(disclosure))[1])
            self.history_verifier.results[state] = sorted(names)
        del self.presentations[state]
        self.verified.append(claims["jti"])
        return {}


class MigrationHandler(Handler):
    def dispatch(self, method):
        path = urlsplit(self.path).path
        fixture = self.server.fixture
        try:
            if method == "GET" and path == "/persistence/offer":
                return self.reply(fixture.authorization_offer())
            if method == "GET" and path == "/authorize":
                return self.reply(fixture.authorize(parse_qs(urlsplit(self.path).query)))
            if method == "GET" and path == "/.well-known/oauth-authorization-server":
                return self.reply({"issuer": fixture.url, "authorization_endpoint": fixture.url + "/authorize",
                    "token_endpoint": fixture.url + "/token", "grant_types_supported": [GRANT, "authorization_code"],
                    "response_types_supported": ["code"], "code_challenge_methods_supported": ["S256"],
                    "token_endpoint_auth_methods_supported": ["none"], "pre-authorized_grant_anonymous_access_supported": True})
            bearer = self.headers.get("Authorization", "").removeprefix("Bearer ")
            if method == "POST" and path in fixture.protocol_requests:
                fixture.protocol_requests[path] += 1
            if method == "POST" and path in ("/credential", "/deferred"):
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= 65536:
                    raise FixtureError("invalid_request")
                body = json.loads(self.rfile.read(length))
                if path == "/credential":
                    grant, _ = fixture.lookup(fixture.tokens, bearer)
                    credential = fixture.credential(bearer, body)
                    if bearer not in fixture.deferred_tokens and not (
                            grant == "mixed" and body.get("credential_configuration_id") == "badge"):
                        return self.reply(credential)
                    transaction = fixture.remember(fixture.pending, (bearer, credential))
                    fixture.deferred_tokens.discard(bearer)
                    return self.reply({"transaction_id": transaction, "interval": 1}, 202)
                tx = body["transaction_id"]
                expected, result = fixture.lookup(fixture.pending, tx)
                if bearer != expected:
                    raise FixtureError("invalid_token")
                del fixture.pending[tx]
                fixture.deferred_deliveries += 1
                return self.reply(result)
            if method == "GET" and path == "/interop":
                return self.reply({"passphrase": fixture.interop_password})
            if path in ("/interop/kotlin", "/interop/swift"):
                if method == "POST":
                    length = int(self.headers.get("Content-Length", "0"))
                    if not 0 < length <= 5_594_456:
                        raise FixtureError("invalid_test_document")
                    fixture.documents[path] = self.rfile.read(length)
                    return self.reply({})
                if method == "GET" and path in fixture.documents:
                    return self.reply(fixture.documents[path], content_type="application/octet-stream")
                return self.reply({"error": "no_document"}, 404)
            if method == "GET" and path == "/history/trust":
                return self.reply({"pem": fixture.history_verifier.anchor})
            if method == "GET" and path in ("/history/presentation", "/history/mismatched-client"):
                return self.reply(fixture.history_request(path.endswith("mismatched-client")))
            if method == "GET" and path.startswith("/history/result/"):
                return self.reply({"fields": fixture.history_verifier.results.get(path.rsplit("/", 1)[1], [])})
            if method == "GET" and path == "/profiles":
                return self.reply(fixture.profiles())
            if method == "GET" and path == "/counts":
                return self.reply({"issued": fixture.issued, "verified": len(fixture.verified), "deferredDeliveries": fixture.deferred_deliveries, "protocolRequests": fixture.protocol_requests})
            if method == "GET" and path == "/verify":
                request = html.escape(fixture.presentation()["request"], quote=True)
                page = f'<!doctype html><title>Migration Test Verifier</title><h1>Visitor pass</h1><a href="{request}">Present given name</a>'
                return self.reply(page.encode(), content_type="text/html; charset=utf-8")
            if method == "GET" and path in ("/presentation", "/presentation/bound"):
                return self.reply(fixture.presentation(bound=path.endswith("/bound")))
            if method == "GET" and path.startswith(("/offer/", "/service/")):
                offer = fixture.offer(path.rsplit("/", 1)[1])
                if path.startswith("/offer/"):
                    return self.reply(offer)
                url = html.escape(offer["credentialOffer"], quote=True)
                page = f'<!doctype html><title>Migration Test Issuer</title><h1>Migration Test Issuer</h1><a href="{url}">Open credential offer</a><p>Copy the offer into the selected wallet issuer request.</p><textarea readonly>{url}</textarea>'
                return self.reply(page.encode(), content_type="text/html; charset=utf-8")
            if method == "POST" and path == "/response":
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= 65536:
                    raise FixtureError("invalid_request")
                return self.reply(fixture.verify(parse_qs(self.rfile.read(length).decode())))
        except Exception:
            return self.reply({"error": "invalid_fixture_request"}, 400)
        super().dispatch(method)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18740)
    parser.add_argument("--profiles", required=True, type=Path, help="Output public trust profiles for QA builds")
    parser.add_argument("--wrpac-anchor", type=Path, help="Write the disposable public verifier CA for QA builds")
    options = parser.parse_args()
    server = HTTPServer(("127.0.0.1", options.port), MigrationHandler)
    server.control = False
    server.fixture = MigrationIssuer(f"http://localhost:{server.server_port}")
    if options.wrpac_anchor:
        options.wrpac_anchor.write_text(server.fixture.history_verifier.anchor)
    options.profiles.write_bytes(encoded(server.fixture.profiles()))
    print(f"Migration fixture ready at {server.fixture.url}", flush=True)
    server.serve_forever()
