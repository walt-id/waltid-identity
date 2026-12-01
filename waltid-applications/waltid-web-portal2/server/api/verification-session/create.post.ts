import { parsePaymentJson } from "~/utils/ts12Payment";
import { createError, defineEventHandler, readRawBody } from "h3";
import { isRecord } from "../../../utils/offerRouting";
import { prepareWalletReturn } from "../../utils/verificationReturn";
import { applyVerificationPolicy, walletForVerification } from "../../../utils/verificationRouting";
import { forwardJson, httpError, readJsonObject } from "../../utils/forwardJson";
import {
  injectPidMaterial,
  loadPidMaterial,
  redactVerifierSecrets,
  resolveVerifierForwardTarget,
} from "../../utils/pidMaterials";

export default defineEventHandler(async (event) => {
  let input: unknown;
  try { input = parsePaymentJson((await readRawBody(event)) ?? "{}"); }
  catch { throw createError({ statusCode: 400, statusMessage: "Request body must be valid JSON" }); }
  const payload = await readJsonObject(input);
  let wallet;
  let prepared;
  try {
    wallet = walletForVerification(payload);
    prepared = applyVerificationPolicy(payload, wallet);
  } catch (error) {
    httpError(error);
  }

  const portalSameDevice = prepared.portalSameDevice === true;
  delete prepared.portalSameDevice;
  const bindReturn = portalSameDevice && wallet.materialId &&
    (prepared.flow_type === "cross_device" || prepared.flow_type === "same_device")
    ? prepareWalletReturn(event, prepared)
    : undefined;
  const forwarded = wallet.materialId
    ? injectPidMaterial(prepared, loadPidMaterial(wallet.materialId))
    : prepared;

  const target = `${resolveVerifierForwardTarget()}/verification-session/create`;
  const result = await forwardJson(target, forwarded);
  if (result.status < 200 || result.status >= 300) {
    throw createError({
      statusCode: result.status,
      statusMessage: "Verifier create failed",
      data: redactVerifierSecrets(result.body),
    });
  }
  if (bindReturn) {
    const id = isRecord(result.body) && (result.body.sessionId ?? result.body.id);
    if (typeof id !== "string" || !id) {
      throw createError({ statusCode: 502, statusMessage: "Verifier did not return a session ID" });
    }
    bindReturn(id);
  }
  return redactVerifierSecrets(result.body);
});
