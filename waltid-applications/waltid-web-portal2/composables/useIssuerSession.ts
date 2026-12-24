import {
  enrichCredentialOfferForDcApi,
  formatDcApiIssuanceUnsupportedMessage,
  getDcApiIssuanceSupport,
  invokeDigitalCredentialsCreate,
  parseCredentialOfferFromUrl,
} from "~/utils/dcApiIssuance";

import type { WalletId } from "~/utils/walletCatalog";

export interface IssuerSessionResult {
  offerId: string;
  sessionId: string;
  credentialOffer: string;
  txCodeValue?: string;
  flowType: "qr" | "dc_api";
  suggestedCopies?: number;
  approval?: {
    token: string;
    walletId: WalletId;
    status: "pending" | "sending" | "approved" | "failed";
  };
}

type CredentialOfferCreateResponse = {
  offerId?: string;
  sessionId?: string;
  credentialOffer?: string;
  txCodeValue?: string;
  approvalToken?: string;
  eventsUrl?: string;
  credentialIssuerMetadataUrl?: string;
  authorizationServerMetadataUrl?: string;
};

export function useIssuerSession(issuerBase: string) {
  const result = ref<IssuerSessionResult | null>(null);
  const loading = ref(false);
  const error = ref<string | null>(null);

  const sse = useSSE();
  const handoff = useIssuanceHandoff(sse);
  const { walletId } = useSelectedWallet();

  let requestNumber = 0;
  onScopeDispose(() => { requestNumber++; });
  watch(walletId, clear, { flush: "sync" });

  function createOffer(payload: unknown, suggestedCopies?: number) {
    return startOffer(payload, "qr", false, suggestedCopies);
  }

  function createDcApiOffer(payload: unknown, mediationRequired = false) {
    return startOffer(payload, "dc_api", mediationRequired);
  }

  async function startOffer(
    payload: unknown,
    flowType: IssuerSessionResult["flowType"],
    mediationRequired: boolean,
    suggestedCopies?: number,
  ) {
    const request = ++requestNumber;
    const requestWallet = walletId.value;
    loading.value = true;
    error.value = null;
    result.value = null;
    handoff.reset();
    sse.reset();

    try {
      let createPayload = payload;
      if (flowType === "dc_api") {
        const support = getDcApiIssuanceSupport();
        if (!support.supported) throw new Error(formatDcApiIssuanceUnsupportedMessage(support));
        const fields = payload && typeof payload === "object" && !Array.isArray(payload) ? payload : {};
        createPayload = { ...fields, valueMode: "BY_VALUE" };
      }

      const data = await postCredentialOffer(createPayload, requestWallet);
      if (request !== requestNumber) return;
      const receipt = normalizeCreateResponse(data);
      result.value = {
        ...receipt,
        flowType,
        suggestedCopies,
        approval: data.approvalToken
          ? { token: data.approvalToken, walletId: requestWallet, status: "pending" }
          : undefined,
      };
      const eventsUrl = data.eventsUrl || `${issuerBase}/issuer2/sessions/${encodeURIComponent(receipt.sessionId)}/events`;
      sse.open(eventsUrl);
      if (flowType === "qr") return;

      const offer = parseCredentialOfferFromUrl(receipt.credentialOffer);
      const [credentialIssuerMetadata, authorizationServerMetadata] =
        await Promise.all([
          fetchJson<unknown>(
            data.credentialIssuerMetadataUrl ||
              `${issuerBase}/.well-known/openid-credential-issuer/openid4vci`,
          ),
          fetchJson<unknown>(
            data.authorizationServerMetadataUrl ||
              `${issuerBase}/.well-known/oauth-authorization-server/openid4vci`,
          ),
        ]);

      if (request !== requestNumber) return;
      const enrichedOffer = enrichCredentialOfferForDcApi(
        offer,
        credentialIssuerMetadata,
        authorizationServerMetadata,
      );

      void invokeDigitalCredentialsCreate(enrichedOffer, mediationRequired).then(
        () => {
          if (request === requestNumber) handoff.completed();
        },
        (e) => {
          if (request !== requestNumber) return;
          handoff.rejected(receipt.sessionId, eventsUrl, e instanceof Error ? e.message : String(e));
        },
      );
    } catch (e) {
      if (request === requestNumber) error.value = e instanceof Error ? e.message : "Unknown error";
    } finally {
      if (request === requestNumber) loading.value = false;
    }
  }

  async function postCredentialOffer(
    payload: unknown,
    requestWallet: WalletId,
  ): Promise<CredentialOfferCreateResponse> {
    const body =
      payload && typeof payload === "object" && !Array.isArray(payload)
        ? { ...(payload as Record<string, unknown>), walletId: requestWallet }
        : { walletId: requestWallet };
    const res = await fetch("/api/credential-offers", {
      method: "POST",
      headers: {
        "content-type": "application/json",
        accept: "application/json",
      },
      body: JSON.stringify(body),
    });
    if (!res.ok) {
      const body = await res.text();
      throw new Error(`HTTP ${res.status}: ${body}`);
    }
    return (await res.json()) as CredentialOfferCreateResponse;
  }

  async function approve() {
    const approval = result.value?.approval;
    if (!approval || approval.status === "sending" || approval.status === "approved") return;
    approval.status = "sending";
    try {
      await $fetch("/api/approve-deferred-offer", {
        method: "POST",
        body: { token: approval.token, walletId: approval.walletId },
      });
      approval.status = "approved";
    } catch {
      approval.status = "failed";
    }
  }

  function clear() {
    requestNumber++;
    result.value = null;
    error.value = null;
    loading.value = false;
    handoff.reset();
    sse.reset();
  }

  return {
    result,
    loading,
    error,
    handoff,
    createOffer,
    createDcApiOffer,
    approve,
    clear,
    sse,
  };
}

function normalizeCreateResponse(data: CredentialOfferCreateResponse) {
  const offerId = data.offerId ?? data.sessionId;
  const sessionId = data.sessionId ?? data.offerId;
  const credentialOffer = data.credentialOffer;

  if (!offerId || !sessionId) {
    throw new Error("No offerId/sessionId returned from create endpoint");
  }
  if (!credentialOffer) {
    throw new Error("No credentialOffer returned from create endpoint");
  }

  return {
    offerId,
    sessionId,
    credentialOffer,
    txCodeValue: data.txCodeValue,
  };
}

async function fetchJson<T>(url: string): Promise<T> {
  const response = await fetch(url, {
    method: "GET",
    headers: { accept: "application/json" },
  });
  if (!response.ok) {
    const errorText = await response.text().catch(() => "");
    throw new Error(`HTTP ${response.status}: ${errorText}`);
  }

  const text = await response.text();
  if (!text) return {} as T;

  try {
    return JSON.parse(text) as T;
  } catch {
    return { raw: text } as T;
  }
}
