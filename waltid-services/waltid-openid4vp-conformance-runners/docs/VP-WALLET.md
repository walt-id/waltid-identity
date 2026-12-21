# OpenID4VP wallet conformance

`VpWalletConformanceTests` starts Wallet2 in process on `127.0.0.1:7015`,
provisions credentials and starts the suite adapter on port 7006. Leave
both ports free. The runner manages the wallet's lifecycle.

## Connect the suite

Run from the unified build root. The suite defaults to
`https://localhost.emobix.co.uk:8443`. Override `CONFORMANCE_HOST` and
`CONFORMANCE_PORT` if needed. Set `CONFORMANCE_EXTRA_CA_PEM` to the CA file
when the suite uses a private certificate authority.

The suite must reach the adapter. Choose the setting for your network.

- The default callback is `http://<host>:7006/openid4vp/authorize`. The
  runner selects `host.docker.internal` when resolvable and otherwise
  `127.0.0.1`. Set `CONFORMANCE_ADAPTER_HOST` to override the host.
- With an HTTPS proxy, forward to port 7006 and set
  `CONFORMANCE_VP_WALLET_ADAPTER_URL` to the **full** authorization URL,
  for example `https://your-wallet-proxy.example/openid4vp/authorize`.
  Forward both `/openid4vp/authorize` and `/conformance/issuer.crl`. The
  mdoc fixture uses the second path for its signed revocation list.

## Ordinary HTTP matrix

The [wallet matrix](../TEST-PLANS-AND-PROFILES.md) covers 20 standard and
two HAIP combinations. Run all of them with the following command.

```sh
CONFORMANCE_REQUIRED=true \
./gradlew :waltid-services:waltid-openid4vp-conformance-runners:test \
  --tests 'id.walt.openid4vp.conformance.VpWalletConformanceTests' \
  --rerun --no-configuration-cache -PskipLiveConformance=false
```

For a smaller diagnostic run, add `-Pconformance.wallet.variants=haip`.
The filter matches comma-separated substrings of the wallet variant IDs.
Inspect `summary.md` and `results.json` under the module's
`build/reports/openid-conformance/vp-wallet/` directory.

## Local HAIP full plan

Use the [pinned 5.3.4 suite and evidence settings](HAIP-FULL-PLAN.md).
Remove any wallet variant filter. The dedicated task requires all four plans.

```sh
./gradlew :waltid-services:waltid-openid4vp-conformance-runners:haipFullPlanVpWalletTest \
  --no-configuration-cache -PskipLiveConformance=false
```

| Transport | Request groups | SD-JWT VC cases | mdoc cases |
| --- | --- | ---: | ---: |
| `direct_post.jwt` | Signed request URI with `x509_hash` | 17 | 17 |
| `dc_api.jwt` | Unsigned, signed and multisigned | 41 | 41 |

These are [expected cases](../src/main/resources/haip/expected-cases-5.3.4.csv).
Read the actual verdicts in the directory printed after `HAIP evidence`.
The DC API driver exercises the wallet SDK with a simulated platform.
Browser, OS picker and holder interactions require separate evidence.
