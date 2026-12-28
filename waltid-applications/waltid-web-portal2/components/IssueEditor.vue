<script setup lang="ts">
import type { useSwaggerExamples } from "~/composables/useSwaggerExamples";
import type { useIssuerSession } from "~/composables/useIssuerSession";
import type { useProfiles } from "~/composables/useProfiles";
import { canIssueCredential } from "~/utils/walletCatalog";
import {
  DC_API_ISSUANCE_DOCS_URL,
  getDcApiIssuanceSupport,
} from "~/utils/dcApiIssuance";

const props = defineProps<{
  swagger: ReturnType<typeof useSwaggerExamples>;
  session: ReturnType<typeof useIssuerSession>;
  profiles: ReturnType<typeof useProfiles>;
}>();

const json = defineModel<string>("json", { required: true });
const selectedIndex = defineModel<number>("selectedIndex", { default: 0 });

const keyJson = ref("");
const x5ChainValues = ref([""]);
const optionsError = ref<string | null>(null);
const useDcApi = ref(false);
const dcApiMediationRequired = ref(false);
const dcApiSupport = ref(getDcApiIssuanceSupport());

onMounted(() => {
  dcApiSupport.value = getDcApiIssuanceSupport();
});

watch(useDcApi, (enabled) => {
  if (enabled) dcApiSupport.value = getDcApiIssuanceSupport();
});

// The profile selected in the dropdown. This overrides the (hardcoded) profileId
// that ships in the Swagger example payload.
const selectedProfile = ref("");
const { wallet } = useSelectedWallet();
const issuerMetadata = useIssuerMetadata(useRuntimeConfig().public.issuerBase as string);
const isDyou = computed(() => wallet.value.id === "d-you");
const availableProfiles = computed(() => isDyou.value
  ? Object.entries(issuerMetadata.configurations.value)
    .filter(([id, configuration]) => canIssueCredential(wallet.value, configuration, id))
    .map(([id, configuration]) => ({
      profileId: id,
      name: configuration.credential_metadata?.display?.[0]?.name,
    }))
  : props.profiles.profiles.value,
);
const profilesLoading = computed(() => isDyou.value ? issuerMetadata.loading.value : props.profiles.loading.value);
const profilesError = computed(() => isDyou.value ? issuerMetadata.error.value : props.profiles.error.value);

watch(isDyou, (dyou) => {
  selectedProfile.value = "";
  if (dyou) void issuerMetadata.load("d-you");
}, { immediate: true });

const canSubmit = computed(() => {
  if (!json.value.trim()) return false;
  try {
    const payload = readPayload();
    if (isDyou.value) {
      const id = payload.credentialConfigurationId ?? payload.profileId;
      return !profilesLoading.value && !profilesError.value &&
        availableProfiles.value.some((profile) => profile.profileId === id);
    }
    return true;
  } catch {
    return false;
  }
});
const submitDisabled = computed(
  () =>
    !canSubmit.value ||
    !!optionsError.value ||
    props.session.loading.value ||
    (useDcApi.value && !dcApiSupport.value.supported),
);

function readPayload(): Record<string, unknown> {
  const parsed = JSON.parse(json.value || "{}");
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error("Request body must be a JSON object.");
  }
  return parsed as Record<string, unknown>;
}

function readProfileId(raw: string): string | null {
  try {
    const obj = JSON.parse(raw || "{}");
    const id = isDyou.value ? obj?.credentialConfigurationId ?? obj?.profileId : obj?.profileId;
    return typeof id === "string" ? id : null;
  } catch {
    return null;
  }
}

// Force the payload's profileId to match the dropdown selection.
function applyOverride() {
  if (!selectedProfile.value) return;
  try {
    const obj = JSON.parse(json.value || "{}") as Record<string, unknown>;
    obj.profileId = selectedProfile.value;
    if (isDyou.value && obj.credentialConfigurationId !== undefined) {
      obj.credentialConfigurationId = selectedProfile.value;
    }
    json.value = JSON.stringify(obj, null, 2);
  } catch {
    // payload not valid JSON — leave it untouched
  }
}

/** Keep the user's Credential Type when swapping swagger offer examples. */
function mapExamplePayload(payload: unknown): unknown {
  const obj = JSON.parse(JSON.stringify(payload)) as Record<string, unknown>;
  if (selectedProfile.value) {
    obj.profileId = selectedProfile.value;
    if (isDyou.value && obj.credentialConfigurationId !== undefined) {
      obj.credentialConfigurationId = selectedProfile.value;
    }
  }
  return obj;
}

// Initialise the dropdown once profiles + payload are available: prefer the
// profileId already present in the example, otherwise the first profile.
// Never re-sync from payload after the user (or init) has chosen a profile.
watch(
  [availableProfiles, profilesLoading, json],
  () => {
    const list = availableProfiles.value;
    if (profilesLoading.value || list.length === 0 ||
        list.some((profile) => profile.profileId === selectedProfile.value)) return;
    const fromPayload = readProfileId(json.value);
    const matchesPayload =
      !!fromPayload && list.some((p) => p.profileId === fromPayload);
    selectedProfile.value = matchesPayload ? fromPayload! : list[0]!.profileId;
    if (!matchesPayload) applyOverride();
    if (!isDyou.value) props.profiles.loadDetail(selectedProfile.value);
  },
  { immediate: true },
);

