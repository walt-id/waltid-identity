import { randomUUID } from "node:crypto";
import { getRequestURL, setCookie, type H3Event } from "h3";

export const returnCookie = "portal2-verification";

export function prepareWalletReturn(event: H3Event, payload: Record<string, unknown>) {
  const state = randomUUID();
  const callback = new URL(`/wallet-return/${state}`, getRequestURL(event));
  payload.flow_type = "same_device";
  payload.redirects = {
    success_redirect_uri: callback.href,
    error_redirect_uri: callback.href,
  };

  // Scope each binding separately so a second tab can start another verification.
  return (sessionId: string) => setCookie(event, returnCookie, sessionId, {
    path: `/api/verification-session/return/${state}`,
    httpOnly: true,
    secure: callback.protocol === "https:",
    sameSite: "strict",
    maxAge: 15 * 60,
  });
}
