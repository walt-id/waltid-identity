import assert from "node:assert/strict";
import { test } from "node:test";
import { effectScope, nextTick, ref } from "vue";
import { useAdvancedIssuer } from "../composables/useAdvancedIssuer.ts";
import { useProfiles } from "../composables/useProfiles.ts";
import { resolveOfferForward } from "./offerRouting.ts";
import { getWallet, type WalletId } from "./walletCatalog.ts";

const pid = {
  "pid-mdoc": { format: "mso_mdoc", doctype: "eu.europa.ec.eudi.pid.1" },
  "pid-sd-jwt": { format: "dc+sd-jwt", vct: "urn:eudi:pid:1" },
};
const mdl = { format: "mso_mdoc", doctype: "org.iso.18013.5.1.mDL" };

function metadata(configurations: object, deferred = false) {
  return Response.json({
    credentialIssuerMetadata: {
      credential_configurations_supported: configurations,
      ...(deferred && { deferred_credential_endpoint: "https://issuer.example/deferred" }),
    },
  });
}

function editor(id: WalletId, json = ref("")) {
  const community = useProfiles("/issuer-api");
  community.profiles.value = [{ profileId: "openBadgeCredential" }];
  return { json, ...useAdvancedIssuer(getWallet(id), "/issuer-api", community, json, ref(0)) };
}

test("EUDI offers keep the selected Enterprise ID across examples and edits", async (t) => {
  const requests: string[] = [];
  t.mock.method(globalThis, "fetch", async (url: string) => {
    requests.push(url);
    return metadata({ ...pid, mdl }, true);
  });
  const eudi = editor("eudi-reference-wallet");
  await eudi.catalog.load();
  assert.deepEqual(requests, ["/api/issuer-metadata?walletId=eudi-reference-wallet"]);
  assert.equal(eudi.readPayload().profileId, "pid-mdoc");
  eudi.selectProfile("pid-sd-jwt");
  assert.deepEqual(eudi.catalog.detail("pid-sd-jwt"), pid["pid-sd-jwt"]);
  const deferred = eudi.catalog.options.examples.value.find(e => e.title === "Authorized (deferred)");
  assert.ok(deferred);
  eudi.json.value = JSON.stringify(eudi.mapExamplePayload(deferred.payload));
  assert.equal(eudi.payloadError.value, null);
  process.env.NUXT_ES_BASE_URL = "https://issuer.example";
  process.env.NUXT_ES_EUDI_REF_ISSUER_TARGET = "demo.eudi";
  const forward = resolveOfferForward({ ...eudi.readPayload(), walletId: "eudi-reference-wallet" });
  assert.equal(forward.url, "https://issuer.example/v2/demo.eudi.pid-sd-jwt/issuer-service-api/credentials/offers");
  assert.deepEqual(forward.body, {
    authMethod: "AUTHORIZED", valueMode: "BY_REFERENCE", issuerStateMode: "INCLUDE", deferred: true,
  });
  for (const edit of [
    { credentialConfigurationId: "mdl" }, { profileId: "openBadgeCredential" },
    { runtimeOverrides: { x5Chain: [] } }, { authMethod: "" },
  ]) {
    eudi.json.value = JSON.stringify({ profileId: "pid-sd-jwt", authMethod: "AUTHORIZED", ...edit });
    assert.ok(eudi.payloadError.value);
  }
});

test("wallet and issuer capabilities constrain Advanced issuance", async (t) => {
  t.mock.method(globalThis, "fetch", async (url: string) =>
    metadata(url.endsWith("valera") ? pid : { ...pid, mdl }, !url.endsWith("eudi-reference-wallet")));
  const expected = {
    "eudi-reference-wallet": ["pid-mdoc", "pid-sd-jwt", "mdl"],
    valera: ["pid-mdoc", "pid-sd-jwt"],
    "d-you": ["mdl"],
    "france-identite": [],
  };
  for (const [id, ids] of Object.entries(expected)) {
    const offer = editor(id as WalletId);
    await offer.catalog.load();
    assert.deepEqual(offer.catalog.profiles.value.map(p => p.profileId), ids, id);
    assert.equal(offer.payloadError.value === null, ids.length > 0, id);
    assert.ok(offer.catalog.options.examples.value.every(e => !e.title.includes("deferred")), id);
    if (ids.length) {
      offer.json.value = JSON.stringify({ ...offer.readPayload(), deferred: true });
      assert.ok(offer.payloadError.value, id);
    }
  }
});

