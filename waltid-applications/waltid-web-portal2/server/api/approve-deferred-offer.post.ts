import { createError, defineEventHandler, readBody, sendNoContent } from "h3";
import { getWallet, isWalletId } from "../../utils/walletCatalog";
import { deferredOfferBase, deferredOfferId } from "../utils/deferredApproval";
import { enterpriseAuthorization } from "../utils/enterpriseSession";

export default defineEventHandler(async (event) => {
  const { walletId, token } = await readBody(event) ?? {};
  if (!isWalletId(walletId) || typeof token !== "string" || !/^[a-f0-9]{64}$/.test(token)) {
    throw createError({ statusCode: 400, statusMessage: "Invalid deferred approval" });
  }
  const wallet = getWallet(walletId);
  const base = deferredOfferBase(wallet);
  const response = await fetch(`${base}/${deferredOfferId(base, token)}/deferred/complete`, {
    method: "POST",
    headers: wallet.issuer === "enterprise" ? { authorization: await enterpriseAuthorization() } : {},
    redirect: "error",
  });
  if (!response.ok) {
    throw createError({ statusCode: response.status, statusMessage: "Issuer could not approve this offer" });
  }
  return sendNoContent(event);
});
