# Local HAIP verifier and wallet full-plan runs

`CONFORMANCE_EXECUTION_MODE=full-plan` is an opt-in gap-analysis mode for the
OSS verifier, VP wallet and VCI wallet runners. It checks each offered plan
against the [independent 5.3.4 case list](../src/main/resources/haip/expected-cases-5.3.4.csv).
A gap run is not a certification
submission. Wallet2 adapter results establish backend/API behavior, not mobile-wallet
or DC API UI conformance.

Issuer-specific plan expansion, browser automation and fixture generation belong
to the subsequent issuer PR. Keep the existing issuer runner and shared remote
suite pin unchanged until the coordinated upgrade is validated.

## Suite and local environment

Build conformance-suite `release-v5.3.4` at
`23353b36957d6466010de767c812d2c91ed37638` with Java 21. Before creating a plan,
the runner checks both `version` and `revision` returned by `/api/server`.
A matching image tag alone is insufficient.

Keep the suite's development profile local: bind published ports to loopback,
use a separate Compose project and MongoDB volume, and preserve other services.
Configure HTTPS callbacks reachable from the suite containers and trust the local
certificate using `CONFORMANCE_EXTRA_CA_PEM`. Do not upgrade the shared deployment
or CI pin for this local verification.

Record the Identity and Unified build revisions, harness changes, suite revision,
selected variants and local configuration. Raw suite/application logs can contain
fixture keys and credentials; keep them in ignored local artifacts and redact
shared evidence. Existing full-run evidence remains tied to its tested source.

## HAIP combinations covered

| Role | Format | Selected combination |
|------|--------|----------------------|
| VP wallet | SD-JWT VC | `x509_hash`, `request_uri_signed`, encrypted `direct_post.jwt` |
| VP wallet | mdoc (`iso_mdl`) | `x509_hash`, `request_uri_signed`, encrypted `direct_post.jwt` |
| VP wallet SDK | SD-JWT VC | `dc_api.jwt`; all suite-provided unsigned, signed and multisigned groups |
| VP wallet SDK | mdoc (`iso_mdl`) | `dc_api.jwt`; all suite-provided unsigned, signed and multisigned groups |
| VP verifier | SD-JWT VC | `x509_hash`, `request_uri_signed`, encrypted `direct_post.jwt` |
| VP verifier | mdoc (`iso_mdl`) | `x509_hash`, `request_uri_signed`, encrypted `direct_post.jwt` |
| VCI wallet | SD-JWT VC | Issuer-initiated authorization code, offer by value, client attestation, DPoP |
| VCI wallet | mdoc | Issuer-initiated authorization code, offer by value, client attestation, DPoP |
| VCI wallet | SD-JWT VC | Issuer-initiated authorization code, offer by reference, client attestation, DPoP |
| VCI wallet | mdoc | Issuer-initiated authorization code, offer by reference, client attestation, DPoP |
| VCI wallet | SD-JWT VC | Wallet-initiated authorization code, client attestation, DPoP |
| VCI wallet | mdoc | Wallet-initiated authorization code, client attestation, DPoP |

These are the twelve selected HAIP wallet/verifier certification combinations. DC API entries exercise the real Wallet2 SDK behind a simulated browser/platform transport boundary; they do not establish browser, OS picker or mobile UI behavior. For each
VCI wallet format, the suite supplies immediate/plain, deferred/plain and
immediate/encrypted credential issuance variants, plus applicable FAPI client tests.
Issuer-side combinations remain in the separate issuer work. Selection does not imply that a combination has passed or has certification evidence; inspect its source-pinned run report.

## Selection and commands

Full-plan mode selects the two HAIP verifier variants, the two HAIP VP wallet
HTTP variants, the two DC API SDK combinations, and six VCI wallet profiles: SD-JWT VC and mdoc, each with issuer-initiated offers by value/by reference and wallet-initiated issuance.
Each VCI wallet profile uses client attestation and DPoP; the suite expands immediate/plain,
deferred/plain and immediate/encrypted issuance plus its applicable FAPI client modules.
The additional mdoc, by-reference and wallet-initiated combinations are enabled only in this upgraded-suite mode; ordinary CI selection stays unchanged.
The VCI wallet runner rejects module/variant slices in full-plan mode.
Ordinary CI retains its existing selection, including deferred and FAPI skips.
Explicitly selected checks can exercise those modules independently.

Run from the Unified build checkout. For verifier runs, point the HTTPS tunnel
or reverse proxy at local port 7003 and let the Gradle task start verifier-api2.
Starting verifier-api2 separately on that port can prevent the task from binding.
For wallet runs, see [VP-WALLET.md](VP-WALLET.md) or [VCI-WALLET.md](VCI-WALLET.md).

