# Identity recovery format 3

The mobile SDK uses this internal format to restore one signing identity. Custom providers must
preserve the opaque record ID and bytes exactly. The SDK issues IDs with a `walt3-` prefix and a
lowercase, hyphenated UUID. Alpha01 used `walt2-`. Earlier previews used bare UUIDs. Discovery
excludes both older formats from restore and deletion. Keep the original installation if you still
need those backups. Changing a wallet ID alone does not isolate a provider account.

## Envelope supplied by the provider

The lifecycle submits UTF-8 JSON, 1–4096 bytes, to a trusted `IdentityRecoveryProvider`. The provider
must supply confidentiality, integrity and access control. The bytes are **not independently encrypted
by the core**. Block Store/Keychain rely on their documented OS protection. A custom provider may
wrap these exact bytes in a reviewed authenticated envelope whose key is recoverable independently
of the original device. Neither a wallet database key nor a local non-exportable hardware key is
implicitly an envelope key.

The SDK writes all fields, including defaults. The decoder rejects unknown fields.

```json
{
  "format": "id.walt.identity-recovery",
  "version": 3,
  "identityId": "walt3-297ba2ff-106c-4066-8ca0-f55d76b549ad",
  "keyId": "<original logical wallet key ID>",
  "did": null,
  "publicJwk": "<original public JWK JSON string>",
  "privateJwk": "<P-256 private JWK JSON string>",
  "constraints": {
    "storage": "HardwareBacked",
    "authorization": {"type": "id.walt.wallet2.persistence.keys.KeyUseAuthorizationPolicy.None"},
    "confirmation": "LocalAcceptance"
  }
}
```

This example uses placeholders for key material. The [serialization fixture](../src/androidHostTest/resources/identity-records/exported-recovery.json)
pins field names and wire values without a usable secret. The SDK exports the private JWK from a generated key.

There are no credential rows, issuer tokens, database-encryption keys, old device attestations or
native aliases in this record. Native aliases are newly allocated at the destination. The logical
key ID and any associated DID remain unchanged. For key-only identities, `did` is null. The SDK compares the decoded keys and checks any original DID.

Only general-purpose identities can submit or restore this format through the service. A record
is not evidence that an issuer permits credential-key migration. The record retains its minimum
storage destination and explicit authorization policy. Hardware requires hardware on restoration.
Native storage cannot become database storage. Authorization must match an explicitly permitted
current host option. Native aliases, access groups and old device attestations are not portable policy. `HardwareGenerated` and `BackupAndCustodyDisabled`
host policies prohibit the operation independently of the record's cryptographic validity.

## Validation and lifecycle

Before offering or executing restoration, the SDK bounds and decodes the record, checks its format
and version, matches `identityId` to the selected provider record ID, validates the P-256 private/public
pair, rejects private JWK members in public metadata and checks that any supplied DID resolves to the expected key.
Logical key IDs are 1–256 characters. A DID, when present, is 1–2048 characters. The format and version fields
are required. The decoder rejects unknown fields, unsupported versions and malformed input.

The executable option retains a SHA-256 fingerprint of the validated bytes. The record is fetched
again before import. A changed fingerprint invalidates the option. The destination is rechecked
against both retained minimums and current host policy/device capabilities. Native import must preserve the original public
key and imported origin. A fresh signature is independently verified against that public key before
activation. Native generation attestation cannot be replayed or manufactured from a recovery record.

After submission the SDK retrieves and compares the bytes. This checks provider readback.
A remote replica or replacement device may still lack the record.
Retries use the same record ID. Changing providers never automatically deletes the prior copy.

Transient byte arrays are cleared where feasible. Immutable strings, library big integers, native
bridges and managed runtimes prevent a guarantee of complete zeroization. Public identity values and
ordinary app options contain no secret bytes. Trusted provider implementations necessarily receive them.
