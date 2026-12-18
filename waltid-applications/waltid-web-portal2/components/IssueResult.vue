<script setup lang="ts">
import type { useIssuerSession } from "~/composables/useIssuerSession";

const props = defineProps<{
  session: ReturnType<typeof useIssuerSession>;
}>();

const result = computed(() => props.session.result.value);
const { handoff, sse } = props.session;
const config = useRuntimeConfig();
const walletUrl = config.public.walletUrl as string;
</script>

<template>
  <div class="grid grid-cols-1 gap-4">
    <template v-if="result">
      <QrDisplay
        action="issue"
        v-if="
          result.flowType === 'qr' &&
          result.credentialOffer
        "
        :value="result.credentialOffer"
        :wallet-url="walletUrl"
        :copies="result.suggestedCopies"
      />

      <div
        v-else
        class="rounded-xl border border-blue-200 bg-blue-50 p-4 text-sm text-blue-900"
      >
        <p class="font-semibold">Digital Credentials API issuance</p>
        <p class="mt-1">
          Session <code class="break-all">{{ result.sessionId }}</code> was started
          via the browser Digital Credentials API
          (<code>openid4vci-v1</code>).
        </p>
        <p class="mt-2 text-xs text-blue-800">
          On desktop, Chrome may show a proximity QR for a nearby Android
          wallet. The issuer reports the issuance outcome in the result log.
        </p>
      </div>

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

      <section v-if="handoff.notice.value" aria-live="polite" class="grid gap-2 text-sm">
        <p v-if="sse.status.value === 'SUCCESSFUL'" class="font-semibold text-green-800">
          The issuer confirmed issuance. Check your wallet to confirm it was saved.
        </p>
        <p v-else-if="sse.isTerminal.value" class="font-semibold text-red-800">
          Issuance did not complete ({{ sse.status.value }}).
        </p>
        <p v-else-if="handoff.checking.value">Checking issuance with the issuer…</p>
        <p v-else-if="!handoff.canRecheck.value">Issuance is unconfirmed. Watch the issuer event log for updates.</p>
        <template v-else>
          <p v-if="handoff.deadlinePassed.value">
            The offer may have expired. Automatic checks have stopped. Check again for the issuer’s final result.
          </p>
          <p v-else>Issuance is unconfirmed. Check this session again before starting another offer.</p>
          <button type="button" class="btn btn-secondary justify-self-start" @click="handoff.recheck()">
            Check issuance again
          </button>
        </template>
        <details>
          <summary>Browser handoff was not confirmed</summary>
          <p>{{ handoff.notice.value }}</p>
        </details>
      </section>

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
