import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createServer } from "node:http";
import { describe, test } from "node:test";

const root = "waltid.portal-wallets";
const eudi = `${root}.eudi-reference`;
const dyou = `${root}.d-you`;
const valera = `${root}.valera`;
const signer = {
  issuerKeyId: `${root}.kms.eudi-key`,
  x5Chain: [{ type: "pem-encoded-x509-certificate-descriptor", pemEncodedCertificate: "synthetic-certificate" }],
};

/** In-memory issuer API. Like Enterprise, an update replaces the whole configuration or profile. */
async function enterprise(t) {
  const issuers = new Map();
  const profiles = new Map();
  const writes = [];
  const failures = new Map();
  const dependencies = new Set();
  const server = createServer(async (req, res) => {
    let text = "";
    for await (const chunk of req) text += chunk;
    const body = text ? JSON.parse(text) : undefined;
    const reply = (code, value = {}) => {
      res.writeHead(code, { "content-type": "application/json" });
      res.end(typeof value === "string" ? value : JSON.stringify(value));
    };
    const [, , target, api, ...path] = req.url.split("/");
    const route = `${req.method} ${api}/${path.join("/")}`;
    if (failures.has(`${req.method} ${target}`)) return reply(...failures.get(`${req.method} ${target}`));
    const view = (store) => store.has(target)
      ? reply(200, store.get(target))
      : reply(404, { message: `Target entry not found for path '${target}'` });
    const store = (map, value) => {
      writes.push(`${req.method} ${target}`);
      map.set(target, structuredClone(value));
      reply(200);
    };
    if (req.url === "/v1/organization/create") return reply(403);
    if (route === "GET issuer-service-api/configuration/view") return view(issuers);
    if (route === "GET issuer-service-api/credentials/profiles") return view(profiles);
    if (route === "PUT issuer-service-api/configuration/update") {
      return "type" in body ? reply(400, { message: "Unknown key 'type'" }) : store(issuers, body);
    }
    if (route === "POST resource-api/services/create" && body.type === "issuer2") {
      if (issuers.has(target)) return reply(400, { message: `Child ${target} already exists` });
      const { type, ...configuration } = body;
      return store(issuers, configuration);
    }
    if (route === "POST issuer-service-api/credentials/profiles") {
      return profiles.has(target) ? reply(400, { message: "Credential profile already exists" }) : store(profiles, body);
    }
    if (route === "PUT issuer-service-api/credentials/profiles") return store(profiles, body);
    if (route === "POST x509-service-api/dependencies/add") dependencies.add(`${target} ${body.dependency}`);
    if (route.startsWith("POST x509-service-api/iso/") && !dependencies.has(`${target} ${root}.kms`)) {
      return reply(400, { message: "Could not resolve kms for key ref" });
    }
    reply(200, { certificatePEM: "synthetic-signer" });
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  t.after(() => new Promise(resolve => server.close(resolve)));

  async function provision() {
    writes.length = 0;
    const script = spawn("bash", ["scripts/provision-enterprise-demo.sh"], {
      env: {
        PATH: process.env.PATH,
        NO_PROXY: "*",
        ES_ADMIN_TOKEN: "synthetic-token",
        ES_BASE_URL: `http://waltid.localhost:${server.address().port}`,
      },
    });
    let stdout = "";
    let stderr = "";
    script.stdout.on("data", chunk => { stdout += chunk; });
    script.stderr.on("data", chunk => { stderr += chunk; });
    const code = await new Promise(resolve => script.on("close", resolve));
    return { code, stdout, stderr };
  }

  const configureSigner = () =>
    profiles.set(`${eudi}.pid-mdoc`, { ...profiles.get(`${eudi}.pid-mdoc`), ...signer });
  return { issuers, profiles, writes, failures, provision, configureSigner };
}

const signerOf = ({ issuerKeyId, x5Chain }) => ({ issuerKeyId, x5Chain });

describe("Enterprise demo provisioning", { concurrency: true }, () => {
  test("Valera is published only after the EUDI Reference signer is configured", async (t) => {
    const api = await enterprise(t);
    const fresh = await api.provision();
    assert.equal(fresh.code, 0, fresh.stderr);
    assert.match(fresh.stderr, /Skipping the Valera issuer/);
    assert.match(fresh.stdout, /^NUXT_ES_VALERA_ISSUER_TARGET=$/m);
    assert.ok(!api.issuers.has(valera));
    assert.ok(!api.profiles.has(`${valera}.pid-mdoc`));
    assert.ok(api.profiles.has(`${eudi}.sca-payment`));

    api.configureSigner();
    const rerun = await api.provision();
    assert.equal(rerun.code, 0, rerun.stderr);
    assert.match(rerun.stdout, new RegExp(`^NUXT_ES_VALERA_ISSUER_TARGET=${valera}$`, "m"));
    assert.deepEqual(Object.keys(api.issuers.get(valera).credentialConfigurations), ["pid-mdoc", "pid-sd-jwt"]);
    for (const id of ["pid-mdoc", "pid-sd-jwt"]) {
      assert.deepEqual(signerOf(api.profiles.get(`${valera}.${id}`)), signer, id);
    }
  });

  test("a rerun repairs Valera profiles without a signer and keeps complete ones", async (t) => {
    const api = await enterprise(t);
    await api.provision();
    api.configureSigner();
    await api.provision();
    const mdoc = api.profiles.get(`${valera}.pid-mdoc`);
    const otherChain = [{ pemEncodedCertificate: "other-certificate" }];
    for (const incomplete of [{ issuerKeyId: "old-key", x5Chain: undefined }, { issuerKeyId: " ", x5Chain: otherChain }]) {
      api.profiles.set(`${valera}.pid-mdoc`, { ...mdoc, ...incomplete, name: "Custom name" });
      const repair = await api.provision();
      assert.equal(repair.code, 0, repair.stderr);
      assert.deepEqual(api.profiles.get(`${valera}.pid-mdoc`), { ...mdoc, name: "Custom name" });
      assert.ok(!api.writes.includes(`PUT ${valera}.pid-sd-jwt`));
    }

    const own = { issuerKeyId: "valera-key", x5Chain: [{ pemEncodedCertificate: "valera-certificate" }] };
    api.profiles.set(`${valera}.pid-mdoc`, { ...mdoc, ...own });
    assert.equal((await api.provision()).code, 0);
    assert.deepEqual(signerOf(api.profiles.get(`${valera}.pid-mdoc`)), own);
  });

  test("a rerun keeps issuer settings and Valera does not inherit the EUDI registration", async (t) => {
    const api = await enterprise(t);
    await api.provision();
    api.configureSigner();
    const settings = {
      issuerRegistrationCertificate: "eudi-registration",
      signedMetadata: { signingMethod: { type: "key-reference", reference: signer.issuerKeyId } },
      authProviderConfiguration: { name: "Keycloak" },
      batchCredentialIssuance: { batch_size: 3 },
    };
    for (const target of [eudi, dyou]) {
      const current = api.issuers.get(target);
      api.issuers.set(target, {
        ...current, ...settings,
        tokenKeyId: signer.issuerKeyId,
        credentialConfigurations: { ...current.credentialConfigurations, custom: { format: "dc+sd-jwt" } },
      });
    }
    const before = [eudi, dyou].map(target => structuredClone(api.issuers.get(target)));

    const rerun = await api.provision();
    assert.equal(rerun.code, 0, rerun.stderr);
    assert.ok(api.writes.includes(`PUT ${eudi}`));
    assert.deepEqual([eudi, dyou].map(target => api.issuers.get(target)), before);
    const created = api.issuers.get(valera);
    assert.equal(created.tokenKeyId, signer.issuerKeyId);
    assert.deepEqual(created.signedMetadata, settings.signedMetadata);
    assert.ok(!("issuerRegistrationCertificate" in created));

    created.issuerRegistrationCertificate = "valera-registration";
    assert.equal((await api.provision()).code, 0);
    assert.equal(api.issuers.get(valera).issuerRegistrationCertificate, "valera-registration");
  });

  test("a failed read stops the script before it writes to that issuer", async (t) => {
    const api = await enterprise(t);
    await api.provision();
    api.configureSigner();
    await api.provision();
    for (const [target, issuer] of [[eudi, eudi], [`${valera}.pid-mdoc`, valera]]) {
      for (const failure of [
        [500, { message: "unavailable" }], [403], [404, "<html>proxy</html>"], [404, { message: "Route not found" }],
        [404, { message: "Target entry not found for path 'another.target'" }],
      ]) {
        api.failures.set(`GET ${target}`, failure);
        const result = await api.provision();
        assert.notEqual(result.code, 0, `${target} ${failure[0]}`);
        assert.match(result.stderr, /the current state is unknown/);
        assert.ok(!api.writes.some(write => write.includes(issuer)), `${target} ${failure[0]}`);
        api.failures.clear();
      }
    }
  });
});
