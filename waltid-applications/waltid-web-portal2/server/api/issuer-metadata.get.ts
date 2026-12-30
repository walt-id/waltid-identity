import { createError, defineEventHandler, getQuery } from "h3";
import { getWallet, isWalletId } from "../../utils/walletCatalog";
import {
  communityMetadataUrl,
  communityProfilesUrl,
  enterpriseIssuerTarget,
  enterpriseMetadataUrl,
} from "../../utils/offerRouting";
import { enterpriseAuthorization } from "../utils/enterpriseSession";

import { fetchIssuerJson } from "../utils/issuerMetadata";

export default defineEventHandler(async (event) => {
  const walletId = getQuery(event).walletId;
  if (!isWalletId(walletId)) {
    throw createError({
      statusCode: 400,
      statusMessage:
        "walletId must be walt-id, eudi-reference-wallet, france-identite, d-you, or valera",
    });
  }

  const wallet = getWallet(walletId);
  if (wallet.issuer === "community") {
    const [credentialIssuerMetadata, profiles] = await Promise.all([
      fetchIssuerJson(communityMetadataUrl()),
      fetchIssuerJson(communityProfilesUrl()).catch(() => []),
    ]);
    const publicProfiles = (Array.isArray(profiles) ? profiles : []).flatMap((profile) => {
      if (!profile || typeof profile !== "object") return [];
      const record = profile as Record<string, unknown>;
      const profileId = record.profileId;
      const credentialConfigurationId = record.credentialConfigurationId;
      if (typeof profileId !== "string") return [];
      return [{
        profileId,
        name: typeof record.name === "string" ? record.name : profileId,
        credentialConfigurationId:
          typeof credentialConfigurationId === "string" ? credentialConfigurationId : undefined,
      }];
    });
    return {
      walletId,
      issuerKind: "community",
      credentialIssuerMetadata,
      profiles: publicProfiles,
    };
  }

  let issuerTarget: string;
  try {
    issuerTarget = enterpriseIssuerTarget(wallet);
  } catch (error) {
    throw createError({
      statusCode: 502,
      statusMessage: error instanceof Error ? error.message : "Enterprise issuer is not configured",
    });
  }

  const url = enterpriseMetadataUrl(issuerTarget);
  try {
    const credentialIssuerMetadata = await fetchIssuerJson(url);
    return { walletId, issuerKind: "enterprise", credentialIssuerMetadata, profiles: [] };
  } catch {
    const credentialIssuerMetadata = await fetchIssuerJson(url, await enterpriseAuthorization());
    return { walletId, issuerKind: "enterprise", credentialIssuerMetadata, profiles: [] };
  }
});
