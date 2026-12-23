import { createError, defineEventHandler, readBody, setResponseHeader } from "h3";
import {
  credentialConfigurationId,
  enterpriseAuthorizationServerMetadataUrl,
  enterpriseMetadataUrl,
  isRecord,
  joinUrl,
  portalEventsUrl,
  resolveOfferForward,
} from "../../utils/offerRouting";
import { newDeferredApproval } from "../utils/deferredApproval";
import { enterpriseAuthorization } from "../utils/enterpriseSession";
import { forwardJson, httpError, readJsonObject } from "../utils/forwardJson";
import { redactVerifierSecrets } from "../utils/pidMaterials";
import { canIssueCredential } from "../../utils/walletCatalog";
import { fetchIssuerJson } from "../utils/issuerMetadata";

function metadataUrls(forward: ReturnType<typeof resolveOfferForward>, base: string) {
  if (forward.wallet.issuer === "community") {
    return {
      credentialIssuerMetadataUrl: joinUrl(
        base,
        "/.well-known/openid-credential-issuer/openid4vci",
      ),
      authorizationServerMetadataUrl: joinUrl(
        base,
        "/.well-known/oauth-authorization-server/openid4vci",
      ),
    };
  }
  const issuerTarget = forward.issuerTarget!;
  return {
    credentialIssuerMetadataUrl: enterpriseMetadataUrl(issuerTarget),
    authorizationServerMetadataUrl:
      enterpriseAuthorizationServerMetadataUrl(issuerTarget),
  };
}

export default defineEventHandler(async (event) => {
  const payload = await readJsonObject(await readBody(event));
  let forward: ReturnType<typeof resolveOfferForward>;
  try {
    forward = resolveOfferForward(payload);
  } catch (error) {
    httpError(error);
  }

  let authorization: string | undefined;
  if (forward.wallet.issuer === "enterprise") {
    try {
      authorization = await enterpriseAuthorization();
    } catch (error) {
      httpError(error);
    }
  }
  if (forward.wallet.id === "d-you") {
    const id = credentialConfigurationId(payload);
    const metadata = await fetchIssuerJson(enterpriseMetadataUrl(forward.issuerTarget!), authorization);
    const configurations = isRecord(metadata) ? metadata.credential_configurations_supported : undefined;
    if (!isRecord(configurations) || !Object.hasOwn(configurations, id) || !isRecord(configurations[id])) {
      throw createError({ statusCode: 400, statusMessage: "Unknown d-you credential configuration" });
    }
    if (!canIssueCredential(forward.wallet, configurations[id], id)) {
      throw createError({ statusCode: 400, statusMessage: "PID issuance is unavailable for d-you in the German sandbox" });
    }
  }

  const approval = forward.body.deferred === true && forward.body.sessionId === undefined
    ? newDeferredApproval(forward.wallet)
    : undefined;
  if (approval) forward.body.sessionId = approval.offerId;
  const result = await forwardJson(forward.url, forward.body, authorization);
  if (result.status < 200 || result.status >= 300) {
    throw createError({
      statusCode: result.status,
      statusMessage: "Credential offer creation failed",
      data: redactVerifierSecrets(result.body),
    });
  }

  const response = redactVerifierSecrets(result.body);
  if (!response || typeof response !== "object" || Array.isArray(response)) {
    return response;
  }
  const record = response as Record<string, unknown>;
  const sessionId = record.sessionId ?? record.offerId;
  // The upstream proxy target may only resolve inside the container network.
  const browserBase = process.env.NUXT_ISSUER_PROXY_TARGET
    ? "/issuer-api"
    : useRuntimeConfig(event).public.issuerBase;
  const eventsUrl =
    typeof sessionId === "string"
      ? forward.wallet.issuer === "enterprise"
        ? portalEventsUrl(forward.wallet.id, sessionId)
        : joinUrl(
            browserBase,
            `/issuer2/sessions/${encodeURIComponent(sessionId)}/events`,
          )
      : undefined;

  if (approval) setResponseHeader(event, "Cache-Control", "no-store");
  return {
    ...record,
    ...(approval && record.offerId === approval.offerId && { approvalToken: approval.token }),
    eventsUrl,
    ...metadataUrls(forward, browserBase),
  };
});
