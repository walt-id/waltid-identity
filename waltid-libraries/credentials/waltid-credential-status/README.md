# Credential status

Shared, authenticated credential-status evaluation for wallet observations and verifier policies.
`waltid-verification-policies2` re-exports the existing status helper packages from this module;
policy acceptance remains in the policy module. Wallet apps consume the composed status APIs in
`waltid-openid4vc-wallet` or the mobile SDK rather than interpreting status bits themselves.

## Supported profiles

| Reference | Supported list/proof | Meaning |
| --- | --- | --- |
| Token Status List | Signed JWT or CWT, draft-ietf-oauth-status-list-21 | 0 clear, 1 invalid, 2 suspended; 3 and 12–15 application-specific; other unassigned values reserved |
| ISO MSO `status_list` | Signed CWT, protected certificate chain, one-bit profile | Clear or revoked; authenticated MSO trust point or issuing CA authorizes the signer |
| W3C Bitstring Status List | Signed JWT status-list credential | Purpose-aware revocation, suspension, refresh or application-specific value |
| Legacy StatusList2021 | Signed JWT status-list credential, single-bit profile | Revocation/suspension; other purpose strings remain extensions |

The W3C wallet profile requires at least 131,072 entries, so its minimum expanded size scales with
`statusSize`. A supplied list credential ID must match the referenced URL; the ID may be omitted.
Signed one-or-more purposes are matched exactly, and declared list/entry sizes must agree.
Other methods and unsupported proof forms are explicit results. They are never treated as clear.
SD-JWT VC requests only JWT status-list tokens; the ISO MSO profile requests only CWT.
Generic Token Status List references accept JWT or CWT, while W3C profiles request VC JWT.
Negotiation does not replace signature, authority or profile validation of the returned list.
When Verifier2 applies `etsi-trust-list` and `credential-status` to the same JWT credential,
a leaf-only `x5c` can use the direct issuing CA established by the ETSI certificate path.
The status signer must have a currently valid certificate issued by that CA with
`id-kp-oauthStatusSigning`. For a remote registry, its accepted chain decision must supply
`DIRECT_ISSUING_CA` evidence containing the Base64 DER certificate.

