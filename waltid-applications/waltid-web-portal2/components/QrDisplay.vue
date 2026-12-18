<script setup lang="ts">
import QrcodeVue from "qrcode.vue";
import { walletLaunchHref } from "~/utils/walletLaunch";

const props = defineProps<{
  action: "issue" | "verify";
  sameDevice?: boolean;
  value: string; // raw openid4vp:// or openid-credential-offer:// URL (for QR)
  copies?: number;
  walletUrl: string; // web wallet base URL
}>();

const copied = ref(false);

const { wallet } = useSelectedWallet();
const href = computed(() => walletLaunchHref(
  wallet.value.id, navigator, props.action, props.value, props.walletUrl, props.copies,
));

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
    <div
      v-if="!sameDevice && (wallet.id === 'walt-id' || !href)"
      class="rounded-lg border border-[--color-border] bg-white"
      role="img"
      :aria-label="`Scan with ${wallet.label}`"
    >
      <QrcodeVue :value="value" :size="224" :margin="4" level="M" />
    </div>

    <div class="flex w-full flex-col items-center justify-center gap-2 sm:flex-row sm:flex-wrap">
      <a
        v-if="href"
        :href="href"
        class="btn btn-primary w-full sm:w-auto"
        :target="wallet.id === 'walt-id' ? '_blank' : undefined"
        rel="noopener noreferrer"
      >
        Open in {{ wallet.label }}
      </a>
      <button class="btn btn-secondary w-full sm:w-auto" @click="copyToClipboard">
        {{ copied ? "Copied!" : "Copy OpenID Link" }}
      </button>
    </div>
  </div>
</template>
