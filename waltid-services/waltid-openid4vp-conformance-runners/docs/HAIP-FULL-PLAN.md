# Local HAIP verifier and wallet full-plan runs

`CONFORMANCE_EXECUTION_MODE=full-plan` is an opt-in gap-analysis mode for the
OSS verifier, VP wallet and VCI wallet runners. It checks each offered plan
against the [independent 5.3.4 case list](../src/main/resources/haip/expected-cases-5.3.4.csv).
This run measures backend and SDK behavior locally. It cannot establish mobile UI
or browser behavior and does not submit anything for certification. The issuer
uses its own plan expansion and eligibility rules on the stacked branch.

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

The VCI wallet runner rejects module and variant filters in full-plan mode.
Ordinary CI keeps its existing selection, including deferred and FAPI exclusions.
Explicitly selected CI checks can exercise those modules independently.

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

Look under `build/reports/openid-conformance-full-plan/run-<role>-<id>/`.

- `run.json` identifies this invocation and its source revisions.
- `plans/<plan-id>.json` records the suite identity, offered modules and variants,
  requested variant and SHA-256 of the submitted configuration. Keep the actual
  configuration private.
- `coverage/<plan-id>/<index>.json` starts as blocked for each offered position.
  After execution it records the case, test ID and verdict.
- `attempts/<plan-id>/<index>.json` links every attempt to that position.
- `<role>/instances/<plan-id>/<index>.json` records the created ID, terminal state
  and log summaries. The runner matches these to the suite plan, module and
  effective variant, then checks the result and coverage by unique test ID.
- `<role>/results.json` separates product observations from the suite verdict
  and runner acceptance. VCI reports include `expectedWalletStatus` and
  `walletStatus`. A successful storage case should show `STORED`. The discovery
  mismatch requires `ISSUER_METADATA`. The four invalid issuer and state cases
  require `INVALID_CALLBACK`. A missing observation cannot qualify.

For each offered variant, the final attempt, coverage and role report must
agree with the plan. VP wallet cases require both the expected and observed
action (`PRESENTED` or `REJECTED`). VP verifier cases require `verifierStatus`
to be `SUCCESSFUL` for acceptance or `FAILED` with the matching
`confirmedVerifierRejection` for rejection. The latter records only the name
of a check that matched the verifier session.

Only completed suite `PASSED` results with the expected observed product outcome
qualify as executed passes. Warnings, review requirements and blockers are counted
separately from failures, remain unaccepted, and prevent successful qualification.
An absent, skipped, unstarted or inapplicable reference case prevents qualification.
The summary counts final module verdicts. Individual test logs
can contain warning or review entries even when the summary has zero final
`WARNING` or `REVIEW` verdicts.

Each terminal instance requires a nonempty `/api/log/<test-id>` response.
Every entry must identify that same test. A finished case also needs exactly
one completion event for its module with the same verdict as `/api/info`.
Interrupted cases can lack an interruption event because the suite publishes
the status first. Missing, unreadable, truncated or mixed logs block a pass.
The final role check compares product outcomes in coverage, the last attempt
and the report with each module's expected action. The instance record
keeps `terminalLogs` by attempt ID with counts by condition and severity.
Unknown names and severities count under `OTHER`. The report excludes raw log
messages, images, request data and response contents.

Full plans omit legacy VP exclusions. Verifier status checks retain signature
validation. The verifier runs the revoked-credential modules in both formats and
the ISO identifier-list module for mDL. Each retains the suite test ID, verdict
and verifier session status.

Verifier2 keeps the public status policy violation generic. During a local
full plan an in-process observer confirms a rejection after authenticating
the list and finding status value 1 or the credential's exact MSO identifier.
The runner accepts one decision for the same session, presentation, query,
credential index and mechanism. It discards the observation at the end of
the attempt. Reports retain only the confirmed rejection type.

A failed fetch, an unauthorized signer or an invalid signature cannot satisfy
this check. When the observer is unavailable, including for an external
verifier, a generic violation leaves the case unqualified even if OIDF passes it.

