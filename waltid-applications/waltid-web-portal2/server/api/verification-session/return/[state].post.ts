import { createError, defineEventHandler, getHeader, getRouterParam, setHeader } from "h3";
import { resolveVerifierForwardTarget } from "../../../utils/pidMaterials";
import { getWalletReturn } from "../../../utils/verificationReturn";

function rejectReturn(statusCode: number, statusMessage: string): never {
  console.warn("[wallet-return] Rejected verification return:", statusMessage);
  throw createError({ statusCode, statusMessage });
}

export default defineEventHandler(async (event) => {
  setHeader(event, "Cache-Control", "no-store");
  setHeader(event, "X-Content-Type-Options", "nosniff");
  const binding = getWalletReturn(event, getRouterParam(event, "state"));
  if (!binding) {
    rejectReturn(400, "This verification return is missing or expired");
  }

  const code = getHeader(event, "x-response-code");
  if (code !== undefined && !/^[\w-]{1,128}$/.test(code)) {
    rejectReturn(400, "Invalid verification response code");
  }

  const response = await fetch(
    `${resolveVerifierForwardTarget()}/verification-session/${binding.sessionId}/info`,
    {
      headers: code ? { "X-Response-Code": code } : {},
      redirect: "error",
    },
  );
  if (!response.ok) {
    rejectReturn(response.status, "Verifier could not confirm this return");
  }
  const info = await response.json();
  if (
    info?.id !== binding.sessionId ||
    info.setup?.flow_type !== "same_device" ||
    info.setup.redirects?.success_redirect_uri !== binding.callback ||
    (info.status === "SUCCESSFUL" && !code)
  ) {
    rejectReturn(400, "Invalid verification return");
  }

  if (info.status === "SUCCESSFUL" || info.status === "EXPIRED") binding.clearBinding();

  return {
    status: info.status,
    credentials: info.status === "SUCCESSFUL" ? info.presented_credentials : undefined,
  };
});