For a German PID SD-JWT (`urn:eudi:pid:de:1`) checked by both policies, Verifier2 requires the
credential chain to match `PID/Issuance` and the status JWT chain to match `PID/Revocation`
under the same provider entry in the same ETSI PID list. The two services may use different
CAs. A status signer with no extended key usage can qualify through the revocation service.
Linked and remote registries must return matching `PID_PROVIDER_ENTRY` evidence on both
accepted CA paths. Refresh previously imported PID lists after upgrading the registry.
[German PID verifier guidelines, V-03 and V-19](https://bmi.usercontent.opencode.de/eudi-wallet/developer-guide/rp/policies/pid_verifier_guidelines/)

Standards references: [Token Status List draft 21](https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html)
and [Bitstring Status List v1.0](https://www.w3.org/TR/2025/REC-vc-bitstring-status-list-20250515/).
This is a profile list, not a claim of full ISO, EUDI or W3C proof-suite conformance.

## Observation and acceptance

The suspending `CredentialStatusResolver.discover` reparses canonical signed bytes locally, before
deciding whether references exist. A mutable stored projection cannot hide or replace those references.
`resolve` authenticates the
credential containing the reference, then authenticates and authorizes the list signer, validates
applicability and validity, and reads the applicable value. A byte-cache hit still requires the
current credential's signer authorization. Creating a resolver or reading metadata makes no request.

`CredentialStatus` is either `References` or an explicit `DiscoveryFailed`. Identifiable malformed
and unsupported entries preserve useful siblings; an empty reference collection means no status
was provided. Each entry owns its protocol and `Check<V>`: Token status, MSO clear/revoked, Bitstring
unsigned byte, or legacy Boolean. W3C purposes live on their owning entry, with separate Bitstring
and legacy types. Meaning is derived rather than supplied on an observation.

A check is `NotChecked`, `Observed`, `Failed` with optional previous evidence, or `Conflict` with
retained irreversible evidence. Observations carry their original check/freshness/validity times.
Not-yet-valid and rate-limited failures carry eligibility deadlines; they are distinct from expiry.
Legacy extensions named `refresh` do not acquire Bitstring update or irreversible semantics.

`status.presentation(at)` derives shared kind, issue, freshness, coverage, per-reference facts and an
opaque `advisoryRevision`. Its separate wire DTO is display data, never authority to override the
assessment. Known wire cases validate protocol-specific values, fields, identities and lifetimes;
deserialization does not itself authenticate evidence. Collections are detached from caller inputs.
Consumers carry the producer revision unchanged; timestamp-only changes with unchanged review
semantics do not invalidate it. A secondary warning can change it even under a stronger headline.
A clear observation is not proof that the credential is unexpired, trusted or acceptable to a verifier.

## Network, cache and lifecycle

Use one resolver per wallet/trust configuration. The caller owns its coroutine scope and a dedicated,
unauthenticated HTTP client. The resolver derives a client with redirect and outgoing credential
guards; closing the resolver closes that derived client, not the caller's client. Caller-supplied
clients must still enforce private-network/egress policy and disable external body caches and logging.
The wallet service's default client uses the shared `WebDataFetcher` private-network guard.

Default limits are 10 seconds per list request, 30 seconds per credential resolution, four concurrent
resolutions/requests, 2 MiB per response, 8 MiB expanded data, 16 MiB/64 lists in each bounded cache,
and 64 references per credential. `CredentialStatusLimits` permits bounded host overrides.
Response limits apply while streaming, including with a caller-supplied client. Issuer backoff
retains at most `maxCachedLists` URL deadlines; overflow conservatively pauses network work until
its latest deadline rather than dropping an active limit. Expired entries are pruned.
HTTPS endpoints cannot contain user information or fragments. Cancellation releases only the
caller's ownership of coalesced work; the last owner cancels it.

Freshness is capped by signed validity, list TTL, HTTP freshness and the local maximum (one hour).
The local fallback is 15 minutes. W3C TTL is milliseconds; Token Status List TTL is seconds.
Body caches, conditional validators, coalesced requests and batch reuse are scoped to the URL and
accepted representation. Endpoint backoff remains shared across representations.
Force bypasses freshness reuse for eligible work and supports conditional requests; validity,
backoff and host execution limits still apply. A 304 cannot extend signed
validity; a 304 without a reusable body causes an unconditional retry. `no-cache` requires HTTP
revalidation without itself expiring a newly checked observation; `no-store` forbids body reuse after the active batch and persisted observations from
that response. Rate limiting and resource limits return typed failures.

An explicit `CredentialStatusRefreshSession` can share authenticated response bytes within one
bounded refresh batch, including immediate-expiry/no-store responses. Close it in `finally` after
admitting that batch. It rejects later resolutions, expires after the resolution timeout, bounds
total retained bytes and list count, and releases resources after admitted work leaves.
It is not a reusable application cache or a scheduler.

## Wallet integration

The [core wallet](../../protocols/waltid-openid4vc-wallet/README.md) owns snapshots, persistence,
per-record coalescing and explicit IfDue/Force refresh. Its snapshots expose an optional
`nextRefreshAt` under current freshness/backoff, so hosts can schedule due work while active. The [mobile facade](../../protocols/waltid-openid4vc-wallet-mobile/README.md)
adds Kotlin Flow and the [Swift SDK](../../protocols/waltid-wallet-sdk-ios/README.md) adds a bounded
native stream. Hosts own foreground/manual triggers, preferences and any future background scheduling.

Managed stores persist only minimal last-known observations under the credential fingerprint and
trust-policy identity. Snapshot schema 2 discards incompatible advisory data and rediscovers it
without deleting credentials. Stores do not persist list bodies or history. Custom stores may implement
`CredentialStatusSnapshotStore` for the same conditional-write contract; otherwise snapshots are
instance-local. Missing or changed trust-policy identity restores historical evidence as stale.

Reference and signer authorization hooks are advanced host policy. A stable `trustPolicyId` must
change whenever that policy changes. Attach a configured `WalletCredentialStatusService` to the core
wallet before its first status access. The default mobile policy has no stable persisted identity,
so restored observations are dated historical evidence until explicitly refreshed.
