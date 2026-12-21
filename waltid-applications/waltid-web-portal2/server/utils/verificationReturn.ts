import { createHash, randomBytes, randomUUID } from "node:crypto";
import { createError, getCookie, getHeader, getRequestURL, setCookie, type H3Event } from "h3";
import { isRecord } from "../../utils/offerRouting";

const RETURN_SECONDS = 15 * 60;
const STATE = /^[a-f0-9]{64}$/;
const SESSION_ID = /^[a-f0-9-]{36}$/;

function returnOrigin(event: H3Event) {
  const url = getRequestURL(event);
  const secure = url.protocol === "https:";
  const loopback = ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname);
  if ((!secure && !loopback) || getHeader(event, "origin") !== url.origin) {
    throw createError({ statusCode: 403, statusMessage: "Use the Portal2 origin for wallet verification" });
  }
  return { origin: url.origin, secure };
}

function returnUrl(origin: string, state: string) {
  return `${origin}/wallet-return/${state}`;
}

function cookieName(secure: boolean, state: string) {
  return `${secure ? "__Host-" : ""}portal2-verification-${state}`;
}

function stateFor(binding: string) {
  return createHash("sha256").update(binding).digest("hex");
}

export function prepareWalletReturn(event: H3Event, payload: Record<string, unknown>) {
  const { origin, secure } = returnOrigin(event);
  const sessionId = randomUUID();
  const expiresAt = Date.now() + RETURN_SECONDS * 1000;
  // Verifier2 persists the hash in the return URL. Only this browser receives the preimage.
  const binding = `${sessionId}.${expiresAt}.${randomBytes(32).toString("base64url")}`;
  const state = stateFor(binding);
  const callback = returnUrl(origin, state);
  payload.flow_type = "same_device";
  payload.core_flow = { ...(isRecord(payload.core_flow) ? payload.core_flow : {}), sessionId };
  payload.redirects = {
    success_redirect_uri: callback,
    error_redirect_uri: callback,
  };
  return {
    sessionId,
    setBinding: () => setCookie(event, cookieName(secure, state), binding, {
      path: "/",
      httpOnly: true,
      secure,
      sameSite: "strict",
      maxAge: RETURN_SECONDS,
    }),
  };
}

export function getWalletReturn(event: H3Event, state: string | undefined) {
  if (!state || !STATE.test(state)) return undefined;
  const { origin, secure } = returnOrigin(event);
  const name = cookieName(secure, state);
  const binding = getCookie(event, name);
  if (!binding || binding.length > 100 || stateFor(binding) !== state) return undefined;

  const [sessionId, expiresAt, nonce, extra] = binding.split(".");
  if (
    extra !== undefined || !SESSION_ID.test(sessionId) || !/^\d{13}$/.test(expiresAt ?? "") ||
    Number(expiresAt) <= Date.now() || !/^[\w-]{43}$/.test(nonce ?? "")
  ) return undefined;

  return {
    sessionId,
    callback: returnUrl(origin, state),
    clearBinding: () => setCookie(event, name, "", {
      path: "/",
      httpOnly: true,
      secure,
      sameSite: "strict",
      maxAge: 0,
    }),
  };
}
