"""Disposable WRPAC and a signed OpenID4VP request for the loopback Wallet Unit fixture."""
from base64 import b64encode
from datetime import datetime, timedelta, timezone
from hashlib import sha256
from time import time
from urllib.parse import urlencode

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
from cryptography.x509.oid import AuthorityInformationAccessOID, NameOID, ObjectIdentifier


class HistoryVerifier:
    def __init__(self, origin):
        self.key = ec.generate_private_key(ec.SECP256R1())
        ca_key = ec.generate_private_key(ec.SECP256R1())
        now = datetime.now(timezone.utc)

        def name(legal, registration):
            return x509.Name([x509.NameAttribute(NameOID.COUNTRY_NAME, "AT"),
                              x509.NameAttribute(NameOID.ORGANIZATION_NAME, legal),
                              x509.NameAttribute(NameOID.COMMON_NAME, legal),
                              x509.NameAttribute(ObjectIdentifier("2.5.4.97"), registration)])

        def certificate(subject, issuer, public):
            return (x509.CertificateBuilder().subject_name(subject).issuer_name(issuer).public_key(public)
                    .serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(days=1))
                    .not_valid_after(now + timedelta(days=2))
                    .add_extension(x509.SubjectKeyIdentifier.from_public_key(public), critical=False))

        ca_name = name("Synthetic Wallet QA Root", "NTRAT-QA-ROOT")
        ca = (certificate(ca_name, ca_name, ca_key.public_key())
              .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
              .add_extension(x509.KeyUsage(False, False, False, False, False, True, True, False, False), critical=True)
              .sign(ca_key, hashes.SHA256()))
        self.anchor = ca.public_bytes(serialization.Encoding.PEM).decode()
        self.leaf = (certificate(name("Synthetic History Verifier", "NTRAT-QA-1166"), ca_name, self.key.public_key())
                     .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
                     .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False)
                     .add_extension(x509.KeyUsage(True, False, False, False, False, False, False, False, False), critical=True)
                     .add_extension(x509.CertificatePolicies([x509.PolicyInformation(ObjectIdentifier("0.4.0.194118.1.2"), None)]), critical=False)
                     .add_extension(x509.SubjectAlternativeName([x509.RFC822Name("qa@example.invalid")]), critical=False)
                     .add_extension(x509.AuthorityInformationAccess([
                         x509.AccessDescription(AuthorityInformationAccessOID.CA_ISSUERS, x509.UniformResourceIdentifier(origin + "/history/ca")),
                         x509.AccessDescription(AuthorityInformationAccessOID.OCSP, x509.UniformResourceIdentifier(origin + "/history/ocsp"))]), critical=False)
                     .sign(ca_key, hashes.SHA256()).public_bytes(serialization.Encoding.DER))
        self.results = {}

    def client_id(self, b64, mismatch):
        return "x509_hash:" + b64(sha256(self.leaf if not mismatch else b"different fixture leaf").digest())

    def request(self, origin, state, nonce, vct, b64, encoded, client):
        fields = ["age_over_18", "given_name", "family_name", "birth_date"]
        query = {"credentials": [{"id": "pid", "format": "dc+sd-jwt", "meta": {"vct_values": [vct]},
                                  "claims": [{"id": key, "path": [key]} for key in fields],
                                  "claim_sets": [fields, fields[:-1]]}]}
        now = int(time())
        claims = {"client_id": client, "response_type": "vp_token", "response_mode": "direct_post",
                  "response_uri": origin + "/response", "nonce": nonce, "state": state, "iat": now,
                  "exp": now + 180, "aud": "https://self-issued.me/v2", "dcql_query": query,
                  "client_metadata": {"vp_formats_supported": {"dc+sd-jwt": {}}}}
        header = {"typ": "oauth-authz-req+jwt", "alg": "ES256", "x5c": [b64encode(self.leaf).decode()]}
        parts = b64(encoded(header)) + "." + b64(encoded(claims))
        r, s = decode_dss_signature(self.key.sign(parts.encode(), ec.ECDSA(hashes.SHA256())))
        signed = parts + "." + b64(r.to_bytes(32, "big") + s.to_bytes(32, "big"))
        return {"state": state, "request": "openid4vp://?" + urlencode({"client_id": client, "request": signed})}
