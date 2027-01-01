import { computed, ref, watch, type Ref } from "vue";
import { useIssuerMetadata } from "./useIssuerMetadata.ts";
import type { useIssuerSession } from "./useIssuerSession.ts";
import type { useProfiles } from "./useProfiles.ts";
import { useSwaggerExamples, type SwaggerExample } from "./useSwaggerExamples.ts";
import { canIssueCredential, type WalletDefinition } from "../utils/walletCatalog.ts";
import { isRecord } from "../utils/offerRouting.ts";
import { buildCardsFromConfigurations } from "../utils/profileCards.ts";

function useOfferCatalog(
  wallet: WalletDefinition,
  issuerBase: string,
  community: ReturnType<typeof useProfiles>,
) {
  if (wallet.issuer === "community") {
    const swagger = useSwaggerExamples(issuerBase, "/issuer2/credential-offers");
    return {
      profiles: community.profiles,
      loading: community.loading,
      error: community.error,
      detail: (id: string) => community.details.value[id],
      detailLoading: community.detailLoading,
      detailError: community.detailError,
      loadDetail: community.loadDetail,
      options: swagger,
      load: () => Promise.all([community.load(), swagger.load()]),
    };
  }

  const issuer = useIssuerMetadata(issuerBase);
  const load = () => issuer.load(wallet.id);
  const profiles = computed(() => buildCardsFromConfigurations(issuer.configurations.value)
    .filter(({ configuration, profileId }) =>
      isRecord(configuration) && canIssueCredential(wallet, configuration, profileId),
    ));
  const canDefer = computed(() =>
    wallet.deferredIssuance && !!issuer.metadata.value?.deferred_credential_endpoint,
  );
  const examples = computed<SwaggerExample[]>(() => {
    if (!profiles.value.length) return [];
    const offers = [
      { title: "Pre-authorized", payload: { authMethod: "PRE_AUTHORIZED", valueMode: "BY_REFERENCE", expiresInSeconds: 300 } },
      { title: "Authorized", payload: { authMethod: "AUTHORIZED", valueMode: "BY_REFERENCE", issuerStateMode: "INCLUDE" } },
    ];
    if (!canDefer.value) return offers;
    return [...offers, ...offers.map(({ title, payload }) => ({
      title: `${title} (deferred)`, payload: { ...payload, deferred: true },
    }))];
  });

  function validateOffer(payload: Record<string, unknown>, selected: string) {
    if (!selected || !profiles.value.some(p => p.profileId === selected) ||
        (payload.credentialConfigurationId ?? payload.profileId) !== selected ||
        (payload.profileId !== undefined && payload.profileId !== selected)) {
      return "Select a credential type and use its profile ID in the payload.";
    }
    if (payload.authMethod !== "PRE_AUTHORIZED" && payload.authMethod !== "AUTHORIZED") {
      return "Set authMethod to PRE_AUTHORIZED or AUTHORIZED.";
    }
    if (payload.deferred === true && !canDefer.value) {
      return "Deferred issuance is unavailable for this wallet and issuer.";
    }
    const overrides = payload.runtimeOverrides;
    if (isRecord(overrides) && ("issuerKey" in overrides || "issuerKeyId" in overrides || "x5Chain" in overrides)) {
      return "Remove signing overrides to use the issuer’s configured key and certificate.";
    }
    return null;
  }

  return {
    profiles,
    loading: issuer.loading,
    error: issuer.error,
    detail: issuer.configurationFor,
    detailLoading: issuer.loading,
    detailError: issuer.error,
    options: { examples, loading: issuer.loading, error: issuer.error, load },
    validateOffer,
    load,
  };
}

/** Each keyed editor owns its watchers and issuer metadata, including pending requests. */
export function useAdvancedIssuer(
  wallet: WalletDefinition,
  issuerBase: string,
  community: ReturnType<typeof useProfiles>,
  json: Ref<string>,
  selectedIndex: Ref<number>,
) {
  const catalog = useOfferCatalog(wallet, issuerBase, community);
  const { profiles, loading, options } = catalog;
  const selectedProfile = ref("");
  const enterprise = wallet.issuer === "enterprise";
  const useDcApi = ref(false);

  function readPayload() {
    const payload: unknown = JSON.parse(json.value);
    if (!isRecord(payload)) throw new Error("Request body must be a JSON object.");
    return payload;
  }

  const payloadError = computed(() => {
    if (!json.value.trim()) return "Enter a credential offer.";
    try {
      const payload = readPayload();
      return catalog.validateOffer?.(payload, selectedProfile.value) ?? null;
    } catch {
      return "Request body must be a JSON object.";
    }
  });

  function mapExamplePayload(payload: unknown): unknown {
    if (!selectedProfile.value || !isRecord(payload)) return payload;
    const next = { ...payload, profileId: selectedProfile.value };
    if (enterprise && "credentialConfigurationId" in next) {
      next.credentialConfigurationId = selectedProfile.value;
    }
    return next;
  }

  function selectProfile(id: string) {
    selectedProfile.value = id;
    void catalog.loadDetail?.(id);
    try {
      json.value = JSON.stringify(mapExamplePayload(readPayload()), null, 2);
    } catch {
      // Preserve incomplete edits until the user finishes the JSON.
    }
  }

  watch([profiles, loading, options.examples, options.loading], () => {
    if (loading.value || options.loading.value) return;
    const list = profiles.value;
    if (list.some(p => p.profileId === selectedProfile.value)) return;
    const example = options.examples.value[selectedIndex.value] ?? options.examples.value[0];
    let payload = example?.payload;
    if (json.value.trim()) {
      try { payload = readPayload(); } catch { payload = null; }
    }
    const id = isRecord(payload)
      ? (enterprise ? payload.credentialConfigurationId ?? payload.profileId : payload.profileId)
      : null;
    const profile = list.find(p => p.profileId === id) ?? list[0];
    selectedProfile.value = profile?.profileId ?? "";
    if (profile) void catalog.loadDetail?.(profile.profileId);
    if (!json.value.trim() && example) {
      json.value = JSON.stringify(mapExamplePayload(example.payload), null, 2);
    }
  });

  function sendOffer(
    session: Pick<ReturnType<typeof useIssuerSession>, "createOffer" | "createDcApiOffer">,
    payload: Record<string, unknown>,
    mediationRequired: boolean,
  ) {
    return wallet.dcApi.issuance && useDcApi.value
      ? session.createDcApiOffer(payload, mediationRequired)
      : session.createOffer(payload);
  }

  return { catalog, selectedProfile, selectProfile, mapExamplePayload, readPayload, payloadError, useDcApi, sendOffer };
}
