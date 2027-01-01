import assert from "node:assert/strict";
import { test } from "node:test";
import {
  communityOfferBody,
  enterpriseOfferBody,
  enterpriseOfferUrl,
  resolveOfferForward,
} from "./offerRouting.ts";
import { applyVerificationPolicy, walletForVerification } from "./verificationRouting.ts";
import { canIssueCredential, getWallet } from "./walletCatalog.ts";

test("France Identité stays verification-only", () => {
  assert.equal(getWallet("france-identite").issuance, false);
  assert.equal(getWallet("eudi-reference-wallet").issuance, true);
  assert.equal(getWallet("d-you").issuance, true);
  assert.equal(getWallet("d-you").deferredIssuance, false);
});

test("d-you PID types remain verification-only while other credentials support issuance", () => {
  const dyou = getWallet("d-you");
  const eudi = getWallet("eudi-reference-wallet");
  for (const pid of [
    { format: "mso_mdoc", doctype: "eu.europa.ec.eudi.pid.1" },
    { format: "dc+sd-jwt", vct: "urn:eudi:pid:1" },
    { format: "dc+sd-jwt", vct: "urn:eudi:pid:de:1" },
  ]) {
    assert.equal(canIssueCredential(dyou, pid), false);
    assert.equal(canIssueCredential(eudi, pid), true);
  }
  assert.equal(canIssueCredential(dyou, { format: "mso_mdoc", doctype: "org.iso.18013.5.1.mDL" }), true);
  assert.equal(canIssueCredential(dyou, { format: "dc+sd-jwt", vct: "urn:eudi:sca:payment:1" }), true);
  assert.equal(canIssueCredential(getWallet("france-identite")), false);
});

test("Valera issues both PID formats from its own issuer", () => {
  process.env.NUXT_ES_BASE_URL = "https://issuer.example";
  process.env.NUXT_ES_VALERA_ISSUER_TARGET = "waltid.portal-wallets.valera";
  const valera = getWallet("valera");
  for (const [profileId, pid] of [
    ["pid-mdoc", { format: "mso_mdoc", doctype: "eu.europa.ec.eudi.pid.1" }],
    ["pid-sd-jwt", { format: "dc+sd-jwt", vct: "urn:eudi:pid:1" }],
  ] as const) {
    assert.equal(canIssueCredential(valera, pid, profileId), true);
    const forward = resolveOfferForward({ walletId: "valera", profileId, authMethod: "PRE_AUTHORIZED" });
    assert.equal(forward.url, enterpriseOfferUrl("waltid.portal-wallets.valera", profileId));
  }

  delete process.env.NUXT_ES_VALERA_ISSUER_TARGET;
  assert.throws(
    () => resolveOfferForward({ walletId: "valera", profileId: "pid-mdoc", authMethod: "PRE_AUTHORIZED" }),
    /NUXT_ES_VALERA_ISSUER_TARGET is not configured/,
  );
});

test("Valera shares verifier material without changing EUDI Reference Wallet routing", () => {
  assert.equal(walletForVerification({ walletId: "valera" }).id, "valera");
  assert.equal(getWallet("valera").materialId, "eudi-reference-wallet");
  assert.equal(walletForVerification({ materialId: "eudi-reference-wallet" }).id, "eudi-reference-wallet");
});

test("Simple view offers DC API creation only for a wallet with an issuance provider", () => {
  assert.deepEqual(getWallet("walt-id").dcApi, { issuance: true, presentation: true });
  assert.deepEqual(getWallet("eudi-reference-wallet").dcApi, { issuance: false, presentation: true });
});

test("community offers drop wallet selection and issuer configuration secrets", () => {
  const body = communityOfferBody({
    walletId: "walt-id",
    profileId: "openBadge",
    authMethod: "PRE_AUTHORIZED",
    signedMetadata: { signingMethod: { type: "x509-chain" } },
    runtimeOverrides: { credentialData: { name: "Ada" }, keyAttestationConfig: {} },
  });

  assert.equal(body.walletId, undefined);
  assert.equal(body.signedMetadata, undefined);
  assert.deepEqual(body.runtimeOverrides, { credentialData: { name: "Ada" } });
  assert.equal(body.profileId, "openBadge");
});

test("enterprise offers keep the offer contract and select the wallet issuer profile", () => {
  process.env.NUXT_ES_BASE_URL = "https://issuer.example";
  process.env.NUXT_ES_DYOU_ISSUER_TARGET = "waltid.portal-wallets.d-you";

  const forward = resolveOfferForward({
    walletId: "d-you",
    profileId: "pid-mdoc",
    authMethod: "PRE_AUTHORIZED",
    deferred: true,
    clientAuthenticationConfig: { supportedMethods: [] },
    runtimeOverrides: { credentialData: { given_name: "Ada" } },
  });

  assert.equal(
    forward.url,
    enterpriseOfferUrl("waltid.portal-wallets.d-you", "pid-mdoc"),
  );
  assert.equal(forward.authorization, undefined);
  assert.equal(forward.body.deferred, true);
  assert.deepEqual(forward.body, enterpriseOfferBody({
    deferred: true,
    authMethod: "PRE_AUTHORIZED",
    runtimeOverrides: { credentialData: { given_name: "Ada" } },
  }));
  assert.equal("clientAuthenticationConfig" in forward.body, false);
});

test("missing enterprise issuer target fails before the open issuer is used", () => {
  process.env.NUXT_ES_BASE_URL = "https://issuer.example";
  delete process.env.NUXT_ES_FRANCE_IDENTITE_ISSUER_TARGET;

  assert.throws(
    () =>
      resolveOfferForward({
        walletId: "france-identite",
        profileId: "pid-mdoc",
        authMethod: "PRE_AUTHORIZED",
      }),
    /NUXT_ES_FRANCE_IDENTITE_ISSUER_TARGET is not configured/,
  );
});

test("verification policy strips client crypto and follows the wallet", () => {
  const signed = applyVerificationPolicy(
    {
      walletId: "d-you",
      materialId: "german-eudi-wallet",
      flow_type: "cross_device",
      core_flow: {
        key: { d: "secret" },
        x5c: ["cert"],
        clientId: "from-browser",
        dcql_query: { credentials: [] },
      },
    },
    getWallet("d-you"),
  );
  const core = signed.core_flow as Record<string, unknown>;
  assert.equal(core.key, undefined);
  assert.equal(core.x5c, undefined);
  assert.equal(core.signed_request, true);
  assert.equal(core.encrypted_response, true);

  const unsigned = applyVerificationPolicy(
    {
      walletId: "walt-id",
      flow_type: "cross_device",
      core_flow: { signed_request: true, encrypted_response: true, key: { d: "x" } },
    },
    getWallet("walt-id"),
  );
  const openCore = unsigned.core_flow as Record<string, unknown>;
  assert.equal(openCore.signed_request, undefined);
  assert.equal(openCore.key, undefined);
});
