import { isPidConfiguration } from "./dcqlFromIssuerMetadata.ts";
import { isRecord } from "./offerRouting.ts";

const CERTIFICATE_PROFILE_POLICY = "mso_mdoc/certificate_profile";

// Supplying vp_policies replaces Verifier2's complete default policy list.
// Mirror its defaults here, omitting only the mdoc certificate profile.
const DEFAULT_VP_POLICIES_WITHOUT_CERTIFICATE_PROFILE = {
  mso_mdoc: [
    "mso_mdoc/device-auth",
    "mso_mdoc/device_key_auth",
    "mso_mdoc/transaction-data-hash-check",
    "mso_mdoc/issuer_auth",
    "mso_mdoc/issuer_signed_integrity",
    "mso_mdoc/mso",
  ],
  "dc+sd-jwt": [
    "dc+sd-jwt/audience-check",
    "dc+sd-jwt/kb-jwt_signature",
    "dc+sd-jwt/nonce-check",
    "dc+sd-jwt/sd_hash-check",
    "dc+sd-jwt/kb-jwt_iat-check",
    "dc+sd-jwt/exp-check",
    "dc+sd-jwt/nbf-check",
    "dc+sd-jwt/transaction-data-hash-check",
  ],
  jwt_vc_json: [
    "jwt_vc_json/audience-check",
    "jwt_vc_json/nonce-check",
    "jwt_vc_json/envelope_signature",
    "jwt_vc_json/holder-binding",
    "jwt_vc_json/exp-check",
    "jwt_vc_json/nbf-check",
  ],
};

function isMdocPid(query: unknown): boolean {
  return isRecord(query) && query.format === "mso_mdoc" && isRecord(query.meta) &&
    query.meta.doctype_value === "eu.europa.ec.eudi.pid.1";
}

function isSdJwtPid(query: unknown): boolean {
  return isRecord(query) && query.format === "dc+sd-jwt" && isRecord(query.meta) &&
    Array.isArray(query.meta.vct_values) && query.meta.vct_values.length > 0 &&
    query.meta.vct_values.every((vct) => typeof vct === "string" && isPidConfiguration({ format: "dc+sd-jwt", vct }));
}

function withoutCertificateProfile(policies: unknown[]): unknown[] {
  return policies.filter((policy) => policy !== CERTIFICATE_PROFILE_POLICY &&
    !(isRecord(policy) && policy.policy === CERTIFICATE_PROFILE_POLICY));
}

/** Temporary interoperability exception for PID-only d-you requests with an mdoc query. */
export function applyDyouPidCertificatePolicy(payload: Record<string, unknown>): Record<string, unknown> {
  const core = payload.core_flow;
  if (!isRecord(core) || !isRecord(core.dcql_query)) return payload;
  const queries = core.dcql_query.credentials;
  // The VP policy applies to all mdocs in a session. Keep the profile enabled
  // when any non-PID credential is also requested.
  if (!Array.isArray(queries) || !queries.some(isMdocPid) ||
      !queries.every((query) => isMdocPid(query) || isSdJwtPid(query))) return payload;

  if (core.policies != null && !isRecord(core.policies)) return payload;
  const policies = { ...core.policies };
  const vp = policies.vp_policies;
  if (vp == null) {
    policies.vp_policies = DEFAULT_VP_POLICIES_WITHOUT_CERTIFICATE_PROFILE;
  } else if (Array.isArray(vp)) {
    policies.vp_policies = withoutCertificateProfile(vp);
  } else if (isRecord(vp)) {
    policies.vp_policies = Object.fromEntries(Object.entries(vp).map(([format, list]) =>
      [format, Array.isArray(list) ? withoutCertificateProfile(list) : list],
    ));
  } else {
    return payload;
  }

  return { ...payload, core_flow: { ...core, policies } };
}