```sh
CONFORMANCE_REQUIRED=true \
CONFORMANCE_EXTRA_CA_PEM=/path/to/local-suite-ca.pem \
VERIFIER_NGROK_URL=https://your-local-verifier-endpoint \
./gradlew :waltid-services:waltid-openid4vp-conformance-runners:haipFullPlanVerifierTest \
  --no-configuration-cache
```

`VERIFIER_NGROK_URL` is the existing endpoint setting; a local HTTPS reverse proxy
can be used instead of a public tunnel. Do not use `-PskipLiveConformance=true`.

The three opt-in tasks are:

- `haipFullPlanVerifierTest`
- `haipFullPlanVpWalletTest`
- `haipFullPlanVciWalletTest`

Each sets full-plan and required-suite handling, always executes, and writes its
own JUnit outputs without raw stdout/stderr. Additional role-specific service and
profile settings still need configuring. These tasks are not added to CI.

Archive the single `run-<role>-<id>/` directory printed by the task, including
its role report, plans and coverage. Each invocation gets a fresh directory.
Gradle writes `run.json` there even on test failure. It records the task, role,
Identity and Unified Git revisions, indicators for tracked changes and untracked
files in each checkout, suite pin and plan IDs with the observed server revision
and build time when available. An empty plan list means no suite build
was observed in a plan inventory. Keep JUnit reports and raw logs private.

The VP wallet's mdoc fixture uses a fresh document-signer certificate and signed
CRL generated from committed public test keys. The adapter serves the public CRL;
MSO validity is bounded by the signer's validity. Never use test keys in production.

## Evidence and acceptance

The reference lists 138 VCI wallet, 116 VP wallet and 21 VP verifier cases.
Each row identifies a published test module and its distinguishing axes.
The source paths are relative to the stock suite's
`src/main/java/net/openid/conformance/` directory. When changing the suite
pin, review the three HAIP plans, group exclusions, module applicability and
defaults before updating the versioned list and `HaipInventory`.

The runner compares module names and effective variants as a multiset and
retains the suite's original indexes. Wallet-initiated VCI has no offer in
the list, though the suite consumes the unused `by_value` default. The suite
resolves `grant_management=disabled` for VCI and `credential_type=custom`
for VP wallet. DC API request and response protocols must match the selected
request method. Each role checks its complete set of profiles after all its
test methods finish, including when a filter leaves out a required profile.

Full-plan output is isolated under `build/reports/openid-conformance-full-plan/`:

- `plans/<plan-id>.json`: suite identity, offered modules and variants, requested
  variant, and SHA-256 of the submitted configuration. Private configuration values
  and keys are excluded.
- `coverage/<plan-id>/<index>.json`: one record per offered module/variant. A partial
  run leaves unexecuted modules explicitly blocked rather than omitting them.
- `<role>/instances/<plan-id>/<index>.json` records the created test ID and
  terminal status and result after matching the suite's test information to
  the plan, module and effective variant. The role check reconciles these
  records with indexed coverage and the final results by unique test ID.
- Role reports retain existing JSON fields and preserve product outcomes separately
  from screenshot/manual evidence gates.

Only completed suite `PASSED` results with the expected observed product outcome
qualify as executed passes. Warnings, review requirements and blockers are counted
separately from failures, remain unaccepted, and prevent successful qualification.
An absent, skipped, unstarted or inapplicable reference case prevents qualification.
The summary counts final module verdicts. Individual test logs
can contain warning or review entries even when the summary has zero final
`WARNING` or `REVIEW` verdicts.

Each terminal instance requires a nonempty `/api/log/<test-id>` response.
Every entry must identify that same test. Missing, unreadable or mixed logs
block qualification even when the suite reports `PASSED`. The instance record
keeps `terminalLogs` by attempt ID with counts by condition and severity.
Unknown names and severities count under `OTHER`. The report excludes raw log
messages, images, request data and response contents.

Full plans omit legacy VP exclusions. Verifier status checks retain signature
validation. The verifier runs the revoked-credential modules in both formats and
the ISO identifier-list module for mDL. Each retains the suite test ID, verdict
and verifier session status.

Verifier2 currently reports a generic status policy violation for revocation,
an unauthorized signer, an invalid signature or a failed fetch. All three
revocation tests remain unqualified even when the suite observes a fetch and
passes the test.
Qualification requires a verifier decision tied to the same session, presentation,
query and credential index. It must confirm rejection after authenticating the
list and finding status value 1 or, for the identifier list, finding the
credential's exact MSO identifier. Keep exception text private.

Result-screen requirements need actual evidence: full-plan mode uploads no
synthetic screenshots. Product defects and genuine UI evidence remain separate
follow-ups; do not weaken validation or acceptance to make a gap run green.

## Full-plan attempt history

Each module that the runner tries has an ordered history at
`attempts/<plan-id>/<zero-based-index>.json` under the run's report root.
The runner saves a record before creation, adds the suite ID when known and
marks dispatch before handing off to the verifier or wallet. Cancellation
leaves the record in place. The role report still counts each case once.