test("a late load cannot seed the next wallet or fall back to Community on failure", async (t) => {
  let finish!: (response: Response) => void;
  const pending = new Promise<Response>(resolve => { finish = resolve; });
  t.mock.method(globalThis, "fetch", async (url: string) =>
    url.endsWith("valera") ? new Response(null, { status: 502 }) : pending);
  const json = ref("");
  const scope = effectScope();
  const previous = scope.run(() => editor("eudi-reference-wallet", json))!;
  const loading = previous.catalog.load();
  scope.stop();
  const current = editor("valera", json);
  await current.catalog.load();
  finish(metadata({ mdl }));
  await loading;
  await nextTick();
  assert.equal(json.value, "");
  assert.equal(current.catalog.error.value, "HTTP 502");
  assert.deepEqual(current.catalog.profiles.value, []);
  assert.deepEqual(current.catalog.options.examples.value, []);
  json.value = JSON.stringify({ profileId: "pid-mdoc", authMethod: "PRE_AUTHORIZED" });
  assert.ok(current.payloadError.value);
});

test("walt.id keeps the OSS Swagger example, profile ID and full profile detail", async (t) => {
  const profile = { profileId: "eudiPidMdoc", credentialConfigurationId: "pid-mdoc" };
  const value = { profileId: profile.profileId, authMethod: "PRE_AUTHORIZED" };
  const content = { "application/json": { examples: { Community: { value } } } };
  t.mock.method(globalThis, "fetch", async (url: string) => {
    if (url === "/issuer-api/issuer2/profiles") return Response.json([{ profileId: "other" }, profile]);
    if (url === "/issuer-api/issuer2/profiles/eudiPidMdoc") return Response.json(profile);
    if (url === "/issuer-api/api.json") {
      return Response.json({ paths: { "/issuer2/credential-offers": { post: { requestBody: { content } } } } });
    }
    throw new Error(url);
  });
  const oss = editor("walt-id");
  await oss.catalog.load();
  await t.waitFor(() => assert.equal(oss.catalog.detailLoading.value, false));
  assert.equal(oss.selectedProfile.value, profile.profileId);
  assert.deepEqual(oss.readPayload(), value);
  assert.deepEqual(oss.catalog.detail(profile.profileId), profile);
  oss.json.value = "{";
  assert.ok(oss.payloadError.value);
});

test("switching from Community to Valera drops the old selection and DC API delivery", async (t) => {
  const community = { profileId: "eudiPidMdoc", credentialConfigurationId: "pid-mdoc" };
  t.mock.method(globalThis, "fetch", async (url: string) => {
    if (url === "/api/issuer-metadata?walletId=valera") return metadata(pid, true);
    if (url.endsWith("/api.json")) return Response.json({ paths: {} });
    return Response.json(url.endsWith("/profiles") ? [community] : community);
  });
  process.env.NUXT_ES_BASE_URL = "https://issuer.example";
  process.env.NUXT_ES_VALERA_ISSUER_TARGET = "demo.valera";
  const sent: [string, Record<string, unknown>][] = [];
  const session = {
    createOffer: async (payload: unknown) => { sent.push(["qr", payload as Record<string, unknown>]); },
    createDcApiOffer: async (payload: unknown) => { sent.push(["dc_api", payload as Record<string, unknown>]); },
  };
  const json = ref(JSON.stringify({ profileId: "eudiPidMdoc", authMethod: "PRE_AUTHORIZED" }));
  const scope = effectScope();
  const previous = scope.run(() => editor("walt-id", json))!;
  await previous.catalog.load();
  await nextTick();
  previous.selectProfile("eudiPidMdoc");
  previous.useDcApi.value = true;
  await previous.sendOffer(session, previous.readPayload(), false);
  assert.equal(sent.pop()?.[0], "dc_api");
  scope.stop();

  // Keep the old payload to show that it cannot be sent, even without the reset in app.vue.
  const valera = editor("valera", json);
  assert.equal(valera.useDcApi.value, false);
  await valera.catalog.load();
  await nextTick();
  assert.ok(valera.payloadError.value);
  json.value = "";
  valera.useDcApi.value = true;
  for (const id of ["pid-mdoc", "pid-sd-jwt"]) {
    json.value = JSON.stringify(valera.mapExamplePayload(valera.catalog.options.examples.value[0]!.payload));
    valera.selectProfile(id);
    assert.equal(valera.payloadError.value, null);
    await valera.sendOffer(session, valera.readPayload(), false);
    const [delivery, payload] = sent.pop()!;
    assert.equal(delivery, "qr");
    const forward = resolveOfferForward({ ...payload, walletId: "valera" });
    assert.equal(forward.url, `https://issuer.example/v2/demo.valera.${id}/issuer-service-api/credentials/offers`);
  }
});
