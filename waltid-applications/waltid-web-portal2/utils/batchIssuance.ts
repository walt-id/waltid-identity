import type { WalletId } from "./walletCatalog.ts";

export interface BatchReview {
  walletId: WalletId;
  configurationId: string;
  limit: number;
  copies?: number;
  preAuthorized: boolean;
}

export function supportedBatchSize(
  walletId: WalletId,
  configuration: { doctype?: string; vct?: string; proof_types_supported?: unknown } | undefined,
  issuerLimit: number | undefined,
): number {
  if (issuerLimit === undefined || !Number.isSafeInteger(issuerLimit) || issuerLimit < 2) return 0;
  const proofs = configuration?.proof_types_supported;
  if (!proofs || typeof proofs !== "object" || !("jwt" in proofs) || walletId === "france-identite") return 0;
  // The d-you iOS wallet requests multiple keys for PID only.
  if (walletId === "d-you" && configuration?.doctype !== "eu.europa.ec.eudi.pid.1" &&
      configuration?.vct !== "urn:eudi:pid:de:1") return 0;
  return issuerLimit;
}

export function batchReceiveBody(offerUrl: string, configurationId: string, copies: number) {
  return {
    offerUrl,
    credentials: [{
      credentialConfigurationId: configurationId,
      holderBindings: Array.from({ length: copies }, (_, index) => ({ keyId: `{holderKeyId${index + 1}}` })),
    }],
  };
}