A negative verifier case requires a completed rejection of the expected
condition in the session that handled this case. Expiry or a different policy
failure cannot qualify. The full mDL plans use the public 5.3.4 IACA trust
anchor to authenticate the suite's document and status signers.

When a result-screen prompt appears, the runner rechecks the suite state.
A genuine protocol response may complete the test. A remaining prompt requires
real evidence. The runner cannot supply user consent or a screenshot.

### Optional verifier screen review

The local verifier task can wait for an operator to attach a genuine result
screen. This requires a separate capture service on `127.0.0.1:3107` and a
suite on `localhost:8443` or `127.0.0.1:8443`. Leave the following variables
unset for unattended runs.

- Set `CONFORMANCE_VERIFIER_SCREEN_WAIT_SECONDS` to an integer from 1 to 90.
- Set `CONFORMANCE_VERIFIER_SCREEN_TOKEN` to the private 64-character lowercase
  hexadecimal token shared with the capture service. Keep it out of reports.

The runner sends the test, module, session, presentation, query and prompt
identifiers to the local service. It checks the SHA-256 digest of the attached
PNG against the returned digest and rechecks the presentation. A missing or
unmatched attachment leaves the case blocked. The suite supplies the verdict.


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

A local rejection must match the test. For example, an unsigned request for
a signed client and an unsupported prefix in a signed request have different
failure reasons. In the ordinary signed `x509_san_dns` redirect test the SDK
can reject the extra redirect host during authentication. This reason cannot
qualify a different module.

Successful transmission also requires this test's suite log to distinguish a
presentation from an OAuth error. A refusal must contain no VP token. For the
HAIP HTTP error cases, the full plan requires a single encrypted response with
the expected error and the same nonblank `state` as this test's signed request.
A local validation rejection does not establish protocol delivery or fulfill a screen
prompt. A redirect and its fragment submission must stay on the suite origin.

The unattended HTTP harness has no user interaction for rejecting a retained
preview. Wallet2 stops locally for a missing nonce or invalid transaction data
and disallows a redirect URI alongside a direct POST response URI. Leave those
cases blocked when no typed outcome or required evidence is available. The
runner never retries the request through the stateless rejection endpoint.

Ordinary CI uses the same HTTP observation rules. A generic Wallet2 exception
can now leave a selected negative case blocked even when a previous run credited
an HTTP 400. Check the wallet decision and the suite response before attributing
that change to a regression in the product.

## Optional holder prompt for local VP wallet tests

For a private local HAIP run, start [holder-prompt.py](../holder-prompt.py)
with Python 3 in a separate interactive terminal on the same Unix host as the
runner. The script creates an owner-only directory and a temporary Unix socket.
Copy the printed `export CONFORMANCE_HOLDER_SOCKET=...` command into the runner
terminal. Use `CONFORMANCE_HOST=localhost`, `CONFORMANCE_PORT=8443` and
`CONFORMANCE_ADAPTER_HOST=127.0.0.1`. Leave `CONFORMANCE_VP_WALLET_ADAPTER_URL`
unset. Run `haipFullPlanVpWalletTest` as above. Stop the prompt with Ctrl+C
afterwards and unset `CONFORMANCE_HOLDER_SOCKET`.

The terminal shows the current suite test ID, transport, reason and proposed
error. Sending a refusal reveals that the wallet could not fulfill the request.
Type `notify` followed by a space and that exact ID to allow one response, or
press Enter to dismiss. No choice carries forward. A closed connection, timeout
(55 seconds at the terminal, 60 in the runner), invalid answer or cancellation gives no permission to reply.

For an unmet DC API requirement, the SDK must first report complete discovery.
An unresolved type relationship cannot authorize a refusal. With holder
approval the original platform exchange can then return `access_denied`.

If every protected header has the same missing or invalid Request Object
type, the SDK rejects the request before reading claims. In the corresponding
DC API tests only an envelope containing just `request` can prompt the holder
to allow one `invalid_request`. The HTTP wallet keeps these rejections local.

