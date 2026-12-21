# OpenID4VP verifier conformance

Use the embedded verifier for the [ordinary matrix](../TEST-PLANS-AND-PROFILES.md)
and for the local HAIP check. Use the external test class only when testing an
independently running verifier.

## Embedded Verifier2

1. Start the OIDF suite. The default endpoint is
   `https://localhost.emobix.co.uk:8443`. Set `CONFORMANCE_HOST` and
   `CONFORMANCE_PORT` if yours differs. For a private CA, set
   `CONFORMANCE_EXTRA_CA_PEM` to the path of its PEM file.
2. Forward an HTTPS origin reachable by the suite to `127.0.0.1:7003`.
   Set `VERIFIER_NGROK_URL` to that origin without a trailing slash. The
   runner appends `/verification-session`. A reverse proxy works too.
3. Leave port 7003 free. `ConformanceTests` starts Verifier2 on that port.
   Run the following from the unified build root for the 12 standard and
   two HAIP HTTP combinations.

```sh
export VERIFIER_NGROK_URL=https://your-verifier-proxy.example
CONFORMANCE_REQUIRED=true \
./gradlew :waltid-services:waltid-openid4vp-conformance-runners:test \
  --tests 'id.walt.openid4vp.conformance.ConformanceTests' \
  --rerun --no-configuration-cache -PskipLiveConformance=false
```

## Local HAIP full plan

Use the [pinned 5.3.4 suite and evidence settings](HAIP-FULL-PLAN.md).
Keep the same proxy and run the dedicated task.

```sh
./gradlew :waltid-services:waltid-openid4vp-conformance-runners:haipFullPlanVerifierTest \
  --no-configuration-cache -PskipLiveConformance=false
```

The two profiles use `x509_hash`, `request_uri_signed` and `direct_post.jwt`.
The [case list](../src/main/resources/haip/expected-cases-5.3.4.csv) contains
14 SD-JWT VC cases and seven mdoc cases. Check the directory printed after
`HAIP evidence` for actual verdicts. Cases requiring a genuine result screen
can remain blocked during unattended runs. See the
[screen review procedure](HAIP-FULL-PLAN.md#optional-verifier-screen-review).

## External verifier

`VerifierConformanceTests` assumes the verifier is already running. Set
`VERIFIER_NGROK_URL` to its HTTPS origin and use the ordinary command with
`--tests 'id.walt.openid4vp.conformance.VerifierConformanceTests'` in place
of the embedded class. This class skips when the URL is missing. Avoid running
both classes against the same listening port.

## Troubleshooting and reports

- For an address-in-use error, check which process owns port 7003.
- If the suite cannot reach the verifier, check DNS and certificate trust
  from the suite container and confirm the proxy forwards the session path.
- For ordinary runs, inspect `summary.md` and `results.json` in the module's
  `build/reports/openid-conformance/vp-verifier/` directory. Check the
  [CI summary](../README.md#ci-summaries) for the role that ran.
