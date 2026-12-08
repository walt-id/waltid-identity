import { isMobileWalletDevice } from "~/utils/walletLaunch";
import { parsePaymentJson, stringifyPaymentJson } from "~/utils/ts12Payment";
import {
  formatDcApiPresentationUnsupportedMessage,
  getDcApiPresentationSupport,
} from "~/utils/dcApiPresentation";

export interface VerifierSessionResult {
  sessionId: string;
  authorizationRequestUrl?: string;
  flowType: "qr" | "same_device" | "dc_api";
  finalInfo?: unknown;
}

const DC_API_POLL_INTERVAL_MS = 5_000;
const DC_API_MAX_POLL_ATTEMPTS = 12;

const DC_API_FLOW_TYPES = new Set(["dc_api_openid4vp", "dc_api_18013_7"]);

type CreateResponse = {
  sessionId?: string;
  id?: string;
  bootstrapAuthorizationRequestUrl?: string;
  fullAuthorizationRequestUrl?: string;
  authorizationRequestUrl?: string;
  request_uri?: string;
};

type DigitalCredentialsNavigator = Navigator & {
  credentials?: {
    get?: (options: unknown) => Promise<unknown>;
  };
};

export function isDcApiFlowType(payload: unknown): boolean {
  if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
    return false;
  }
  const flowType = (payload as Record<string, unknown>).flow_type;
  return typeof flowType === "string" && DC_API_FLOW_TYPES.has(flowType);
}

export function useVerifierSession(verifierBase: string) {
  const result = ref<VerifierSessionResult | null>(null);
  const loading = ref(false);
  const error = ref<string | null>(null);

  const sse = useSSE();
  const { walletId } = useSelectedWallet();
  let activeRequest: AbortController | undefined;

  watch(walletId, clear, { flush: "sync" });
  onScopeDispose(() => activeRequest?.abort());

  function startRequest() {
    clear();
    activeRequest = new AbortController();
    loading.value = true;
    return activeRequest.signal;
  }

  function withWallet(payload: unknown): Record<string, unknown> {
    const body =
      payload && typeof payload === "object" && !Array.isArray(payload)
        ? { ...(payload as Record<string, unknown>) }
        : {};
    body.walletId = walletId.value;
    delete body.materialId;
    return body;
  }

  async function createSession(payload: unknown) {
    const body = withWallet(payload);
    const sameDevice = body.walletId !== "walt-id" && isMobileWalletDevice(navigator) &&
      body.flow_type === "cross_device";
    return createQrSession(body, sameDevice);
  }

  async function createPidSession(
    _materialId: string | undefined,
    payload: unknown,
  ) {
    return createSession(payload);
  }

  async function createQrSession(payload: Record<string, unknown>, sameDevice: boolean) {
    const signal = startRequest();

    try {
      const res = await fetch("/api/verification-session/create", {
        method: "POST",
        headers: {
          "content-type": "application/json",
          accept: "application/json",
        },
        body: stringifyPaymentJson({ ...payload, portalSameDevice: sameDevice }),
        signal,
      });
      if (!res.ok) {
        const body = await res.text();
        throw new Error(`HTTP ${res.status}: ${body}`);
      }

      const data: CreateResponse = await res.json();
      signal.throwIfAborted();
      const sessionId = data.sessionId ?? data.id;
      const authorizationRequestUrl =
        data.bootstrapAuthorizationRequestUrl ??
        data.fullAuthorizationRequestUrl ??
        data.authorizationRequestUrl ??
        data.request_uri;

      if (!sessionId || !authorizationRequestUrl) {
        throw new Error("Verifier did not return a session and request link");
      }
      result.value = { sessionId, authorizationRequestUrl, flowType: sameDevice ? "same_device" : "qr" };
      sse.open(`${verifierBase}/verification-session/${encodeURIComponent(sessionId)}/events`);
    } catch (e) {
      if (!signal.aborted) error.value = e instanceof Error ? e.message : "Unknown error";
    } finally {
      if (!signal.aborted) loading.value = false;
    }
  }

  async function createDcApiSession(
    payload: unknown,
    mediationRequired = false,
  ) {
    const signal = startRequest();

    try {
      sse.addEvent({ event: "DC_API_FLOW_STARTED", status: "STARTED" });

      const createResponse = await fetchJson<CreateResponse>(
        "/api/verification-session/create",
        {
          method: "POST",
          headers: {
            "content-type": "application/json",
            accept: "application/json",
          },
          body: stringifyPaymentJson(withWallet(withPortalExpectedOrigins(payload))),
          signal,
        },
      );

      signal.throwIfAborted();
      const sessionId = createResponse.sessionId ?? createResponse.id;
      if (!sessionId)
        throw new Error("No sessionId returned from create endpoint");

      result.value = { sessionId, flowType: "dc_api" };
      sse.addEvent({ event: "DC_API_SESSION_CREATED", sessionId });

      const dcApiRequest = await fetchJson<unknown>(
        `${verifierBase}/verification-session/${encodeURIComponent(sessionId)}/request`,
        { method: "GET", headers: { accept: "application/json" }, signal },
      );
      signal.throwIfAborted();
      sse.addEvent({ event: "DC_API_REQUEST_FETCHED", request: dcApiRequest });

      const dcApiResponse = await invokeDigitalCredentialsApi(
        dcApiRequest,
        mediationRequired,
        signal,
      );
      signal.throwIfAborted();
      sse.addEvent({
        event: "DC_API_WALLET_RESPONSE_RECEIVED",
        response: dcApiResponse,
      });

      await fetchAny(
        `${verifierBase}/verification-session/${encodeURIComponent(sessionId)}/response`,
        {
          method: "POST",
          headers: {
            "content-type": "application/json",
            accept: "application/json",
          },
          body: stringifyPaymentJson(dcApiResponse),
          signal,
        },
      );
      signal.throwIfAborted();
      sse.addEvent({ event: "DC_API_WALLET_RESPONSE_POSTED" });

      const finalInfo = await pollInfo(sessionId, signal);
      signal.throwIfAborted();
      result.value = { sessionId, flowType: "dc_api", finalInfo };
      sse.setTerminal("SUCCESSFUL", finalInfo);
    } catch (e) {
      if (signal.aborted) return;
      error.value = e instanceof Error ? e.message : "Unknown error";
      sse.setTerminal("FAILED", {
        event: "DC_API_FLOW_FAILED",
        status: "FAILED",
        message: error.value,
      });
    } finally {
      if (!signal.aborted) loading.value = false;
    }
  }

  async function pollInfo(sessionId: string, signal: AbortSignal): Promise<unknown> {
    for (let attempt = 1; attempt <= DC_API_MAX_POLL_ATTEMPTS; attempt += 1) {
      const info = await fetchJson<unknown>(
        `${verifierBase}/verification-session/${encodeURIComponent(sessionId)}/info`,
        { method: "GET", headers: { accept: "application/json" }, signal },
      );
      signal.throwIfAborted();
      const status = getInfoStatus(info);
      sse.addEvent({
        event: "DC_API_INFO_POLL",
        attempt,
        status: status ?? "MISSING",
        info,
      });

      if (status === "SUCCESSFUL") return info;
      if (status === "FAILED")
        throw new Error("Verification failed with status FAILED");

      await sleep(DC_API_POLL_INTERVAL_MS);
    }

    throw new Error(
      `Result not available after ${DC_API_MAX_POLL_ATTEMPTS} polling attempts`,
    );
  }

  function clear() {
    activeRequest?.abort();
    activeRequest = undefined;
    result.value = null;
    error.value = null;
    loading.value = false;
    sse.reset();
  }

  return {
    result,
    loading,
    error,
    createSession,
    createPidSession,
    createDcApiSession,
    clear,
    sse,
  };
}

