import { computed, onScopeDispose, ref, watch } from "vue";
import type { useSSE } from "./useSSE";

export function useIssuanceHandoff(sse: ReturnType<typeof useSSE>) {
  const notice = ref<string | null>(null);
  const checking = ref(false);
  const deadlinePassed = ref(false);
  const snapshot = ref<{ id: string; url: string } | null>(null);
  let stop: (() => void) | undefined;

  function reset() {
    stop?.();
    deadlinePassed.value = false;
    snapshot.value = null;
    notice.value = null;
  }

  watch(sse.isTerminal, (terminal) => {
    if (terminal) stop?.();
  }, { flush: "sync" });
  onScopeDispose(reset);

  function completed() {
    // A browser callback must never change issuer status or close the stream.
    sse.addEvent({ event: "DC_API_BROWSER_HANDOFF_COMPLETED" });
  }

  function rejected(id: string, eventsUrl: string, message: string) {
    sse.addEvent({ event: "DC_API_BROWSER_HANDOFF_REJECTED", message });
    notice.value = message || "The browser did not confirm the handoff.";
    // Only Community exposes a snapshot alongside the stream. Never query a
    // different issuer for an Enterprise session from the advanced editor.
    if (eventsUrl.endsWith("/issuer2/sessions/" + encodeURIComponent(id) + "/events")) {
      snapshot.value = { id, url: eventsUrl.slice(0, -"/events".length) };
    }
    recheck();
  }

  function recheck() {
    if (!snapshot.value || checking.value || sse.isTerminal.value) return;
    const { id, url } = snapshot.value;
    const controller = new AbortController();
    let retry: ReturnType<typeof setTimeout> | undefined;
    const deadline = setTimeout(() => stop?.(), 30_000);
    checking.value = true;
    stop = () => {
      clearTimeout(deadline);
      clearTimeout(retry);
      controller.abort();
      checking.value = false;
      stop = undefined;
    };

    async function poll() {
      try {
        const response = await fetch(url, { signal: controller.signal, cache: "no-store" });
        const session = response.ok ? await response.json() : null;
        if (controller.signal.aborted) return;
        if (session?.sessionId === id) {
          const { status, statusReason, failure, expiresAt } = session;
          if (["SUCCESSFUL", "UNSUCCESSFUL", "EXPIRED", "REJECTED_BY_USER"].includes(status)) {
            sse.setTerminal(status, {
              event: "ISSUER_SESSION_CHECK",
              status,
              statusReason: typeof statusReason === "string" ? statusReason : undefined,
              error: typeof failure?.error === "string" ? failure.error : undefined,
              error_description: typeof failure?.error_description === "string" ? failure.error_description : undefined,
            });
            return;
          }
          // The browser clock can be ahead. Only the issuer can confirm the outcome.
          if ((status === "ACTIVE" || status === undefined) &&
              typeof expiresAt === "string" && Date.parse(expiresAt) <= Date.now()) {
            deadlinePassed.value = true;
          }
        }
      } catch {
        // A failed read leaves the outcome unknown.
      }
      if (controller.signal.aborted) return;
      // After apparent expiry each manual check gets one read, even on failure.
      if (deadlinePassed.value) stop?.();
      else retry = setTimeout(poll, 2_000);
    }
    void poll();
  }

  const canRecheck = computed(() => snapshot.value !== null && !sse.isTerminal.value);
  return { notice, canRecheck, checking, deadlinePassed, completed, rejected, recheck, reset };
}
