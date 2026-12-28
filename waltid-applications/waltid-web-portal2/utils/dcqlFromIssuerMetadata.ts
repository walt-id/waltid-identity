const PID_DOCTYPE = "eu.europa.ec.eudi.pid.1";
const PID_VCT = "urn:eudi:pid:1";
const GERMAN_PID_VCT = "urn:eudi:pid:de:1";
const LEGACY_DEMO_PID_VCT = "https://issuer2.demo.walt.id/openid4vci/urn:eudi:pid:1";
export const PID_CONFIGURATION_IDS = [PID_DOCTYPE, PID_VCT] as const;

export type DcqlClaimPath = Array<string | number | null>;

interface IssuerCredentialClaim {
  path?: DcqlClaimPath;
  display?: Array<{ name?: string; locale?: string }>;
}

export interface IssuerMetadataForDcql {
  format?: string;
  doctype?: string;
  vct?: string;
  credential_definition?: {
    type?: string[];
    [key: string]: unknown;
  };
  credential_metadata?: {
    claims?: IssuerCredentialClaim[];
  };
}

export interface MetadataClaimOption {
  id: string;
  label: string;
  path: DcqlClaimPath;
}

export interface DcqlCredentialQuery {
  id: string;
  format: string;
  meta: Record<string, unknown>;
  claims: Array<{ path: DcqlClaimPath }>;
}

/** OpenID4VP §6.1: credential query ids are alphanumeric, `_`, or `-`. */
const DCQL_IDENTIFIER = /^[A-Za-z0-9_-]+$/;

function claimId(path: DcqlClaimPath): string {
  return path.every((segment) => typeof segment === "string")
    ? path.join(".")
    : JSON.stringify(path);
}

export function dcqlCredentialQueryId(configurationId: string): string {
  const sanitized = configurationId
    .replace(/[^A-Za-z0-9_-]+/g, "-")
    .replace(/^-+|-+$/g, "");
  return DCQL_IDENTIFIER.test(sanitized) ? sanitized : "credential";
}

function claimLabel(claim: IssuerCredentialClaim, path: DcqlClaimPath): string {
  const named = claim.display?.find((entry) => entry.name?.trim())?.name?.trim();
  if (named) return named;
  const last = path[path.length - 1];
  return typeof last === "string" ? last.replaceAll("_", " ") : claimId(path);
}

export function isPidConfiguration(
  configuration?: IssuerMetadataForDcql,
  configurationId?: string,
): boolean {
  if (configuration?.format === "dc+sd-jwt" || configuration?.vct !== undefined) {
    return configuration.vct === PID_VCT || configuration.vct === GERMAN_PID_VCT ||
      configuration.vct === LEGACY_DEMO_PID_VCT;
  }
  return configuration?.doctype === PID_DOCTYPE || PID_CONFIGURATION_IDS.some((id) => id === configurationId);
}

export function isMdocConfiguration(
  configuration?: IssuerMetadataForDcql,
): boolean {
  return configuration?.format === "mso_mdoc";
}

/** mdoc PID claims. SD-JWT PID uses the rulebook names below. */
export const DEFAULT_PID_CLAIM_NAMES = new Set([
  "family_name",
  "given_name",
  "birth_date",
]);

/** PID rulebook section 4.1 claim names for `urn:eudi:pid:1`. */
export const SD_JWT_PID_DEFAULT_CLAIM_NAMES = new Set([
  "family_name",
  "given_name",
  "birthdate",
]);

const SD_JWT_PID_CLAIM_PATHS: Record<string, string[]> = {
  birth_date: ["birthdate"],
  birthdate: ["birthdate"],
  resident_address: ["address", "formatted"],
  resident_country: ["address", "country"],
  resident_state: ["address", "region"],
  resident_city: ["address", "locality"],
  resident_postal_code: ["address", "postal_code"],
  resident_street: ["address", "street_address"],
  resident_house_number: ["address", "house_number"],
  family_name_birth: ["birth_family_name"],
  given_name_birth: ["birth_given_name"],
  birth_family_name: ["birth_family_name"],
  birth_given_name: ["birth_given_name"],
  email_address: ["email"],
  email: ["email"],
  mobile_phone_number: ["phone_number"],
  phone_number: ["phone_number"],
  portrait: ["picture"],
  picture: ["picture"],
  expiry_date: ["date_of_expiry"],
  date_of_expiry: ["date_of_expiry"],
  issuance_date: ["date_of_issuance"],
  date_of_issuance: ["date_of_issuance"],
};

/** Map a PID claim path onto the SD-JWT rulebook name. mdoc paths stay unchanged. */
export function sdJwtPidClaimPath(path: DcqlClaimPath): DcqlClaimPath {
  const first = path[0];
  if (first === "birth_place") return ["place_of_birth", ...path.slice(1)];
  if (first === "nationality" || first === "nationalities") {
    return ["nationalities", ...(path.length === 1 ? [null] : path.slice(1))];
  }
  if (path.length === 1 && typeof first === "string" && Object.hasOwn(SD_JWT_PID_CLAIM_PATHS, first)) {
    const mapped = SD_JWT_PID_CLAIM_PATHS[first];
    if (mapped) return mapped;
  }
  return path;
}

