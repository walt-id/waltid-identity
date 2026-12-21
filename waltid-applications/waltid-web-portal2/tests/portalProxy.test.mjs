import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { spawn } from "node:child_process";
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
  const legacyKey = { kty: "EC", d: "legacy-public-key-canary" };
  const serverKey = { kty: "EC", d: "server-only-key-canary" };
  const x5c = ["synthetic-certificate"];
  const clientId = "x509_san_dns:verifier.example";
  let upstreamStatus = 200;
  let verificationStatus = "SUCCESSFUL";
  const sessions = new Map();
  let resultLookups = 0;
  const upstream = createServer(async (req, res) => {
    const id = req.url.match(/^\/verification-session\/([^/]+)\/info$/)?.[1];
    if (req.method === "GET" && id) {
      resultLookups += 1;
      const setup = sessions.get(id);
      const valid = verificationStatus !== "SUCCESSFUL" || req.headers["x-response-code"] === "wallet-code";
      res.writeHead(!setup ? 404 : valid ? 200 : 400, { "content-type": "application/json" });
      res.end(JSON.stringify({
        id, setup, status: verificationStatus,
        presented_credentials: { pid: ["synthetic PID"] },
      }));
      return;
    }
    let body = "";
    for await (const chunk of req) body += chunk;
    if (req.url.startsWith("/issuer2/") || req.url.startsWith("/.well-known/")) {
      res.setHeader("content-type", "application/json");
      res.end(JSON.stringify({ sessionId: "demo", path: req.url }));
      return;
    }
    captured.push(body);
    const setup = JSON.parse(body);
    const sessionId = setup.core_flow?.sessionId ?? "synthetic-payment";
    sessions.set(sessionId, setup);
    res.writeHead(upstreamStatus, { "content-type": "application/json" });
    res.end(JSON.stringify({
      sessionId,
      key: setup.core_flow?.key,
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
        resolve({ status: res.statusCode, body: response, headers: res.headers });
      });
      req.on("error", reject);
      req.end(body);
    });
  }

  function post(body, headers = {}) {
    return requestPortal({
      path: "/api/verification-session/create",
      method: "POST",
      headers: { "content-type": "application/json", "content-length": Buffer.byteLength(body), ...headers },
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

  await t.test("binds mobile redirects to the initiating transaction and checks the verifier result", async () => {
    const origin = "https://portal.example";
    const httpsHeaders = { host: "portal.example", "x-forwarded-proto": "https", origin };
    const body = JSON.stringify({
      walletId: "eudi-reference-wallet", portalSameDevice: true,
      flow_type: "cross_device", core_flow: { dcql_query: { credentials: [] } },
    });

    const rejected = await post(body, { ...httpsHeaders, origin: "https://another.example" });
    assert.equal(rejected.status, 403);
    const created = await post(body, httpsHeaders);
    assert.equal(created.status, 200);
    const forwarded = JSON.parse(captured.at(-1));
    const sessionId = JSON.parse(created.body).sessionId;
    assert.equal(forwarded.flow_type, "same_device");
    assert.equal(forwarded.core_flow.sessionId, sessionId);
    assert.equal(forwarded.core_flow.signed_request, true);
    assert.equal(forwarded.portalSameDevice, undefined);

    const callback = new URL(forwarded.redirects.success_redirect_uri);
    assert.equal(callback.origin, origin);
    assert.equal(forwarded.redirects.error_redirect_uri, callback.href);
    assert.match(callback.pathname, /^\/wallet-return\/[a-f0-9]{64}$/);
    const state = callback.pathname.split("/").at(-1);
    const pathFor = state => "/api/verification-session/return/" + state;
    const cookie = created.headers["set-cookie"][0];
    assert.match(cookie, /^__Host-portal2-verification-/);
    for (const flag of ["Path=/", "HttpOnly", "Secure", "SameSite=Strict"]) assert.ok(cookie.includes(flag));

    const complete = (headers, path = pathFor(state)) => requestPortal({
      path, method: "POST", headers: { ...httpsHeaders, ...headers },
    });
    const [cookiePair] = cookie.split(";");
    const code = { "x-response-code": "wallet-code" };
    assert.equal((await complete(code)).status, 400);
    assert.equal((await complete({ ...code, cookie: cookiePair.replace(sessionId, "replacement-session") })).status, 400);
    assert.equal((await complete({ ...code, cookie: cookiePair, origin: "https://another.example" })).status, 403);
    assert.equal(resultLookups, 0);

    // A value and hash made by a different caller cannot replace the redirect persisted by Verifier2.
    const [name, value] = cookiePair.split("=");
    const checkBinding = async (binding, upstreamCalled) => {
      const alternateState = createHash("sha256").update(binding).digest("hex");
      const before = resultLookups;
      const response = await complete({
        ...code, cookie: name.replace(state, alternateState) + "=" + binding,
      }, pathFor(alternateState));
      assert.equal(response.status, 400);
      assert.equal(resultLookups - before, Number(upstreamCalled));
    };
    await checkBinding(value.replace(/\.[^.]+$/, "." + "b".repeat(43)), true);
    await checkBinding(value.replace(/\.\d+\./, "." + (Date.now() - 1000) + "."), false);

    const headers = { cookie: cookiePair };
    assert.equal((await complete(headers)).status, 400);
    assert.equal((await complete({ ...headers, "x-response-code": "wrong" })).status, 400);
    verificationStatus = "FAILED";
    const failed = await complete(headers);
    assert.deepEqual(JSON.parse(failed.body), { status: "FAILED" });
    verificationStatus = "SUCCESSFUL";
    const success = await complete({ ...headers, ...code });
    assert.equal(success.headers["cache-control"], "no-store");
    assert.match(success.headers["set-cookie"][0], /Max-Age=0/);
    assert.deepEqual(JSON.parse(success.body), { status: "SUCCESSFUL", credentials: { pid: ["synthetic PID"] } });
  });

  await t.test("keeps explicit Advanced redirects and Digital Credentials API payloads", async () => {
    const redirects = { success_redirect_uri: "https://caller.example/return" };
    for (const flow_type of ["same_device", "dc_api_openid4vp"]) {
      const result = await post(JSON.stringify({
        walletId: "eudi-reference-wallet", portalSameDevice: true, flow_type, redirects,
      }));
      assert.equal(result.status, 200);
      assert.equal(result.headers["set-cookie"], undefined);
      const forwarded = JSON.parse(captured.at(-1));
      assert.equal(forwarded.flow_type, flow_type);
      assert.deepEqual(forwarded.redirects, redirects);
    }
  });

  await t.test("injects server-held material for signed sessions and redacts upstream responses", async () => {
    const body = JSON.stringify({
      walletId: "eudi-reference-wallet",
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

    upstreamStatus = 422;
    const error = await post(body);
    assert.equal(error.status, 422);
    assert.doesNotMatch(error.body, /key-canary/);
  });
});
