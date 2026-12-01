<script setup lang="ts">
import QrcodeVue from "qrcode.vue";
import { webWalletHref as walletHref } from "~/utils/webWalletLink";

const props = defineProps<{
  value: string; // raw openid4vp:// or openid-credential-offer:// URL (for QR)
  copies?: number;
  walletUrl: string; // web wallet base URL
}>();

const copied = ref(false);

const webWalletHref = computed(() => walletHref(props.walletUrl, props.value, props.copies));

async function copyToClipboard() {
  await navigator.clipboard.writeText(props.value);
  copied.value = true;
  setTimeout(() => {
    copied.value = false;
  }, 2000);
}
</script>

<template>
  <div class="flex flex-col items-center gap-4">
    <div class="rounded-lg border border-[--color-border] bg-white">
      <QrcodeVue :value="value" :size="224" :margin="4" level="M" aria-label="Scan with your wallet" />
    </div>

    <div class="flex w-full flex-col items-center justify-center gap-2 sm:flex-row sm:flex-wrap">
      <a
        :href="webWalletHref"
        class="btn btn-primary w-full sm:w-auto"
        target="_blank"
        rel="noopener noreferrer"
      >
        Open in Wallet
      </a>
      <button class="btn btn-secondary w-full sm:w-auto" @click="copyToClipboard">
        {{ copied ? "Copied!" : "Copy OpenID Link" }}
      </button>
    </div>
  </div>
</template>
