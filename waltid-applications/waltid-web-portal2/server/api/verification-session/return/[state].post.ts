import {
  createError, defineEventHandler, getCookie, getHeader, getRouterParam, setHeader,
} from "h3";
import { resolveVerifierForwardTarget } from "../../../utils/pidMaterials";
import { returnCookie } from "../../../utils/verificationReturn";

export default defineEventHandler(async (event) => {
  setHeader(event, "Cache-Control", "no-store");
  const state = getRouterParam(event, "state");
  const sessionId = getCookie(event, returnCookie);
  if (!sessionId || !/^[\da-f-]{36}$/.test(state ?? "") || sessionId === "." || sessionId === "..") {
    throw createError({ statusCode: 400, statusMessage: "Open the return link in the browser that started verification" });
  }

  const code = getHeader(event, "x-response-code");
  const response = await fetch(
    `${resolveVerifierForwardTarget()}/verification-session/${encodeURIComponent(sessionId)}/info`,
    {
      headers: code ? { "X-Response-Code": code } : {},
      redirect: "error",
    },
  );
  if (!response.ok) {
    throw createError({ statusCode: response.status, statusMessage: "Verifier could not confirm this return" });
  }
  const info = await response.json();
  if (info.id !== sessionId || info.setup?.flow_type !== "same_device" ||
      (info.status === "SUCCESSFUL" && !code)) {
    throw createError({ statusCode: 400, statusMessage: "Invalid verification return" });
  }

  return {
    status: info.status,
    credentials: info.status === "SUCCESSFUL" ? info.presented_credentials : undefined,
  };
});
