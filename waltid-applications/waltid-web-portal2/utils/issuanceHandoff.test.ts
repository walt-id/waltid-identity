import assert from "node:assert/strict";
import { test, type TestContext } from "node:test";
import { effectScope } from "vue";
import { useIssuanceHandoff } from "../composables/useIssuanceHandoff.ts";
import { useSSE } from "../composables/useSSE.ts";

const events = "/issuer-api/issuer2/sessions/demo/events";
const settle = () => new Promise<void>((resolve) => setImmediate(resolve));

function setup(t: TestContext) {
  const scope = effectScope();
  t.after(() => scope.stop());
  return scope.run(() => {
    const sse = useSSE();
    return { sse, handoff: useIssuanceHandoff(sse) };
  })!;
}

test("neither browser callback overwrites an issuer success", (t) => {
  const { sse, handoff } = setup(t);
  const fetch = t.mock.method(globalThis, "fetch", async () => Response.error());
  sse.addEvent({ session: { status: "SUCCESSFUL" } });
  handoff.completed();
  handoff.rejected("demo", events, "NetworkError");
  assert.equal(sse.status.value, "SUCCESSFUL");
  assert.equal(fetch.mock.callCount(), 0);
});

test("a rejection leaves the stream open and late issuer failure wins over an outstanding snapshot", async (t) => {
  const { sse, handoff } = setup(t);
  const streams: TestStream[] = [];
  class TestStream {
    closed = false;
    onmessage!: (event: { data: string }) => void;
    constructor() { streams.push(this); }
    close() { this.closed = true; }
  }
  const original = globalThis.EventSource;
  Object.assign(globalThis, { EventSource: TestStream });
  t.after(() => { globalThis.EventSource = original; });
  sse.open("/previous/events");
  sse.open(events);
  streams[0].onmessage({ data: JSON.stringify({ status: "SUCCESSFUL" }) });
  let finish!: (response: Response) => void;
  const fetch = t.mock.method(globalThis, "fetch", () => new Promise<Response>(r => { finish = r; }));
  handoff.rejected("demo", events, "NetworkError");
  assert.equal(sse.isTerminal.value, false);
  assert.equal(streams[1].closed, false);
  streams[1].onmessage({ data: JSON.stringify({ session: { status: "REJECTED_BY_USER" } }) });
  assert.equal(streams[1].closed, true);
  assert.equal(fetch.mock.calls[0].arguments[1]?.signal?.aborted, true);
  finish(Response.json({ sessionId: "demo", status: "SUCCESSFUL" }));
  await settle();
  assert.equal(sse.status.value, "REJECTED_BY_USER");
});

test("polls an active session until the issuer confirms issuance, retaining only status", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const { sse, handoff } = setup(t);
  const statuses = ["ACTIVE", "SUCCESSFUL"];
  const fetch = t.mock.method(globalThis, "fetch", async () =>
    Response.json({ sessionId: "demo", status: statuses.shift(), extra: "private-field" }));
  handoff.rejected("demo", events, "NetworkError");
  await settle();
  assert.equal(handoff.checking.value, true);
  t.mock.timers.tick(2000);
  await settle();
  assert.equal(sse.status.value, "SUCCESSFUL");
  assert.equal(handoff.checking.value, false);
  assert.doesNotMatch(JSON.stringify(sse.events.value), /private-field/);
  for (const { arguments: [url, options] } of fetch.mock.calls) {
    assert.equal(url, "/issuer-api/issuer2/sessions/demo");
    assert.equal(options?.method ?? "GET", "GET");
    assert.equal(options?.cache, "no-store");
  }
});

