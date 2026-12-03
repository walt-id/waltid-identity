# Identity recovery formats

This is an internal, versioned portability format for WAL-749. It is not BIP-32, SLIP-0010,
a mnemonic format, an EUDI backup format or a FIPS-approved key-generation scheme. Changing the
following inputs or encodings requires a new version. Readers accept both versions. Version 1 keeps
the exact DID and original encoding. Version 2 represents a key-only identity with an exported key
and a required JSON null `did`. Older SDKs can read only version 1. Independent review
of the derivation and protection model is required before release.

## Envelope supplied by the provider

The lifecycle submits UTF-8 JSON, 1–4096 bytes, to a trusted `IdentityRecoveryProvider`. The provider
must supply confidentiality, integrity and access control. The bytes are **not independently encrypted
by the core**. Block Store/Keychain rely on their documented OS protection. A custom provider may
wrap these exact bytes in a reviewed authenticated envelope whose key is recoverable independently
of the original device. Neither a wallet database key nor a local non-exportable hardware key is
implicitly an envelope key.

The following version 1 record illustrates the legacy derivation fields. Both versions include defaults and reject unknown fields.

```json
{
  "format": "id.walt.identity-recovery",
  "version": 1,
  "identityId": "<random UUID assigned at creation>",
  "keyId": "<original logical wallet key ID>",
  "did": "<original did:jwk or did:key URI>",
  "publicJwk": "<original public JWK JSON string>",
  "constraints": {
    "storage": "NativeStorage",
    "authorization": {"type": "id.walt.wallet2.persistence.keys.KeyUseAuthorizationPolicy.None"},
    "confirmation": "LocalAcceptance"
  },
  "secret": {
    "type": "derived",
    "seed": "<32-byte seed, unpadded base64url>",
    "domain": "<identityId>",
    "index": 0
  }
}
```

New recoverable identities and backups of existing exportable keys use ordinary crypto2 P-256 generation. Both versions support the following exported private JWK. For a key-only backup, set `version` to `2` and `did` to JSON null in the envelope above.

```json
{"type":"exported","jwk":"<validated P-256 private JWK JSON string>"}
```

There are no credential rows, issuer tokens, database-encryption keys, old device attestations or
native aliases in this record. Native aliases are newly allocated at the destination. The logical
key ID and any associated DID remain unchanged. The expected public JWK supplies the public-key commitment;
comparison uses the decoded key, not string ordering or a replacement DID serialization.

Only general-purpose identities can submit or restore this format through the service. A record
is not evidence that an issuer permits credential-key migration. The record retains its minimum
storage destination and explicit authorization policy. Hardware requires hardware on restoration;
native storage cannot become database storage. Authorization must match an explicitly permitted
current host option. Native aliases, access groups and old device attestations are not portable policy. `HardwareGenerated` and `BackupAndCustodyDisabled`
host policies prohibit the operation independently of the record's cryptographic validity.

## Legacy derivation reader

Only version 1 accepts the legacy derived form. New creation never generates a seed/domain/index record. Existing derived records remain readable and pending submissions retry their original bytes at the same record ID.

For existing `derived` records:

1. Decode the original 32-byte seed from the record.
2. Compute `PRK = HMAC-SHA-256(key = UTF8("id.walt.wallet.identity/recovery/v1"), message = seed)`.
3. For `attempt` from 0 through 255, compute:
   `candidate = HMAC-SHA-256(PRK, UTF8("P-256/signing/" + domain + "/" + index + "/" + attempt) || 0x01)`.
4. Interpret all 32 candidate bytes as an unsigned big-endian integer `d`. Accept exactly when
   `1 <= d < n`, where P-256's subgroup order is
   `FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551`.
   Otherwise try the next counter. Exhausting the bound is an error, never a modulo reduction.
5. Compute the public point `Q = dG`. Emit a private JWK with `kty=EC`, `crv=P-256`, and exactly
   32-byte unsigned big-endian `x`, `y` and `d`, each encoded with unpadded base64url.

This is HKDF-SHA-256 extract followed by a single 32-byte expand block for each explicitly separated
retry context. Decimal integers use ASCII digits without leading zeroes; zero is `0`. `domain` is
1–128 printable non-space ASCII characters. `index` is an integer from 0 through 2^31−1. The former creation path used the identity UUID and index zero. The format retains the domain/index
rather than relying on a wallet database name or device identifier.

## Independent fixture

This seed is public test material and must never protect a real wallet:

| Input/output | Value |
| --- | --- |
| Seed bytes | `00 01 02 ... 1e 1f` |
| Domain | `wal-749-vector-1` |
| Index / accepted attempt | `0` / `0` |
| JWK `d` | `uqDwic1tOTnxFp6amne7WMZU8-6SqRMQbn95fClcK3g` |
| JWK `x` | `Wy87Jza-MAxBSOvUNi73uIaWmnTDrZ5wSTf_PqIaNYc` |
| JWK `y` | `emY2LnzjX8MeSJxPM1mP9c924_V6drBDVB9BCxDYKb8` |

The fixture was computed independently with Python HMAC and OpenSSL P-256 public-point derivation.
The shared Kotlin test checks both coordinates/scalar and domain/index separation. The fixed domain
is a test label, not the production derivation domain.

## Validation and lifecycle

Before offering or executing restoration, the SDK bounds and decodes the record, checks its format
and version, matches `identityId` to the selected provider record ID, validates the P-256 private/public
pair, rejects private JWK members in public metadata and checks the key even when `did` is null.
A version 1 DID must resolve to the expected key. A missing `did` field is invalid in both versions.
Identity IDs are 1–128 characters, logical key IDs 1–256 and DID strings 1–2048. Provider adapters impose
their own record-ID namespace rules. Unsupported fields/versions and malformed input are rejected.

The executable option retains a SHA-256 fingerprint of the validated bytes. The record is fetched
again before import; a changed fingerprint invalidates the option. The destination is rechecked
against both retained minimums and current host policy/device capabilities. Native import must preserve the original public
key and imported origin. A fresh signature is independently verified against that public key before
activation. Native generation attestation cannot be replayed or manufactured from a recovery record.

Backup submission is followed by retrieval and byte comparison. This establishes that the provider
can return the submitted record, not that a remote replica or replacement device has received it.
Retries use the same record ID. Changing providers never automatically deletes the prior copy.

Transient byte arrays are cleared where feasible. Immutable strings, library big integers, native
bridges and managed runtimes prevent a guarantee of complete zeroization. Public identity values and
ordinary app options contain no secret bytes; trusted provider implementations necessarily receive them.
