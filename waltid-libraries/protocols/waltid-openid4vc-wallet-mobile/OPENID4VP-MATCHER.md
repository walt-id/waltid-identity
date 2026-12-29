# Vendored OpenID4VP Credential Manager matcher

`src/androidMain/assets/id/walt/wallet2/mobile/openid4vpmatcher.wasm` is the Credential Manager
matcher this wallet registers for its OpenID4VP registry, in place of the one AndroidX embeds in
`OpenId4VpRegistry`. Only the matcher binary is ours: `AndroidDigitalCredentialRegistry` still builds
an `OpenId4VpRegistry` and re-registers its `credentials` bytes verbatim, so AndroidX remains the sole
serializer of the registry format.

This is separate from the Annex C matcher described in `ANNEX-C-MATCHER.md`. The two registries are
registered independently and share no code beyond both being raw `DigitalCredentialRegistry`
subclasses.

## Why it is vendored

AndroidX's embedded matcher cannot report a transaction data prompt and a second credential from the
same request. Given a valid OpenID4VP request for two DCQL credentials with one `transaction_data`
entry bound to one of them, it reports zero candidates and the picker shows "Your info wasn't found".

Once `transaction_data` is present it takes a payment-only emit path, and on that path a candidate the
transaction data does not name emits nothing at all — there is no fallthrough to the ordinary
verification-entry path. The option has meanwhile been declared to the platform with arity 2, so
declared-two-delivered-one makes the platform discard the whole option: the failure is total rather
than degrading to the payment credential alone. It is specific to the transaction data reporting path,
not to generic multi-credential DCQL matching. The Rust matcher decides per credential instead,
reporting the named credential as a payment entry and every other credential in the option as a
standard verification entry.

Not fixable by upgrading: at the time of vendoring, both the newest published
`registry-digitalcredentials-openid` and `androidx-main` HEAD embedded a byte-identical matcher. Nor by
substituting the Annex C matcher we already vendor, which implements no `transaction_data` at all.

## Provenance

We build the matcher from Google's Rust sources with two patches. The first deduplicates ancestor
indexes. The second lets the matcher read the shared payload from the `data.request` object defined
by [OpenID4VP Appendix A.3.2.2](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-A.3.2.2).
Upstream models that field as a string and cannot parse this object form.

| | |
| --- | --- |
| Upstream repository | https://github.com/android/identity-samples |
| Branch | `wasm` |
| Commit | `5d966fc4913cac93f3b3b11e11bdd44d3e0b5c9e` |
| Upstream path | `CredentialProvider/wasm/matcher-rs` |
| Source modifications | `matcher-patches/5d966fc4-deduplicate-vct-ancestors.patch` and `matcher-patches/5d966fc4-multisigned-object.patch` |
| Built artifact | `target/wasm32-unknown-unknown/release/presentation.wasm`, built here |
| Size | 120,698 bytes |
| SHA-256 | `fc6444c862ebca9d6ac564cd719157ff3f54d129e2c52bca4834619dbba3e5cd` |
| Toolchain | `rustc 1.99.0-nightly (12c36e253 2026-08-10)`, target `wasm32-unknown-unknown` |
| License | Apache-2.0 |

`NOTICE-openid4vpmatcher.txt` ships beside the binary and records the licenses of the crates compiled
into it.

## Rebuilding and updating

Run these commands from this module. The build uses the pinned nightly and its Rust standard
library sources. Toolchain changes can change the binary digest.

```shell
module=$PWD
git clone https://github.com/android/identity-samples
cd identity-samples
git checkout 5d966fc4913cac93f3b3b11e11bdd44d3e0b5c9e
git apply --unidiff-zero "$module"/matcher-patches/5d966fc4-*.patch
cd CredentialProvider/wasm/matcher-rs
rustup toolchain install nightly-2026-08-11 --component rust-src --target wasm32-unknown-unknown
cargo +nightly-2026-08-11 test --locked
sed 's/+nightly /+nightly-2026-08-11 /' build.sh | bash
cp target/wasm32-unknown-unknown/release/presentation.wasm \
  "$module"/src/androidMain/assets/id/walt/wallet2/mobile/openid4vpmatcher.wasm
```