function onProfileChange(e: Event) {
  selectedProfile.value = (e.target as HTMLSelectElement).value;
  applyOverride();
  if (!isDyou.value) props.profiles.loadDetail(selectedProfile.value);
}

const selectedProfileDetail = computed(() => isDyou.value
  ? issuerMetadata.configurationFor(selectedProfile.value)
  : props.profiles.details.value[selectedProfile.value],
);

const showCredentialDataOverrideWarning = computed(() => {
  const example = props.swagger.examples.value[selectedIndex.value];
  if (!example) return false;
  const title = example.title.toLowerCase();
  return (
    title.includes("override") &&
    (title.includes("credentialdata") || title.includes("selective disclosure"))
  );
});

const credentialDataOverrideWarning = computed(() =>
  showCredentialDataOverrideWarning.value
    ? "The override structure may not match your selected profile. Make sure you update the runtimeOverrides object in the request below accordingly."
    : null,
);

function addX5ChainInput() {
  x5ChainValues.value.push("");
}

function removeX5ChainInput(index: number) {
  x5ChainValues.value.splice(index, 1);
  if (x5ChainValues.value.length === 0) x5ChainValues.value.push("");
}

function applySecurityOverridesToJson() {
  optionsError.value = null;

  let payload: Record<string, unknown>;
  try {
    payload = readPayload();
  } catch (e) {
    optionsError.value =
      e instanceof Error ? e.message : "Request body must be valid JSON.";
    return null;
  }

  const runtimeOverrides = (
    payload.runtimeOverrides &&
    typeof payload.runtimeOverrides === "object" &&
    !Array.isArray(payload.runtimeOverrides)
      ? payload.runtimeOverrides
      : {}
  ) as Record<string, unknown>;

  if (keyJson.value.trim()) {
    try {
      runtimeOverrides.issuerKey = parseJwkKey(keyJson.value);
    } catch (e) {
      optionsError.value =
        e instanceof Error ? e.message : "Key must be valid JSON.";
      return null;
    }
  } else {
    delete runtimeOverrides.issuerKey;
  }

  try {
    const x5Chain = parseIssuerPemCertificates(x5ChainValues.value);
    if (x5Chain.length > 0) {
      runtimeOverrides.x5Chain = x5Chain;
    } else {
      delete runtimeOverrides.x5Chain;
    }
  } catch (e) {
    optionsError.value =
      e instanceof Error ? e.message : "Invalid issuer certificate.";
    return null;
  }

  if (Object.keys(runtimeOverrides).length > 0) {
    payload.runtimeOverrides = runtimeOverrides;
  } else {
    delete payload.runtimeOverrides;
  }

  json.value = JSON.stringify(payload, null, 2);
  return payload;
}

watch(
  [keyJson, x5ChainValues],
  () => {
    applySecurityOverridesToJson();
  },
  { deep: true },
);

watch(selectedIndex, () =>
  nextTick(() => {
    // JsonEditor already stamped selectedProfile via mapExamplePayload.
    applySecurityOverridesToJson();
  }),
);

async function submit() {
  if (!canSubmit.value) return;
  const payload = applySecurityOverridesToJson();
  if (!payload) return;

  if (useDcApi.value) {
    await props.session.createDcApiOffer(payload, dcApiMediationRequired.value);
  } else {
    await props.session.createOffer(payload);
  }
}
</script>

