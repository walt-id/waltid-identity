import assert from "node:assert/strict";
import { test } from "node:test";
import { supportedBatchSize } from "./batchIssuance.ts";
import { deferredOfferBase, deferredOfferId, newDeferredApproval } from "../server/utils/deferredApproval.ts";
import { getWallet } from "./walletCatalog.ts";

test("batch review requires issuer support, JWT proofs and a compatible credential", () => {
  const pid = { doctype: "eu.europa.ec.eudi.pid.1", proof_types_supported: { jwt: {} } };
  assert.equal(supportedBatchSize("walt-id", pid, undefined), 0);
  assert.equal(supportedBatchSize("eudi-reference-wallet", pid, 1), 0);
  assert.equal(supportedBatchSize("walt-id", { proof_types_supported: {} }, 10), 0);
  assert.equal(supportedBatchSize("d-you", pid, 5), 5);
  assert.equal(supportedBatchSize("d-you", { ...pid, doctype: "org.iso.18013.5.1.mDL" }, 5), 0);
});

test("only the approval receipt derives the offer ID at its issuing service", () => {
  const wallet = getWallet("walt-id");
  const base = deferredOfferBase(wallet);
  const { token, offerId } = newDeferredApproval(wallet);
  assert.equal(deferredOfferId(base, token), offerId);
  assert.notEqual(deferredOfferId(base, offerId), offerId);
  assert.notEqual(deferredOfferId(base + "/other", token), offerId);
});
