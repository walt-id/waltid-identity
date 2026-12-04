<script setup lang="ts">
const route = useRoute();
const state = route.params.state;
const responseCode = route.query.response_code;
const message = ref("Checking verification…");
const credentials = ref<unknown>();
const pending = ref(true);
const retry = ref(false);

async function checkResult() {
  retry.value = false;
  pending.value = true;
  message.value = "Checking verification…";
  try {
    if (typeof state !== "string" || (responseCode != null && typeof responseCode !== "string")) {
      throw new Error();
    }
    const result = await $fetch<{ status: string; credentials?: unknown }>(
      `/api/verification-session/return/${encodeURIComponent(state)}`,
      {
        method: "POST",
        headers: responseCode ? { "X-Response-Code": responseCode } : {},
      },
    );
    switch (result.status) {
      case "SUCCESSFUL": message.value = "Verification successful"; break;
      case "FAILED": message.value = "Verification failed"; break;
      case "EXPIRED": message.value = "Verification expired"; break;
      default:
        message.value = "Verification is still pending.";
        retry.value = true;
    }
    credentials.value = result.credentials;
  } catch {
    message.value = "The result could not be confirmed. Use the browser that started verification, or start a new session.";
    retry.value = true;
  } finally {
    pending.value = false;
  }
}

onMounted(() => {
  // Remove the wallet's completion code from this browser history entry before any result lookup.
  window.history.replaceState(window.history.state, "", window.location.pathname);
  void checkResult();
});
</script>

<template>
  <main class="max-w-xl mx-auto px-4 py-8">
    <section class="card p-5 grid gap-4">
      <h1 class="text-xl font-bold">Verification result</h1>
      <p role="status">{{ message }}</p>
      <details v-if="credentials">
        <summary>Presented credentials</summary>
        <pre class="log-box mt-2 max-h-64">{{ JSON.stringify(credentials, null, 2) }}</pre>
      </details>
      <button v-if="retry" class="btn btn-secondary" @click="checkResult">Try again</button>
      <NuxtLink v-if="!pending" class="btn btn-primary" to="/">Back to portal</NuxtLink>
    </section>
  </main>
</template>
