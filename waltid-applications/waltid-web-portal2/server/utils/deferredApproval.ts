import { createHash, randomBytes } from "node:crypto";
import { communityOfferUrl, enterpriseIssuerTarget, enterpriseBaseUrl, joinUrl } from "../../utils/offerRouting.ts";
import type { WalletDefinition } from "../../utils/walletCatalog.ts";

export function deferredOfferBase(wallet: WalletDefinition): string {
  if (wallet.issuer === "community") return communityOfferUrl();
  return joinUrl(enterpriseBaseUrl(), `/v2/${enterpriseIssuerTarget(wallet)}/issuer-service-api/credentials/offers`);
}

// Only the creating browser receives the random preimage. The offer and wallet see its hash.
export function deferredOfferId(base: string, token: string): string {
  return createHash("sha256").update(base).update("\0").update(token).digest("hex");
}

export function newDeferredApproval(wallet: WalletDefinition) {
  const token = randomBytes(32).toString("hex");
  return { token, offerId: deferredOfferId(deferredOfferBase(wallet), token) };
}
