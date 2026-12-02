import assert from "node:assert/strict";
import { test } from "node:test";
import { isMobileWalletDevice, walletLaunchHref } from "./walletLaunch.ts";
import type { WalletId } from "./walletCatalog.ts";

const phone = { userAgent: "Mozilla/5.0 (iPhone)", maxTouchPoints: 5 };
const android = { userAgent: "Mozilla/5.0 (Linux; Android 15) Chrome/140.0", maxTouchPoints: 5 };
const desktop = { userAgent: "Mozilla/5.0 (Macintosh)", maxTouchPoints: 0 };
const web = "https://wallet.example/";
const query = "?request_uri=https%3A%2F%2Fexample.org%2Fid%3Fa%3D1%252B2&client_id=x509_hash%3Aabc";
const vp = "openid4vp://authorize" + query;
const offer = "openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fissuer.example%2Fa%252Bb";

test("desktop offers a QR for native wallets and the existing walt.id web handoff", () => {
  assert.equal(walletLaunchHref("d-you", desktop, "verify", vp, web), undefined);
  const webLink = new URL(walletLaunchHref("walt-id", desktop, "issue", offer, web, 3)!);
  assert.equal(webLink.searchParams.get("link"), offer);
  assert.equal(webLink.searchParams.get("copies"), "3");
  assert.equal(isMobileWalletDevice({ ...desktop, maxTouchPoints: 5 }), true);
  assert.equal(isMobileWalletDevice({ userAgent: "Windows NT", maxTouchPoints: 5 }), false);
});

test("native launches retain the complete request and offer bytes", () => {
  const cases: [WalletId, string, string][] = [
    ["eudi-reference-wallet", "openid-credential-offer", "eudi-openid4vp"],
    ["d-you", "haip-vci", "haip-vp"],
  ];
  for (const [wallet, issuance, verification] of cases) {
    assert.equal(walletLaunchHref(wallet, phone, "issue", offer, web), issuance + offer.slice(offer.indexOf(":")));
    assert.equal(walletLaunchHref(wallet, phone, "verify", vp, web), verification + "://authorize" + query);
  }
  assert.equal(walletLaunchHref("france-identite", phone, "verify", vp, web), vp);
  assert.equal(walletLaunchHref("france-identite", phone, "issue", offer, web), undefined);
  assert.equal(walletLaunchHref("d-you", phone, "issue", vp, web), undefined);
  assert.equal(walletLaunchHref("d-you", phone, "verify", "javascript:alert(1)", web), undefined);
});

test("Android Chrome targets the reference demo and German sandbox app packages", () => {
  assert.equal(walletLaunchHref("d-you", android, "verify", vp, web),
    "intent://authorize" + query + "#Intent;scheme=haip-vp;package=org.sprind.wallet.sandbox;end");
  assert.equal(walletLaunchHref("eudi-reference-wallet", android, "issue", offer, web),
    offer.replace("openid-credential-offer:", "intent:") + "#Intent;scheme=openid-credential-offer;package=eu.europa.ec.euidi;end");
});