// Issuer metadata advertises these claims, but the bundled isoMdl profile omits them.
const MDL_MANUAL_CLAIM_IDS = new Set([
  "org.iso.18013.5.1.age_in_years",
  "org.iso.18013.5.1.signature_usual_mark",
  "org.iso.18013.5.1.biometric_template_face",
  "org.iso.18013.5.1.biometric_template_finger",
  "org.iso.18013.5.1.biometric_template_signature_sign",
  "org.iso.18013.5.1.biometric_template_iris",
]);

export function defaultSelectedClaimIds(
  configuration?: IssuerMetadataForDcql,
  configurationId?: string,
): string[] {
  const claims = claimsFromIssuerMetadata(configuration);
  if (configuration?.doctype === "org.iso.18013.5.1.mDL") {
    return claims
      .filter((claim) => !MDL_MANUAL_CLAIM_IDS.has(claim.id))
      .map((claim) => claim.id);
  }
  if (!isPidConfiguration(configuration, configurationId)) {
    return claims.map((claim) => claim.id);
  }

  const sdJwtPid = configuration?.format === "dc+sd-jwt";
  const defaults = claims.filter((claim) => {
    const path = sdJwtPid ? sdJwtPidClaimPath(claim.path) : claim.path;
    const name = path[path.length - 1];
    const names = sdJwtPid ? SD_JWT_PID_DEFAULT_CLAIM_NAMES : DEFAULT_PID_CLAIM_NAMES;
    return typeof name === "string" && names.has(name);
  });
  return defaults.length > 0
    ? defaults.map((claim) => claim.id)
    : claims.map((claim) => claim.id);
}

export function claimsFromIssuerMetadata(
  configuration?: IssuerMetadataForDcql,
): MetadataClaimOption[] {
  const claims = configuration?.credential_metadata?.claims ?? [];
  const sdJwtPid = configuration?.format === "dc+sd-jwt" && isPidConfiguration(configuration);
  const options: MetadataClaimOption[] = [];
  for (const claim of claims) {
    const path = claim.path;
    if (!Array.isArray(path) || typeof path[0] !== "string" || !path.every((segment) =>
      (typeof segment === "string" && segment.length > 0) ||
      segment === null ||
      (typeof segment === "number" && Number.isSafeInteger(segment) && segment >= 0),
    )) continue;
    if (configuration?.format === "mso_mdoc" &&
      (path.length !== 2 || path.some((segment) => typeof segment !== "string"))) continue;

    const queryPath = sdJwtPid ? sdJwtPidClaimPath(path) : path;
    const allNationalities = sdJwtPid && queryPath.length === 2 &&
      queryPath[0] === "nationalities" && queryPath[1] === null;
    options.push({
      id: claimId(path),
      label: allNationalities ? "All nationalities" : claimLabel(claim, path),
      path,
    });
  }
  return options;
}

export function dcqlMetaFromIssuerMetadata(
  configuration: IssuerMetadataForDcql,
): Record<string, unknown> {
  const format = configuration.format;
  if (format === "mso_mdoc") {
    if (!configuration.doctype) {
      throw new Error("mdoc credential metadata is missing doctype");
    }
    return { doctype_value: configuration.doctype };
  }
  if (format === "dc+sd-jwt") {
    if (!configuration.vct) {
      throw new Error("SD-JWT credential metadata is missing vct");
    }
    return { vct_values: [configuration.vct] };
  }
  if (format === "jwt_vc_json") {
    const type = configuration.credential_definition?.type;
    if (!Array.isArray(type) || type.length === 0) {
      throw new Error("JWT credential metadata is missing credential_definition.type");
    }
    return { type_values: [type] };
  }
  throw new Error(`Unsupported credential format: ${format ?? "unknown"}`);
}

export function dcqlFromIssuerMetadata(
  configurationId: string,
  configuration: IssuerMetadataForDcql,
  selectedClaims: MetadataClaimOption[],
): DcqlCredentialQuery {
  if (!configuration.format) {
    throw new Error("credential metadata is missing format");
  }
  if (selectedClaims.length === 0) {
    throw new Error("at least one claim must be selected");
  }
  const sdJwtPid =
    configuration.format === "dc+sd-jwt" &&
    isPidConfiguration(configuration, configurationId);
  return {
    id: dcqlCredentialQueryId(configurationId),
    format: configuration.format,
    meta: dcqlMetaFromIssuerMetadata(configuration),
    claims: selectedClaims.map((claim) => ({
      path: sdJwtPid ? sdJwtPidClaimPath(claim.path) : claim.path,
    })),
  };
}

export function annexCRequestedElements(
  configuration: IssuerMetadataForDcql,
  selectedClaims: MetadataClaimOption[],
): Record<string, Record<string, string[]>> {
  const doctype =
    typeof configuration.doctype === "string" && configuration.doctype.length > 0
      ? configuration.doctype
      : "org.iso.18013.5.1.mDL";

  const namespaceToElements: Record<string, string[]> = {};
  for (const claim of selectedClaims) {
    const [namespace, elementId] = claim.path;
    if (typeof namespace !== "string" || typeof elementId !== "string") continue;
    const elements = namespaceToElements[namespace] ?? [];
    if (!elements.includes(elementId)) elements.push(elementId);
    namespaceToElements[namespace] = elements;
  }

  return { [doctype]: namespaceToElements };
}