Suite state and verifier session reads can retry on the same IDs. Only an
`INTERRUPTED` test with a gateway failure in its log before handoff permits a
second attempt. A lost creation response or an ambiguous delivery stops that
case. The role gate checks all attempt IDs for duplicates and requires the
last attempt to match the accepted terminal result.

## VP wallet HTTP evidence

The runner verifies the suite's browser URL against the configured authorization
endpoint and passes its original query to the local adapter. A single-use ID
travels over loopback to Wallet2. The test server observes the decoded request
and the handler's typed result or validation failure. An adapter error, HTTP
status, exception message or unmatched response supplies no decision.

Successful transmission also requires this test's suite log to distinguish a
presentation from an OAuth error. A refusal must contain no VP token. A local
validation rejection does not establish protocol delivery or fulfill a screen
prompt. A redirect and its fragment submission must stay on the suite origin.

The unattended HTTP harness has no user interaction for rejecting a retained
preview. Wallet2 stops locally for a missing nonce or invalid transaction data
and disallows a redirect URI alongside a direct POST response URI. Leave those
cases blocked when no typed outcome or required evidence is available. The
runner never retries the request through the stateless rejection endpoint.

## Wallet driver and ordinary CI behavior

VCI batch modules request two holder copies per selected configuration. The
driver confirms two distinct stored credential IDs per requested pair before
reporting batch success. This applies to immediate and deferred issuance. The
driver accumulates IDs from the initial result and subsequent deferred responses.
Deferred progress resumes only handles created by the current offer, respecting
updated intervals and never redeeming the single-use grant again. An adapter-owned
polling deadline returns a failed claim; parent cancellation propagates.

FAPI modules use the Wallet2 retained issuance SDK and suite-exposed issuer,
preserving the full callback for SDK state and issuer validation. Redirect resolution
does not inherit authorization-request query parameters. For a focused live smoke
check, explicitly run `vciWalletSdJwtHaipFapiHappyPath`. It uses CI-mode reporting and
does not replace a complete full-plan inventory.

The new verifier status/type expectations and expanded deferred/FAPI selection are
opt-in full-plan or explicit-check behavior. Shared driver correctness fixes remain
active in ordinary CI: failed claims return HTTP 400 and unexpected wallet outcomes
cannot pass solely because the suite accepted a protocol exchange. Existing CI
selection, summary fields, acceptance rules and artifact names remain compatible.

## Coordinated rollout

This is the verifier/wallet foundation (PR1). The issuer upgrade will be stacked on
it separately (PR2). Report functionality gaps for allocation rather than including
unassigned product fixes. Validate the combined local HAIP results before upgrading
the shared remote suite pin and merging the combined work into main.

## Additional VCI entry paths

By-reference offers remain references when passed to Wallet2: the adapter wraps
`credential_offer_uri` in the deep-link source expected by the API and routes the
authorization-code grant through its authorization flow. It does not substitute
inline metadata for the by-reference case.

Wallet-initiated modules start the retained SDK session with the suite-exposed
credential issuer and a configuration matching the selected format, without a
credential offer. Batch modules select two configured wallet holder keys. The SDK
continues to own metadata discovery, PAR, PKCE/state, DPoP, client attestation,
credential requests and storage. Deferred session outcomes are polled by their
returned handles and intervals until stored, rejected or the adapter's polling
budget expires. Parent cancellation still propagates.

## DC API SDK transport boundary

The upgraded-suite VP wallet task includes `runDcApiConformanceTests` for both
formats. Ordinary CI leaves this test disabled. The suite creates every offered
request group inside each plan; module applicability uses the group's effective
variants, and reports distinguish repeated module names by those variants.

The driver checks the suite test ID, module, request protocol and the browser
submission URL for the created test. It takes the caller origin from the suite
configuration and invokes Wallet2's real DC API handlers with provisioned test
credentials. The runner relays only an SDK response with the matching protocol.
The same test's log must contain the exact returned envelope. An encrypted
presentation also requires a VP token in the decryption of that same ciphertext.

An SDK protocol error carries a single error code. A typed local authentication
refusal is recorded as `ABORTED` and remains blocked for real platform evidence.
Neither path generates a browser exception. Unsupported protocols stay blocked.
Malformed requests, failed selection, storage errors and ambiguous SDK exceptions
fail the run without supplying a wallet decision. Caller cancellation propagates.

Wallet2's DC API preview currently throws generic exceptions for missing nonces,
invalid transaction data, unsatisfied credential or claim requirements and
incorrect request object types. Its error builder requires a caller-selected code.
Those cases need an explicit wallet decision before a protocol response can be
relayed. The runner never supplies a denial or transaction consent on the user's behalf.

This mode requires no physical device. Genuine browser/OS integration, wallet
consent and result screenshots remain separate evidence obligations. Neither a
successful SDK response nor the suite result replaces those observations.
