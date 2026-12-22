import { isPidConfiguration } from "./dcqlFromIssuerMetadata.ts";
import { isRecord } from "./offerRouting.ts";

const CERTIFICATE_PROFILE_POLICY = "mso_mdoc/certificate_profile";

// Independently published sandbox list-signing certificate from
// https://trustlists-sandbox.eudi-wallet.gov.de/certificate.pem (verified 2026-12-21).
// The PID provider list itself must be current and authenticated by this signer.
const GERMAN_SANDBOX_PID_TRUST_POLICY = {
  policy: "etsi-trust-list",
  trustLists: ["https://trustlists-sandbox.eudi-wallet.gov.de/pid-provider.jwt"],
  expectedEntityType: "PID_PROVIDER",
  expectedServiceType: "http://uri.etsi.org/19602/SvcType/PID/Issuance",
  requireAuthenticated: true,
  validateSignatures: true,
  trustedSourceSignerCertificates: [`-----BEGIN CERTIFICATE-----
MIIEyjCCArSgAwIBAgIIJeTjiEtogGgwCwYJKoZIhvcNAQENMIGBMQswCQYDVQQG
EwJERTETMBEGA1UECgwKU0lHTjggR21iSDEXMBUGA1UECwwOVHJ1c3QgU2Vydmlj
ZXMxITAfBgNVBGEMGE5UUkRFLURFRDI2MDFWLkhSQjI3MTU3MzEhMB8GA1UEAwwY
U0lHTjggVUFUIFFFUyBTRUFMIENBIDAyMB4XDTI2MDkwOTE0MjIxN1oXDTMxMDkw
ODE0MjIxN1owVTELMAkGA1UEBhMCREUxGjAYBgNVBAoMEUNvbW1vbiBDb2RlcyBH
bWJIMQ4wDAYDVQRhDAVOVFJERTEaMBgGA1UEAwwRQ29tbW9uIENvZGVzIEdtYkgw
WTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQ01Nh+9vG+rcTJLfbYeLOJYNbhw05m
DtocOcaRvuyXY+/lO3qnhZVS0EHPTLlI3rjjqlREhUgM/rFvAwepq8Njo4IBPjCC
ATowDgYDVR0PAQH/BAQDAgZAMAkGA1UdEwQCMAAwHQYDVR0OBBYEFDHelckkKde4
CABozuinCZbj3CegMDMGA1UdIAQsMCowHQYLKwYBBAGDxlUBBAAwDjAMBggrBgEF
BQcCARYAMAkGBwQAi+xAAQMwWwYIKwYBBQUHAQEETzBNMCYGCCsGAQUFBzABhhpo
dHRwOi8vb2NzcC1xLnVhdC5zaWduOC5ldTAjBggrBgEFBQcwAoYXaHR0cHM6Ly9z
aWduOC5ldS90cnVzdC8wSwYIKwYBBQUHAQMEPzA9MAgGBgQAjkYBATAIBgYEAI5G
AQQwEgYGBACORgEFMAgwBhYADAJERTATBgYEAI5GAQYwCQYHBACORgEGAjAfBgNV
HSMEGDAWgBTUCi74G1ljfUZsShpFhz20Mqy1/zALBgkqhkiG9w0BAQ0DggIBAJqD
eY2OmObmG0DbGZ7EYRYrRlvXAtm3+UeDgA8i09pU4Scd0AxUFepUH8oRPOsHl3aw
DN+lnXxyouCM07KR/YJZ/QHtjJ/BWlQF0KS9CEmJiACqRi3AOAYT2H7XhsTvavs5
0kn4V+/GsRYEhOzV+nq3djz2f9a7B5KKTXyamhb6VUyLnolNjjxldkPxwj3UJzsX
uRlBnsmBDtNV5fwWICJuf5dADmk1P1/qZypVrPLQILVCnongn0yBDfQWtO0J794M
TNQvrXC0QcORG0lAUeHUKIT4qnD2li+BGcEomUmmrfnu/ozWPwy9nty9ETZ4gmEa
l2UUaw1LvC44gdn++I/8bsG+ma3xPY6LQ2O9UIhEoM5/As9x7JvATgMDldM7Wdf1
NE+2dO6M8HJDFL/VK+azx8+YWf1SV8vP2Xi0SDoxLnNvJBX7ZQDvdavTcgIbTCBK
5C/pnCDoHy/8u2S+dTJmLQibl8LhNPmrNmy7NB8xJTC68Wz1slPCHQ3DBg/3Gjwf
R/yKhxWt6HaWpv5Rp5F4n2E45SEfXCx9DpZW7bqW5OUFKosk3OahEGuNsTy+5Zb7
nsUmeQPHiGN/zAeqKxWAXRr0ubbuaKfmkK1bGh8fQYbzCRjurjK5PlIpp5dJMw6I
qoI6gTbwDPRKKWpmkMxjRpvYIr5GuqgOYn3pHY96
-----END CERTIFICATE-----`],
};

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

/** Default German sandbox trust and the temporary mdoc certificate-profile exception. */
export function applyDyouPidVerificationPolicies(payload: Record<string, unknown>): Record<string, unknown> {
  const core = payload.core_flow;
  if (!isRecord(core) || !isRecord(core.dcql_query)) return payload;
  const queries = core.dcql_query.credentials;
  // Both the issuer trust decision and VP policies must remain scoped to PID-only sessions.
  if (!Array.isArray(queries) || queries.length === 0 ||
      !queries.every((query) => isMdocPid(query) || isSdJwtPid(query))) return payload;

  if (core.policies != null && !isRecord(core.policies)) return payload;
  const policies = { ...core.policies };
  // Preserve explicit credential policy configuration. Verifier2's defaults are signature and status.
  if (policies.vc_policies == null && policies.specific_vc_policies == null) {
    policies.vc_policies = ["signature", GERMAN_SANDBOX_PID_TRUST_POLICY, "credential-status"];
  }

  if (queries.some(isMdocPid)) {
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
  }

  return { ...payload, core_flow: { ...core, policies } };
}