After either DC API decision, the runner checks that the original test is
still waiting with the same request and submission URL. A changed interaction
receives no reply. No request-supplied destination is used.

For a missing nonce or invalid transaction data, the in-process Wallet2 SDK retains the
authenticated HTTP preview and can reject it once on the verified destination.
The live runner uses the SDK for those two modules. Other cases keep their original path.
Unattended runs and ordinary CI need no prompt.

`WalletHolderInteractionTest` covers the SDK and the Wallet API2 REST routes
separately for SD-JWT VC and mdoc. The REST test serves a fixed signed request
because `/reject` resolves the URL again. It passes the original `requestUrl` and
the invalid preview’s `error.code` as `errorCode` after a simulated choice.
Both paths check that preview sends nothing and that the verifier decrypts
exactly one reply containing only the expected error and the original state.
These local tests do not generate OIDF verdicts.

## Wallet driver and ordinary CI behavior

The VP wallet fixture pins its SD-JWT type document with `vct#integrity`
and caches the verified document on the imported credential. This lets
Wallet2 resolve the fixture type offline without changing the holder binding.

An issuer-initiated test requires exactly the selected inline offer or reference.
Wallet initiation uses the exposed issuer with no offer. Both SDK and REST
issuance validate the authorization callback against the saved request before
redeeming the code. The REST driver resolves the authorization server through
Wallet2 metadata discovery to obtain its issuer and callback policy.

The adapter returns a typed receipt for the current invocation. Readiness,
partial storage, stale receipts and unrelated continuations cannot count as
success. Deferred requests use returned wallet handles and same-session
successors at their updated intervals. The detailed REST endpoint also handles
single selections in full-plan mode and explicitly selected deferred CI cases.
This keeps the wallet handle available without redeeming a grant twice.

For immediate and deferred batches of two, the adapter must confirm two distinct
stored credential IDs. Full plans also require those IDs to resolve to the pair
of holder keys. The adapter signs a fresh challenge with each stored binding
and checks the resulting presentations against those credentials. This local
check uses the wallet and verifier libraries and accepts either delivery order.
A missing binding or unverifiable proof yields `BATCH_BINDING_UNVERIFIED`.

The VCI adapter exposes the callback and offer routes on port 7007. Its SDK
control and test attestation routes stay on loopback port 7008. Keep raw logs,
keys and callback parameters private. For a live FAPI smoke test, explicitly
run `vciWalletSdJwtHaipFapiHappyPath`. This produces CI-mode evidence for the
selected module only.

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

For `request_uri_multisigned` the runner passes the General JSON JWS object
unchanged to Wallet2. The SDK selects a trusted signature and checks the
platform origin. A valid second signature can authenticate the request when
the first fails. Responses must retain `openid4vp-v1-multisigned`. Run all
16 multisigned modules for each format alongside the signed and unsigned groups.

The full-plan driver uses an isolated wallet containing test fixtures. It opts
in to relaying two wallet-generated, request-only errors through the same
platform interaction. A missing nonce produces `invalid_request`. Invalid
transaction data produces `invalid_transaction_data`. These decisions follow
platform origin checks and, for signed requests, authentication. They precede
key and credential lookup. The response carries only the SDK's error code.

The regular preview API still throws for these invalid requests. The opt-in
SDK outcome never sends a reply on its own. Production adapters should wait for
holder interaction and respect [OpenID4VP §15.9.2](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-15.9.2).
A typed local authentication refusal, including an unexpected platform origin,
is recorded as `ABORTED` and remains blocked for real platform evidence.

If unrestricted discovery cannot satisfy a required credential or claim, the
SDK keeps that result local until the holder chooses to send an error.
Without a decision, the runner leaves the case blocked and sends nothing.
Unsupported protocols remain unqualified.
Failed selection, storage errors and ambiguous
exceptions cannot establish a wallet denial. The runner never supplies a browser
exception or holder consent. Caller cancellation propagates.

This mode requires no physical device. Genuine browser/OS integration, wallet
consent and result screenshots remain separate evidence obligations. Neither a
successful SDK response nor the suite result replaces those observations.
