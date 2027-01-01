import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { X509Certificate } from "node:crypto";
import { once } from "node:events";
import { mkdtemp, rm } from "node:fs/promises";
import { createServer, request } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

// Run after `npm run build`: exercise Nitro's actual read/transform/forward boundary.
test("Portal2 API proxies", { timeout: 30_000 }, async (t) => {
  const directory = await mkdtemp(join(tmpdir(), "ts12-proxy-"));
  const captured = [];
  const issuerOffers = [];
  const dyouIssuer = "waltid.portal-wallets.d-you";
  const dyouConfigurations = {
    "pid-mdoc": { format: "mso_mdoc", doctype: "eu.europa.ec.eudi.pid.1" },
    "pid-sd-jwt": { format: "dc+sd-jwt", vct: "urn:eudi:pid:1" },
    "national-pid": { format: "dc+sd-jwt", vct: "urn:eudi:pid:de:1" },
    mdl: { format: "mso_mdoc", doctype: "org.iso.18013.5.1.mDL" },
    "sca-payment": { format: "dc+sd-jwt", vct: "urn:eudi:sca:payment:1" },
  };
  const legacyKey = { kty: "EC", d: "legacy-public-key-canary" };
  const serverKey = { kty: "EC", d: "server-only-key-canary" };
  const x5c = ["synthetic-certificate"];
  const clientId = "x509_san_dns:verifier.example";
  let upstreamStatus = 200;
  const upstream = createServer(async (req, res) => {
    let body = "";
    for await (const chunk of req) body += chunk;
    if (req.url === "/auth/account/emailpass") {
      res.setHeader("content-type", "application/json");
      res.end(JSON.stringify({ token: "test-enterprise-token" }));
      return;
    }
    if (req.url === `/.well-known/openid-credential-issuer/v2/${dyouIssuer}/issuer-service-api/openid4vci`) {
      res.setHeader("content-type", "application/json");
      res.end(JSON.stringify({ credential_configurations_supported: dyouConfigurations }));
      return;
    }
    if (req.url.startsWith(`/v2/${dyouIssuer}.`) && req.url.endsWith("/credentials/offers")) {
      issuerOffers.push(req.url);
      res.setHeader("content-type", "application/json");
      res.end(JSON.stringify({ sessionId: "enterprise-offer" }));
      return;
    }
    if (req.url.startsWith("/issuer2/") || req.url.startsWith("/.well-known/")) {
      res.setHeader("content-type", "application/json");
      res.end(JSON.stringify({ sessionId: "demo", path: req.url }));
      return;
    }
    captured.push(body);
    res.writeHead(upstreamStatus, { "content-type": "application/json" });
    res.end(JSON.stringify({
      sessionId: "synthetic-payment",
      key: JSON.parse(body).core_flow?.key,
    }));
  });
  await new Promise(resolve => upstream.listen(0, "127.0.0.1", resolve));
  const socketPath = join(directory, "portal.sock");
  const portal = spawn(process.execPath, [".output/server/index.mjs"], {
    env: {
      ...process.env,
      NITRO_UNIX_SOCKET: socketPath,
      NUXT_ISSUER_PROXY_TARGET: `http://127.0.0.1:${upstream.address().port}`,
      NUXT_PUBLIC_ISSUER_BASE: "https://public.example",
      NUXT_VERIFIER_PROXY_TARGET: `http://127.0.0.1:${upstream.address().port}`,
      NUXT_PUBLIC_VERIFIER_KEY_JWK: JSON.stringify(legacyKey),
      NUXT_PID_EUDI_REF_KEY_JWK: JSON.stringify(serverKey),
      NUXT_PID_EUDI_REF_X5C: JSON.stringify(x5c),
      NUXT_PID_EUDI_REF_CLIENT_ID: clientId,
      NUXT_PID_GERMAN_KEY_JWK: JSON.stringify(serverKey),
      NUXT_PID_GERMAN_X5C: JSON.stringify(x5c),
      NUXT_PID_GERMAN_CLIENT_ID: clientId,
      NUXT_PID_GERMAN_VERIFIER_INFO: "[]",
      NUXT_ES_BASE_URL: `http://127.0.0.1:${upstream.address().port}`,
      NUXT_ES_DYOU_ISSUER_TARGET: dyouIssuer,
      NUXT_ES_EMAIL: "test@example.invalid",
      NUXT_ES_PASSWORD: "synthetic-password",
    },
    stdio: ["ignore", "pipe", "pipe"],
  });
  t.after(async () => {
    if (portal.exitCode === null) {
      const exited = once(portal, "exit");
      portal.kill("SIGTERM");
      await exited;
    }
    await new Promise(resolve => upstream.close(resolve));
    await rm(directory, { recursive: true, force: true });
  });
  await new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error("Built portal did not start; run npm run build first")), 15_000);
    let output = "";
    portal.once("error", reject);
    portal.once("exit", code => { clearTimeout(timeout); reject(new Error(`Built portal exited: ${code}`)); });
    portal.stdout.on("data", chunk => {
      output += chunk;
      if (output.includes("Listening on unix socket")) { clearTimeout(timeout); resolve(); }
    });
  });
  function requestPortal(options, body) {
    return new Promise((resolve, reject) => {
      const req = request({ socketPath, ...options }, async res => {
        let response = "";
        for await (const chunk of res) response += chunk;
        resolve({ status: res.statusCode, body: response });
      });
      req.on("error", reject);
      req.end(body);
    });
  }

  function post(body) {
    return requestPortal({
      path: "/api/verification-session/create",
      method: "POST",
      headers: { "content-type": "application/json", "content-length": Buffer.byteLength(body) },
    }, body);
  }

  await t.test("Community browser URLs reach the issuer through the Portal2 proxy", async () => {
    const response = await requestPortal({
      path: "/api/credential-offers",
      method: "POST",
      headers: { "content-type": "application/json" },
    }, JSON.stringify({ walletId: "walt-id", profileId: "demo" }));
    assert.equal(response.status, 200);
    const offer = JSON.parse(response.body);
    assert.equal(offer.path, "/issuer2/credential-offers");
    assert.equal(offer.eventsUrl, "/issuer-api/issuer2/sessions/demo/events");
    assert.equal(offer.credentialIssuerMetadataUrl, "/issuer-api/.well-known/openid-credential-issuer/openid4vci");
    assert.equal(offer.authorizationServerMetadataUrl, "/issuer-api/.well-known/oauth-authorization-server/openid4vci");
    for (const path of [offer.eventsUrl, "/issuer-api/issuer2/sessions/demo",
      offer.credentialIssuerMetadataUrl, offer.authorizationServerMetadataUrl]) {
      const result = await requestPortal({ path });
      assert.equal(result.status, 200);
      assert.equal(JSON.parse(result.body).path, path.slice("/issuer-api".length));
    }
  });

  await t.test("preserves exact payment decimals and rejects malformed JSON", async () => {
    const body = '{"walletId":"walt-id","flow_type":"cross_device","core_flow":{"dcql_query":{"credentials":[]}},"openid":{"transactionData":[{"type":"urn:eudi:sca:payment:1","credential_ids":["payment"],"payload":{"transaction_id":"test","payee":{"name":"Shop","id":"merchant"},"currency":"EUR","amount":9007199254740993.01,"recurrence":{"frequency":"MNTH","number":2e0,"mit_options":{"max_amount":9007199254740993.01,"apr":0.1234567890123456789}}}}]}}';
    const response = await post(body);
    assert.equal(response.status, 200);
    assert.equal(JSON.parse(response.body).sessionId, "synthetic-payment");
    assert.equal(captured.length, 1);
    assert.match(captured[0], /"amount":9007199254740993\.01/);
    assert.match(captured[0], /"max_amount":9007199254740993\.01/);
    assert.match(captured[0], /"apr":0\.1234567890123456789/);
    assert.match(captured[0], /"number":2e0/);
    assert.equal((await post('{"walletId":')).status, 400);
    assert.equal(captured.length, 1, "Malformed drafts must not reach the verifier");
  });

  await t.test("keeps verifier signing material out of the page payload", async () => {
    const page = await requestPortal({ path: "/" });
    assert.equal(page.status, 200);
    assert.match(page.body, /verifierBase/);
    assert.doesNotMatch(page.body, /verifierKeyJwk|key-canary/);
  });

  await t.test("blocks PID offers before contacting the d-you issuer and permits other credentials", async () => {
    const metadataResponse = await requestPortal({ path: "/api/issuer-metadata?walletId=d-you" });
    assert.equal(metadataResponse.status, 200);
    assert.deepEqual(JSON.parse(metadataResponse.body).credentialIssuerMetadata.credential_configurations_supported, dyouConfigurations);
    for (const id of ["pid-mdoc", "pid-sd-jwt", "national-pid", "unadvertised"]) {
      const response = await requestPortal({
        path: "/api/credential-offers",
        method: "POST",
        headers: { "content-type": "application/json" },
      }, JSON.stringify({ walletId: "d-you", credentialConfigurationId: id, profileId: "mdl", authMethod: "PRE_AUTHORIZED" }));
      assert.equal(response.status, 400, id);
      assert.match(response.body, id === "unadvertised" ? /Unknown d-you credential configuration/ : /PID issuance is unavailable/);
    }
    assert.deepEqual(issuerOffers, []);
    for (const id of ["mdl", "sca-payment"]) {
      const response = await requestPortal({
        path: "/api/credential-offers",
        method: "POST",
        headers: { "content-type": "application/json" },
      }, JSON.stringify({ walletId: "d-you", profileId: id, authMethod: "PRE_AUTHORIZED" }));
      assert.equal(response.status, 200, id);
    }
    assert.deepEqual(issuerOffers, [
      `/v2/${dyouIssuer}.mdl/issuer-service-api/credentials/offers`,
      `/v2/${dyouIssuer}.sca-payment/issuer-service-api/credentials/offers`,
    ]);
  });

  await t.test("applies authenticated default d-you PID trust and omits only the sandbox mdoc certificate profile", async () => {
    const mdocPid = { id: "pid", format: "mso_mdoc", meta: { doctype_value: "eu.europa.ec.eudi.pid.1" } };
    const sdJwtPid = { id: "sd-pid", format: "dc+sd-jwt", meta: { vct_values: ["urn:eudi:pid:de:1"] } };
    const mdl = { id: "mdl", format: "mso_mdoc", meta: { doctype_value: "org.iso.18013.5.1.mDL" } };
    const defaultMdocChecks = [
      "mso_mdoc/device-auth", "mso_mdoc/device_key_auth", "mso_mdoc/transaction-data-hash-check",
      "mso_mdoc/issuer_auth", "mso_mdoc/issuer_signed_integrity", "mso_mdoc/mso",
    ];
    const defaultSdJwtChecks = [
      "dc+sd-jwt/audience-check", "dc+sd-jwt/kb-jwt_signature", "dc+sd-jwt/nonce-check",
      "dc+sd-jwt/sd_hash-check", "dc+sd-jwt/kb-jwt_iat-check", "dc+sd-jwt/exp-check",
      "dc+sd-jwt/nbf-check", "dc+sd-jwt/transaction-data-hash-check",
    ];
    const vcPolicies = ["signature", { policy: "etsi-trust-list", args: { source: "test" } }, "credential-status"];
    const profile = "mso_mdoc/certificate_profile";
    const configuredProfile = { policy: profile, args: { profile: "etsi-pid" } };
    const scopedPolicies = { vc_policies: vcPolicies, specific_vc_policies: { pid: ["signature"] } };
    const customMdoc = ["mso_mdoc/issuer_auth", { policy: "mso_mdoc/mso", strictEtsiPrecision: true }];
    async function forward(walletId, queries, policies, legacy = false) {
      const body = JSON.stringify({
        ...(legacy ? { materialId: "german-eudi-wallet" } : { walletId }),
        flow_type: "cross_device",
        core_flow: { dcql_query: { credentials: queries }, policies },
      });
      const response = legacy
        ? await requestPortal({ path: "/api/pid-verification-session/create", method: "POST", headers: { "content-type": "application/json" } }, body)
        : await post(body);
      assert.equal(response.status, 200);
      return JSON.parse(captured.at(-1)).core_flow.policies;
    }

    for (const credential of [mdocPid, sdJwtPid]) {
      for (const legacy of [false, true]) {
        const actual = await forward("d-you", [credential], undefined, legacy);
        const [signature, trust, status] = actual.vc_policies;
        assert.equal(signature, "signature");
        assert.equal(status, "credential-status");
        assert.equal(trust.policy, "etsi-trust-list");
        assert.deepEqual(trust.trustLists, ["https://trustlists-sandbox.eudi-wallet.gov.de/pid-provider.jwt"]);
        assert.equal(trust.expectedEntityType, "PID_PROVIDER");
        assert.equal(trust.expectedServiceType, "http://uri.etsi.org/19602/SvcType/PID/Issuance");
        assert.equal(trust.requireAuthenticated, true);
        assert.equal(trust.validateSignatures, true);
        assert.equal(trust.trustedSourceSignerCertificates.length, 1);
        const signer = new X509Certificate(trust.trustedSourceSignerCertificates[0]);
        assert.equal(signer.fingerprint256.replaceAll(":", "").toLowerCase(),
          "56a70ff70cc47b4e91216b8da7b93ffacad34883cded5d881dea8e73d1982f56");
        if (credential === mdocPid) assert.deepEqual(actual.vp_policies.mso_mdoc, defaultMdocChecks);
        else assert.equal(actual.vp_policies, undefined);
      }
    }
    assert.equal(await forward("d-you", [mdocPid, mdl], undefined), undefined);
    assert.equal(await forward("d-you", [mdl], undefined), undefined);
    assert.equal(await forward("eudi-reference-wallet", [mdocPid], undefined), undefined);

    const defaults = await forward("d-you", [mdocPid, sdJwtPid], scopedPolicies);
    assert.deepEqual(defaults.vp_policies.mso_mdoc, defaultMdocChecks);
    assert.deepEqual(defaults.vp_policies["dc+sd-jwt"], defaultSdJwtChecks);
    assert.deepEqual(defaults.vc_policies, vcPolicies);
    assert.deepEqual(defaults.specific_vc_policies, scopedPolicies.specific_vc_policies);
    const flat = { ...scopedPolicies, vp_policies: [...customMdoc, profile, configuredProfile] };
    assert.deepEqual(await forward("d-you", [mdocPid], flat, true), { ...scopedPolicies, vp_policies: customMdoc });
    const grouped = { ...scopedPolicies, vp_policies: { mso_mdoc: [...customMdoc, configuredProfile], "dc+sd-jwt": defaultSdJwtChecks } };
    assert.deepEqual(await forward("d-you", [mdocPid], grouped), {
      ...scopedPolicies, vp_policies: { mso_mdoc: customMdoc, "dc+sd-jwt": defaultSdJwtChecks },
    });
    for (const [walletId, credentials] of [
      ["eudi-reference-wallet", [mdocPid]], ["d-you", [mdl]], ["d-you", [mdocPid, mdl]], ["d-you", [sdJwtPid]],
    ]) {
      assert.deepEqual(await forward(walletId, credentials, scopedPolicies), scopedPolicies);
      assert.deepEqual(await forward(walletId, credentials, grouped), grouped);
    }
  });

  await t.test("omits only the certificate profile for Valera mdoc PID sessions", async () => {
    const mdocPid = { id: "pid", format: "mso_mdoc", meta: { doctype_value: "eu.europa.ec.eudi.pid.1" } };
    const sdJwtPid = { id: "sd-pid", format: "dc+sd-jwt", meta: { vct_values: ["urn:eudi:pid:1"] } };
    const mdl = { id: "mdl", format: "mso_mdoc", meta: { doctype_value: "org.iso.18013.5.1.mDL" } };
    async function forward(credentials, policies) {
      const response = await post(JSON.stringify({
        walletId: "valera",
        flow_type: "cross_device",
        core_flow: { dcql_query: { credentials }, policies },
      }));
      assert.equal(response.status, 200);
      return JSON.parse(captured.at(-1)).core_flow.policies;
    }

    for (const credentials of [[mdocPid], [mdocPid, sdJwtPid]]) {
      const actual = await forward(credentials);
      assert.deepEqual(actual.vp_policies.mso_mdoc, [
        "mso_mdoc/device-auth", "mso_mdoc/device_key_auth", "mso_mdoc/transaction-data-hash-check",
        "mso_mdoc/issuer_auth", "mso_mdoc/issuer_signed_integrity", "mso_mdoc/mso",
      ]);
      assert.equal(actual.vc_policies, undefined);
    }
    for (const credentials of [[sdJwtPid], [mdl], [mdocPid, mdl]]) {
      assert.equal(await forward(credentials), undefined);
    }
    assert.deepEqual(
      await forward([mdocPid], { vc_policies: ["signature"], vp_policies: ["mso_mdoc/mso", "mso_mdoc/certificate_profile"] }),
      { vc_policies: ["signature"], vp_policies: ["mso_mdoc/mso"] },
    );
  });

  await t.test("injects server-held material for signed sessions and redacts upstream responses", async () => {
    let body;
    for (const walletId of ["eudi-reference-wallet", "valera"]) {
      body = JSON.stringify({
        walletId,
        flow_type: "cross_device",
        core_flow: { key: legacyKey, signed_request: false },
      });
      const response = await post(body);
      assert.equal(response.status, 200);
      assert.deepEqual(JSON.parse(response.body), { sessionId: "synthetic-payment" });
      assert.deepEqual(JSON.parse(captured.at(-1)).core_flow, {
        signed_request: true,
        encrypted_response: true,
        key: { type: "jwk", jwk: serverKey },
        x5c,
        clientId,
      });
    }

    upstreamStatus = 422;
    const error = await post(body);
    assert.equal(error.status, 422);
    assert.doesNotMatch(error.body, /key-canary/);
  });
});