So the maintenance model is:

- **The committed binary**: the SHA-256 that `AndroidVendoredMatcherTest` pins verifies its identity, so
  an accidental swap cannot go unnoticed. The runtime compatibility assumptions below still have to hold.
- **An intentional update** picks an upstream commit, builds it with a toolchain recorded here, runs
  upstream's own test suite at that commit, runs the Android matcher regressions in
  `DigitalCredentialSharingE2ETest`, and then updates the asset, the pinned hash and this table
  together. Updating the binary without repinning the hash fails the test by design.

## Compatibility contract

Unlike the Annex C matcher, this one consumes the *AndroidX* registry format and emits the AndroidX
`metadata` channel, so `parseMatcherSelection`'s existing `req:<n>;…` handling applies unchanged and no
Multipaz-private convention is involved. Three things have to hold. No full behavioural parity audit
against AndroidX's matcher was performed, so this is not a closed list:

- **Protocol scoping.** The matcher iterates `registry.supported_protocols` and skips any request
  whose protocol is not listed. The SDK registers unsigned, signed and multisigned OpenID4VP 1.0.
  `DigitalCredentialSharingE2ETest.surfacesForMultisignedRequests` exercises the object form in
  the picker. The matcher also accepts Android callers encoding `data` or `data.request` as a JSON
  string. The provider normalizes those wrappers while preserving the original signed segments.
  If both layers are strings, the matcher returns no entries. A malformed multisigned request
  cannot trigger fallback to another protocol. The wallet authenticates the selected request
  before exposing a presentation preview.
- **Host imports.** The matcher imports its host functions from module `credman`, whereas AndroidX's C
  matcher imports the set-based ones from `credman_v2` and `credman_v5`. Google Play services resolves
  both, but a future GMS that stops aliasing `credman` for those would break this binary and not
  AndroidX's.
- **Optional credential sets are dropped.** One known behaviour difference: the matcher never evaluates
  `credential_sets` entries with `required: false`, so a credential only an optional set asks for
  contributes no candidates. AndroidX's C matcher reports them. Nothing in this repo sends optional sets
  and no test covers them, so check this before sending one to an Android holder.

## Removing it

Before removing the vendored matcher, switch to a released AndroidX matcher in a test build
and verify all three behaviors.

- A payment entry and a standard entry appear together in
  `DigitalCredentialSharingE2ETest.reviewsMdocPaymentWithSecondCredentialAndRejectsUnprotectedSigning`.
- A multisigned request with an object in `data.request` surfaces the matching mDL in
  `DigitalCredentialSharingE2ETest.surfacesForMultisignedRequests`.
- A query naming both the leaf and an ancestor VCT shows the same card only once.

Once all three checks pass, remove the asset, notice, matcher patches, hash assertion,
`AndroidOpenId4VpRegistry` and its branch in `AndroidDigitalCredentialRegistry.replace`.

Because the matcher is vendored rather than declared as a dependency, ordinary dependency-update
tooling will not detect upstream changes to it.

## Inherited VCT indexes

The shared wallet revalidates pinned metadata snapshots before publishing an entry under its leaf
and ancestor VCTs. The indexes share one entry ID for that version of the card and retain the
original credential ID. Refresh registration after a card changes. A recognized older OpenID4VP
entry can still identify a candidate, but the wallet requires app review before sharing it.
See the [provider integration guide](https://docs.walt.id/community-stack/mobile-wallet/digital-credentials-api#confirm-an-openid4vp-request).
The local patch deduplicates successful candidates by that ID so a request naming both leaf and
ancestor does not create duplicate picker entries. The credential returned to the verifier retains
its issuer-signed leaf VCT. The patch includes the upstream-format regression case.
