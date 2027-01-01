import { isPidConfiguration, type IssuerMetadataForDcql } from "./dcqlFromIssuerMetadata.ts";

export const WALLET_IDS = [
  "walt-id",
  "eudi-reference-wallet",
  "france-identite",
  "d-you",
  "valera",
] as const;

export type WalletId = (typeof WALLET_IDS)[number];

export type IssuerKind = "community" | "enterprise";

export interface WalletDefinition {
  id: WalletId;
  label: string;
  learnMoreUrl: string;
  issuer: IssuerKind;
  /** Server env var holding the Enterprise issuer service target. */
  issuerTargetEnv?: string;
  /** Verifier material injected by portal2. Absent for unsigned wallets. */
  materialId?: "german-eudi-wallet" | "france-identite" | "eudi-reference-wallet";
  dcApi: { issuance: boolean; presentation: boolean };
  /** When false, the portal keeps verification and does not offer issuance. */
  issuance: boolean;
  deferredIssuance: boolean;
  verification: {
    signed: boolean;
    encrypted: boolean;
  };
}

export const WALLETS: readonly WalletDefinition[] = [
  {
    id: "walt-id",
    label: "walt.id Wallet",
    learnMoreUrl:
      "https://github.com/walt-id/waltid-identity#test-out-the-waltid-products",
    issuer: "community",
    dcApi: { issuance: true, presentation: true },
    issuance: true,
    deferredIssuance: true,
    verification: { signed: false, encrypted: false },
  },
  {
    id: "eudi-reference-wallet",
    label: "🇪🇺 EUDI Reference Wallet",
    learnMoreUrl: "https://docs.eudi.dev/latest/test/wallet-application/",
    issuer: "enterprise",
    issuerTargetEnv: "NUXT_ES_EUDI_REF_ISSUER_TARGET",
    materialId: "eudi-reference-wallet",
    dcApi: { issuance: false, presentation: true },
    issuance: true,
    deferredIssuance: true,
    verification: { signed: true, encrypted: true },
  },
  {
    id: "france-identite",
    label: "🇫🇷 France Identité",
    learnMoreUrl: "https://france-identite.gouv.fr/",
    issuer: "enterprise",
    issuerTargetEnv: "NUXT_ES_FRANCE_IDENTITE_ISSUER_TARGET",
    materialId: "france-identite",
    dcApi: { issuance: false, presentation: false },
    issuance: false,
    deferredIssuance: false,
    verification: { signed: true, encrypted: true },
  },
  {
    id: "d-you",
    label: "🇩🇪 d-you",
    learnMoreUrl:
      "https://bmi.usercontent.opencode.de/eudi-wallet/developer-guide/sandbox/onboarding/#sandbox-wallet-app-access",
    issuer: "enterprise",
    issuerTargetEnv: "NUXT_ES_DYOU_ISSUER_TARGET",
    materialId: "german-eudi-wallet",
    dcApi: { issuance: false, presentation: false },
    issuance: true,
    deferredIssuance: false,
    verification: { signed: true, encrypted: true },
  },
  {
    id: "valera",
    label: "🇦🇹 Valera",
    learnMoreUrl: "https://github.com/a-sit-plus/valera",
    issuer: "enterprise",
    issuerTargetEnv: "NUXT_ES_VALERA_ISSUER_TARGET",
    // Valera accepts the same verifier identity as the EUDI Reference Wallet.
    materialId: "eudi-reference-wallet",
    dcApi: { issuance: false, presentation: false },
    issuance: true,
    deferredIssuance: false,
    verification: { signed: true, encrypted: true },
  },
];

/** The German sandbox grants our issuer an EAA role, but no PID-provider entitlement. */
export function canIssueCredential(
  wallet: WalletDefinition,
  configuration?: IssuerMetadataForDcql,
  configurationId?: string,
): boolean {
  return wallet.issuance &&
    (wallet.id !== "d-you" || !isPidConfiguration(configuration, configurationId));
}

export function isWalletId(value: unknown): value is WalletId {
  return typeof value === "string" && (WALLET_IDS as readonly string[]).includes(value);
}

export function getWallet(id: string): WalletDefinition {
  const wallet = WALLETS.find((entry) => entry.id === id);
  if (!wallet) {
    throw new Error(
      "walletId must be walt-id, eudi-reference-wallet, france-identite, d-you, or valera",
    );
  }
  return wallet;
}
