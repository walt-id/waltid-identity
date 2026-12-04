import { computed, onScopeDispose, ref, watch } from "vue";
import type { useSSE } from "./useSSE";

export function useIssuanceHandoff(sse: ReturnType<typeof useSSE>) {
  const notice = ref<string | null>(null);
  const checking = ref(false);
  const snapshot = ref<{ id: string; url: string } | null>(null);
  let stop: (() => void) | undefined;

  function reset() {
    stop?.();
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
        if (session?.sessionId === id &&
            ["SUCCESSFUL", "UNSUCCESSFUL", "EXPIRED", "REJECTED_BY_USER"].includes(session.status)) {
          sse.setTerminal(session.status, { event: "ISSUER_SESSION_CHECK", status: session.status });
          return;
        }
      } catch {
        // A missed snapshot leaves the stream and the bounded retry window active.
      }
      if (!controller.signal.aborted) retry = setTimeout(poll, 2_000);
    }
    void poll();
  }

  const canRecheck = computed(() => snapshot.value !== null);
  return { notice, canRecheck, checking, completed, rejected, recheck, reset };
}
