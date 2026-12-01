<script setup lang="ts">
import type { useIssuerSession } from "~/composables/useIssuerSession";
import { batchReceiveBody } from "~/utils/batchIssuance";

const props = defineProps<{
  session: ReturnType<typeof useIssuerSession>;
}>();

const result = computed(() => props.session.result.value);
const config = useRuntimeConfig();
const walletUrl = config.public.walletUrl as string;
</script>

<template>
  <div class="grid grid-cols-1 gap-4">
    <template v-if="result">
      <QrDisplay
        v-if="
          result.flowType === 'qr' &&
          result.credentialOffer
        "
        :value="result.credentialOffer"
        :wallet-url="walletUrl"
        :copies="result.batch?.copies"
      />

      <div
        v-else
        class="rounded-xl border border-blue-200 bg-blue-50 p-4 text-sm text-blue-900"
      >
        <p class="font-semibold">Digital Credentials API issuance</p>
        <p class="mt-1">
          Session <code>{{ result.sessionId }}</code> was started
          via the browser Digital Credentials API
          (<code>openid4vci-v1</code>).
        </p>
        <p class="mt-2 text-xs text-blue-800">
          On desktop, Chrome may show a proximity QR for a nearby Android
          wallet. After the wallet engages, watch the result log for OpenID4VCI
          issuance events from the issuer. Browser create() cancellation or
          failure is shown below and does not replace issuer SSE status.
        </p>
      </div>

      <section v-if="result.flowType === 'dc_api' && result.batch" class="grid grid-cols-1 gap-2 text-sm">
        <h3 class="font-semibold">Collect a batch</h3>
        <p v-if="result.batch.walletId === 'walt-id'">Choose the number of copies when reviewing this credential in the wallet. Each copy needs a different holder key.</p>
        <p v-else>The wallet requests copies according to its key policy. This issuer accepts up to {{ result.batch.limit }} per credential request.</p>
        <JsonViewer
          v-if="result.batch.preAuthorized && result.batch.walletId === 'walt-id'"
          label="Wallet API2 batch request"
          :value="batchReceiveBody(result.credentialOffer, result.batch.configurationId, 2)"
        >
          <p class="mb-2">To request two copies with Wallet API2, replace each key placeholder with a distinct wallet key and POST this body to <code class="[overflow-wrap:anywhere]">/wallet/{walletId}/credentials/receive</code>.</p>
        </JsonViewer>
      </section>

      <section v-if="result.approval" class="grid justify-items-start gap-2 text-sm">
        <h3 class="font-semibold">Deferred issuance</h3>
        <p aria-live="polite">{{ result.approval.status === "approved"
          ? "Approved. The wallet can now collect the credential."
          : "Claim the offer in the wallet, then approve it here. The wallet can collect it on its next poll." }}</p>
        <button v-if="result.approval.status !== 'approved'" class="btn btn-secondary" :disabled="result.approval.status === 'sending'" @click="session.approve()">
          Approve issuance
        </button>
        <p v-if="result.approval.status === 'failed'" role="alert" class="text-red-600">Approval failed. Check that the offer is still active and retry.</p>
      </section>

      <div
        v-if="session.browserHandoffNotice.value"
        class="p-3 rounded-lg bg-amber-50 border border-amber-200 text-sm text-amber-900"
      >
        <p class="font-semibold">Browser Digital Credentials handoff</p>
        <p class="mt-1">{{ session.browserHandoffNotice.value }}</p>
        <p class="mt-1 text-xs">
          This is non-fatal. The issuer session is still running; use the result
          log for the authoritative issuance outcome.
        </p>
      </div>

      <div
        v-if="result.txCodeValue"
        class="p-3 rounded-lg bg-amber-50 border border-amber-200 text-sm"
      >
        <span class="font-semibold text-amber-800">PIN: </span>
        <code class="font-mono text-amber-900">{{
          result.txCodeValue
        }}</code>
      </div>
    </template>

    <div
      v-else
      class="flex items-center justify-center min-h-[200px] text-sm text-[--color-text-muted] text-center"
    >
      Offer result will appear here after creating an offer
    </div>
  </div>
</template>