test("timeout aborts a stalled read, allows a fresh check and ignores unrelated snapshots", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const { sse, handoff } = setup(t);
  const fetch = t.mock.method(globalThis, "fetch", async () =>
    Response.json({ sessionId: "other", status: "SUCCESSFUL" }));
  handoff.rejected("demo", events, "NetworkError");
  t.mock.timers.tick(30000);
  assert.equal(fetch.mock.calls[0].arguments[1]?.signal?.aborted, true);
  assert.equal(handoff.checking.value, false);
  handoff.recheck();
  await settle();
  assert.equal(sse.isTerminal.value, false);
  fetch.mock.mockImplementation(async () => Response.json({ sessionId: "demo", status: "UNSUCCESSFUL" }));
  t.mock.timers.tick(2000);
  await settle();
  assert.equal(sse.status.value, "UNSUCCESSFUL");
});

test("reset discards stale reads and Enterprise stays on its own event stream", async (t) => {
  const { sse, handoff } = setup(t);
  const fetch = t.mock.method(globalThis, "fetch", async () =>
    Response.json({ sessionId: "demo", status: "SUCCESSFUL" }));
  handoff.rejected("demo", events, "NetworkError");
  handoff.reset();
  handoff.rejected("demo", "/api/issuer-events/demo?walletId=enterprise", "Cancelled");
  await settle();
  assert.equal(fetch.mock.callCount(), 1);
  assert.equal(sse.isTerminal.value, false);
  assert.equal(handoff.checking.value, false);
});

test("a terminal snapshot keeps public failure details even after the offer deadline", async (t) => {
  const { sse, handoff } = setup(t);
  t.mock.method(globalThis, "fetch", async () => Response.json({
    sessionId: "demo",
    status: "UNSUCCESSFUL",
    expiresAt: "2000-01-01T00:00:00Z",
    statusReason: "Credential request failed",
    failure: { error: "invalid_proof", error_description: "Proof rejected", extra: "private" },
    credentialOffer: "private",
  }));
  handoff.rejected("demo", events, "NetworkError");
  await settle();
  assert.deepEqual(sse.events.value.at(-1)?.parsed, {
    event: "ISSUER_SESSION_CHECK",
    status: "UNSUCCESSFUL",
    statusReason: "Credential request failed",
    error: "invalid_proof",
    error_description: "Proof rejected",
  });
});

test("an expired active offer stops retries but a late issuer result still wins", async (t) => {
  const { sse, handoff } = setup(t);
  const fetch = t.mock.method(globalThis, "fetch", async () => Response.json({
    sessionId: "demo", status: "ACTIVE", expiresAt: "2000-01-01T00:00:00Z",
  }));
  handoff.rejected("demo", events, "NetworkError");
  await settle();
  assert.equal(handoff.deadlinePassed.value, true);
  assert.equal(handoff.checking.value, false);
  assert.equal(fetch.mock.callCount(), 1);
  assert.equal(sse.isTerminal.value, false);
  sse.addEvent({ session: { status: "SUCCESSFUL" } });
  assert.equal(sse.status.value, "SUCCESSFUL");
  handoff.reset();
  assert.equal(handoff.deadlinePassed.value, false);
});

test("apparent expiry allows one read per click until the issuer confirms the outcome", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const { sse, handoff } = setup(t);
  const fetch = t.mock.method(globalThis, "fetch", async () => Response.json({
    sessionId: "demo", status: "ACTIVE", expiresAt: "2000-01-01T00:00:00Z",
  }));
  handoff.rejected("demo", events, "NetworkError");
  await settle();

  // A failed manual read must leave recovery available without restarting polling.
  fetch.mock.mockImplementationOnce(async () => Response.error());
  handoff.recheck();
  handoff.recheck();
  await settle();
  t.mock.timers.tick(2000);
  assert.equal(fetch.mock.callCount(), 2);
  assert.equal(handoff.checking.value, false);
  assert.equal(handoff.canRecheck.value, true);

  fetch.mock.mockImplementation(async () => Response.json({ sessionId: "demo", status: "SUCCESSFUL" }));
  handoff.recheck();
  await settle();
  assert.equal(sse.status.value, "SUCCESSFUL");
  assert.equal(handoff.canRecheck.value, false);
  handoff.recheck();
  assert.equal(fetch.mock.callCount(), 3);
});