<template>
  <div class="grid gap-4">
    <div class="grid gap-3">
      <div>
        <label class="form-label">Credential Type</label>
        <select
          v-if="availableProfiles.length > 0 && !profilesLoading"
          :value="selectedProfile"
          class="form-select"
          @change="onProfileChange"
        >
          <option
            v-for="p in availableProfiles"
            :key="p.profileId"
            :value="p.profileId"
          >
            {{ p.name ? `${p.name} (${p.profileId})` : p.profileId }}
          </option>
        </select>
        <div
          v-else-if="profilesLoading"
          class="form-select text-[--color-text-muted]"
        >
          Loading…
        </div>
        <div
          v-else-if="profilesError"
          class="form-select text-red-500 text-xs"
        >
          {{ profilesError }}
        </div>
        <div v-else class="form-select text-[--color-text-muted]">
          No profiles
        </div>
        <p class="text-xs text-[--color-text-muted] mt-1">
          Overrides the <code>profileId</code> in the payload below.
        </p>
      </div>

      <JsonViewer
        label="Credential Definition"
        :value="selectedProfileDetail"
        :loading="isDyou ? profilesLoading : profiles.detailLoading.value"
        :error="isDyou ? profilesError : profiles.detailError.value"
      />
    </div>

    <JsonEditor
      v-model="json"
      v-model:selected-index="selectedIndex"
      options-label="Credential Offer Options"
      :examples="swagger.examples.value"
      :loading="swagger.loading.value"
      :error="swagger.error.value"
      :warning="credentialDataOverrideWarning"
      :map-example-payload="mapExamplePayload"
      @reload="swagger.load()"
    />

    <details class="group rounded-xl border border-[--color-border] bg-white">
      <summary class="cursor-pointer list-none p-4">
        <div class="flex items-center justify-between gap-4">
          <div>
            <span class="text-base font-semibold"
              >Offer security overrides</span
            >
            <span class="block text-sm text-[--color-text-muted] mt-1">
              These controls override
              <code>runtimeOverrides.issuerKey</code> and
              <code>runtimeOverrides.x5Chain</code> before creating the offer.
            </span>
          </div>
          <div
            class="inline-flex items-center gap-2 text-sm font-medium text-[--color-text-muted]"
          >
            <span class="group-open:hidden">Expand</span>
            <span class="hidden group-open:inline">Collapse</span>
            <svg
              class="h-4 w-4 transition-transform group-open:rotate-180"
              viewBox="0 0 20 20"
              fill="currentColor"
            >
              <path
                fill-rule="evenodd"
                d="M5.23 7.21a.75.75 0 011.06.02L10 11.17l3.71-3.94a.75.75 0 111.08 1.04l-4.25 4.5a.75.75 0 01-1.08 0l-4.25-4.5a.75.75 0 01.02-1.06z"
                clip-rule="evenodd"
              />
            </svg>
          </div>
        </div>
      </summary>

      <div class="grid gap-4 px-4 pb-4">
        <div>
          <label class="form-label">Issuer key (JWK JSON)</label>
          <textarea
            v-model="keyJson"
            class="form-textarea min-h-[180px]"
            spellcheck="false"
            placeholder='{"type":"jwk","jwk":{"kty":"EC","crv":"P-256","x":"...","y":"...","d":"..."}}'
          />
        </div>

        <div class="grid gap-2">
          <label class="form-label">x5Chain certificates (PEM)</label>
          <div
            v-for="(_, index) in x5ChainValues"
            :key="index"
            class="grid gap-2"
          >
            <textarea
              v-model="x5ChainValues[index]"
              class="form-textarea min-h-[120px]"
              spellcheck="false"
              :placeholder="`-----BEGIN CERTIFICATE-----\nCertificate ${index + 1}\n-----END CERTIFICATE-----`"
            />
            <button
              type="button"
              class="btn btn-secondary justify-self-start"
              :disabled="x5ChainValues.length === 1 && !x5ChainValues[0]"
              @click="removeX5ChainInput(index)"
            >
              Remove certificate
            </button>
          </div>
          <button
            type="button"
            class="btn btn-secondary justify-self-start"
            @click="addX5ChainInput"
          >
            Add certificate
          </button>
        </div>

        <p v-if="optionsError" class="text-sm text-red-600">
          {{ optionsError }}
        </p>
      </div>
    </details>

    <div
      class="rounded-lg border border-blue-200 bg-blue-50 p-3 text-sm text-blue-900"
    >
      <label class="inline-flex items-center gap-2 font-medium">
        <input v-model="useDcApi" type="checkbox" />
        Deliver via Digital Credentials API
      </label>
      <p class="mt-1 text-xs text-blue-800">
        Creates a by-value OpenID4VCI offer, embeds issuer/AS metadata, and calls
        <code>navigator.credentials.create</code> with protocol
        <code>openid4vci-v1</code> to engage a wallet. Browser handoff
        cancellation or failure leaves the issuer event stream open. Check the
        issuer outcome before creating another offer.
      </p>
      <label
        v-if="useDcApi"
        class="mt-3 inline-flex items-center gap-2 font-medium"
      >
        <input v-model="dcApiMediationRequired" type="checkbox" />
        mediation: required
      </label>
      <div
        v-if="useDcApi && !dcApiSupport.supported"
        class="mt-2 text-xs text-amber-900 rounded-md border border-amber-200 bg-amber-50 p-3 space-y-2"
      >
        <p class="font-medium">
          Digital Credentials API issuance is not available in this browser.
        </p>
        <p>{{ dcApiSupport.reason }}</p>
        <p>
          Uncheck DC API delivery to use QR / deep link, or see the
          <a
            :href="DC_API_ISSUANCE_DOCS_URL"
            target="_blank"
            rel="noopener noreferrer"
            class="underline font-medium"
          >
            Chrome Digital Credentials API issuance docs
          </a>.
        </p>
      </div>
    </div>

    <div class="flex items-center gap-3">
      <button
        class="btn btn-primary"
        :disabled="submitDisabled"
        @click="submit"
      >
        <svg
          v-if="session.loading.value"
          class="animate-spin h-4 w-4"
          viewBox="0 0 24 24"
          fill="none"
        >
          <circle
            class="opacity-25"
            cx="12"
            cy="12"
            r="10"
            stroke="currentColor"
            stroke-width="4"
          />
          <path
            class="opacity-75"
            fill="currentColor"
            d="M4 12a8 8 0 018-8v8H4z"
          />
        </svg>
        Create Offer
      </button>
      <span v-if="session.error.value" class="text-sm text-red-600">{{
        session.error.value
      }}</span>
    </div>
  </div>
</template>