function withPortalExpectedOrigins(payload: unknown): unknown {
  if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
    return payload;
  }

  return {
    ...(payload as Record<string, unknown>),
    expectedOrigins: [window.location.origin],
  };
}

async function invokeDigitalCredentialsApi(
  requestPayload: unknown,
  mediationRequired: boolean,
  signal: AbortSignal,
): Promise<unknown> {
  const support = getDcApiPresentationSupport();
  if (!support.supported) {
    throw new Error(formatDcApiPresentationUnsupportedMessage(support));
  }

  const nav = navigator as DigitalCredentialsNavigator;
  const digitalPayload =
    requestPayload != null &&
    typeof requestPayload === "object" &&
    Object.prototype.hasOwnProperty.call(requestPayload, "digital")
      ? (requestPayload as { digital: unknown }).digital
      : { requests: [requestPayload] };

  const dcRequestPayload: { mediation?: string; digital: unknown; signal: AbortSignal } = {
    digital: digitalPayload,
    signal,
  };

  if (mediationRequired) dcRequestPayload.mediation = "required";

  const response = await nav.credentials!.get!(dcRequestPayload);
  if (response == null)
    throw new Error("Digital Credentials API returned empty response");
  return response;
}

async function fetchJson<T>(url: string, init: RequestInit): Promise<T> {
  const response = await fetchAny(url, init);
  const text = await response.text();
  if (!text) return {} as T;

  try {
    return parsePaymentJson(text) as T;
  } catch {
    return { raw: text } as T;
  }
}

async function fetchAny(url: string, init: RequestInit): Promise<Response> {
  const response = await fetch(url, init);
  if (!response.ok) {
    const errorText = await response.text().catch(() => "");
    throw new Error(`HTTP ${response.status}: ${errorText}`);
  }
  return response;
}

function getInfoStatus(info: unknown): string | null {
  if (!info || typeof info !== "object") return null;

  const rootStatus = (info as { status?: unknown }).status;
  if (typeof rootStatus === "string") return rootStatus.toUpperCase();

  const session = (info as { session?: unknown }).session;
  if (!session || typeof session !== "object") return null;

  const status = (session as { status?: unknown }).status;
  return typeof status === "string" ? status.toUpperCase() : null;
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => {
    setTimeout(resolve, ms);
  });
}
