# Wallet and verifier test plans

Choose the role under test first. The ordinary CI jobs exercise a mix of standard
and HAIP profiles. For a local check of every HAIP case for a role, use its
dedicated Gradle task and the [full-plan guide](docs/HAIP-FULL-PLAN.md).

| Role | Classes selected by the CI `test` task | Local HAIP full-plan task |
| --- | --- | --- |
| OpenID4VP verifier | `ConformanceTests`, `VerifierConformanceTests` | `haipFullPlanVerifierTest` |
| OpenID4VP wallet | `VpWalletConformanceTests` | `haipFullPlanVpWalletTest` |
| OpenID4VCI wallet | `VciWalletConformanceTests` | `haipFullPlanVciWalletTest` |

Run tasks from the unified build root with the Gradle path
`:waltid-services:waltid-openid4vp-conformance-runners:`. The full-plan verifier
task runs `ConformanceTests` with Verifier2 in process. The additional CI class
`VerifierConformanceTests` requires a configured verifier URL. The VCI wallet task
selects the six `*AuthorizationCodeHaipFullTarget` tests.

For the OpenID4VCI **issuer** role, see the separate [issuer guide](docs/VCI-ISSUER.md).

## Ordinary CI profiles

The runners iterate the selected modules of each plan. Each role has its own
rules for which modules apply.

### OpenID4VP

The [wallet matrix](src/main/kotlin/id/walt/openid4vp/conformance/testplans/plans/vp/wallet/WalletVariantMatrix.kt)
and [verifier matrix](src/main/kotlin/id/walt/openid4vp/conformance/testplans/plans/vp/verifier/VerifierVariantMatrix.kt)
use both `sd_jwt_vc` and `iso_mdl`. For standard HTTP plans, each pair below
runs with both `direct_post` and `direct_post.jwt`.

| Client ID prefix | Request method | Roles |
| --- | --- | --- |
| `redirect_uri` | `url_query` | Wallet and verifier |
| `redirect_uri` | `request_uri_unsigned` | Wallet |
| `x509_san_dns` or `x509_hash` | `request_uri_signed` | Wallet and verifier |
| `decentralized_identifier` | `request_uri_signed` | Wallet |

This gives 20 standard wallet and 12 standard verifier combinations. Each
role also has two HTTP HAIP combinations using `x509_hash`,
`request_uri_signed` and `direct_post.jwt`, one per format.

### OpenID4VCI wallet

The standard profiles use DPoP and `private_key_jwt` with an issuer-initiated
offer by value. They cover authorization code for `sd_jwt_vc` and `mdoc`, plus
pre-authorized code for `sd_jwt_vc`. A separate [batch check](docs/VCI-WALLET.md)
covers both grants and both formats.

The default HAIP profile uses SD-JWT VC, authorization code, an issuer-initiated
offer by value, client attestation and DPoP. The default module selection
excludes deferred issuance and FAPI client tests.

## Local HAIP inventory

The [OIDF 5.3.4 case list](src/main/resources/haip/expected-cases-5.3.4.csv)
defines 275 expected cases across 12 combinations. These counts describe the
target coverage. Check the role report for actual verdicts and evidence.

| Role | Entry or response mode | SD-JWT VC cases | mdoc cases |
| --- | --- | ---: | ---: |
| VP verifier | `direct_post.jwt` | 14 | 7 |
| VP wallet | `direct_post.jwt` | 17 | 17 |
| VP wallet SDK | `dc_api.jwt` | 41 | 41 |
| VCI wallet | `issuer_initiated` with `by_value` | 23 | 23 |
| VCI wallet | `issuer_initiated` with `by_reference` | 23 | 23 |
| VCI wallet | `wallet_initiated` without an offer | 23 | 23 |

The VP wallet task includes both HTTP and DC API. The DC API driver simulates
the browser and platform transport around the wallet SDK. The six VCI wallet
combinations use authorization code, client attestation and DPoP, and include
deferred issuance and applicable FAPI client tests.
