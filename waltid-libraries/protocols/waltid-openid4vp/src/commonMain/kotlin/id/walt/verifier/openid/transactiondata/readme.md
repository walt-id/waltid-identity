# OpenID4VP Transaction Data Components

This package contains shared transaction-data primitives used by both wallet and verifier paths.

## Shared responsibilities

- `TransactionDataDecoding`: decode base64url transaction_data items into `DecodedTransactionData` (parsed JSON + typed `TransactionDataItem`)
- `TransactionDataRequestValidator`: structural checks (non-blank type, non-empty credential_ids, holder binding requirement, supported formats) and optional type-registry enforcement
- `TransactionDataHashing`: hash algorithm resolution (`sha-256` only for now) and hash calculation
- `TransactionDataSelection`: filters transaction_data items by credential_id (`filterTransactionDataForCredentialId`)
- `TransactionDataTypeRegistry`: known type strings with optional trusted, local JSON Schemas for custom details

## Validation modes

Two entry points in `TransactionDataRequestValidator`:

- `validateRequestTransactionData(transactionData, typeRegistry, credentialQueriesById)` — used by the **wallet**. Enforces both structural rules and that each type is in the registry.
- `validateRequestTransactionDataStructure(transactionData, credentialQueriesById)` — used by the **verifier** when creating sessions. Does not apply a type registry.

Both validate the built-in `urn:eudi:sca:payment:1` payload against the pinned TS12 schema,
format assertions and product rules. For custom types, the wallet also applies any locally configured schema to the type-specific fields.
Payment normalization never replaces the original encoded hash input.

Both validate:
- `type` is non-blank
- `credential_ids` is non-empty and references valid DCQL credential query ids (when provided)
- Referenced credential queries use a supported format (`dc+sd-jwt` or `mso_mdoc`)
- Referenced credential queries require cryptographic holder binding
- `require_cryptographic_holder_binding` is not explicitly `false`
- `transaction_data_hashes_alg` values are supported (when present)

## mdoc convention

Per OID4VP (section 8.4), each transaction data type maps to its own namespace in DeviceSigned.
The wallet embeds:
- `transaction_data_hash` (CBOR byte string) — SHA-256 of the base64url-encoded transaction_data item
- `transaction_data_hash_alg` (string, optional) — included when `transaction_data_hashes_alg` is present in the request

One transaction data item per type per credential presentation is supported.

The credential's `keyAuthorizations` must authorize either the namespace or the individual element identifiers.

## Profiles

Concrete type sets and UI metadata (display names, field lists for discovery endpoints) are configured per service
(`waltid-wallet-api`, `waltid-wallet-api2`, `waltid-verifier-api2`) with `TransactionDataProfilesConfig`, and changed
at runtime with `TransactionDataProfileOverlay`. Both live here, next to `TransactionDataTypeRegistry` they produce;
service registries continue to admit by type. The mobile SDK supplies a local schema for every custom type.

## Module-local responsibilities

- Wallet-side mdoc embedding: `MdocPresenter` in `waltid-openid4vp-wallet`
- Wallet-side SD-JWT KB-JWT hashes: `WalletPresentFunctionality2` in `waltid-openid4vp-wallet`
- Verifier-side session creation validation: `VerificationSessionCreator` in `waltid-openid4vp-verifier`
- Verifier policy (mdoc hash check): `TransactionDataMdocVpPolicy` in `waltid-verification-policies2-vp`
- Verifier policy (SD-JWT hash check): SD-JWT transaction-data policy in `waltid-verification-policies2-vp`

Profile responses project the stored DTO into `TransactionDataProfileResponse`, adding optional
read-only `payloadSchema` for the built-in payment type. Storage/configuration and CRUD inputs
remain `TransactionDataProfile`. Response consumers use the projected DTO; stored-profile decoding remains strict.
See `docs/ts12-sca-payment-demo.md` for the full payload and upstream-drift maintenance contract.

All four timestamps share RFC 3339 format assertion, including offset hours up to 23 and arbitrary fractional digits. Original timestamp text is retained. Deadline comparisons use nanosecond clock precision; leap-second fractions conservatively collapse to the following UTC midnight. UI date formatters retain the original text when their supported representation cannot format it exactly.
