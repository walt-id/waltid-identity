# waltid-scim

A Kotlin Multiplatform SCIM 2.0 service-provider library (RFC 7643 / RFC 7644). It does the protocol work —
parsing, validation, filtering, PATCH, PUT, ETags, projection, Group membership, lifecycle events and discovery — and
leaves storage to you through a small store interface. HTTP lives in `waltid-scim-server`; the store contract kit in
`waltid-scim-testkit`.

## What it does

- **Schema-described documents.** Resources are JSON documents checked against registered schemas. Core User,
  Enterprise User and Group are built in; register your own extensions and they appear in `/Schemas`.
- **Library-applied writes.** The engine applies PUT and every RFC 7644 PATCH form (path-less, value filters such as
  `emails[type eq "work"].value`, sub-attributes, extensions), enforces `mutability`, `required` and `primary`, and
  hands the finished document to your store. Stores never interpret PATCH.
- **Isolation by scope.** Every request carries a `ProvisioningScope(tenantId, domainId)`. Stores keep scopes apart;
  the engine checks what comes back and fails closed on a mismatch.
- **Conditional writes.** Writes compare-and-set on the stored version. `If-Match` mismatches answer 412; internal
  conflicts are retried with jittered backoff, then answered 503 with `Retry-After`.
- **Groups.** Member references must resolve in the caller's domain, have set semantics, and are removed when a User
  is deleted. A store can implement `ScimMembershipStore` so large groups take membership deltas and members are read
  only when asked for (never partially: above the inline limit the answer is 400 `tooMany`).
- **Lifecycle events and audit.** Events (`CREATED`, `ACTIVATED`, `DEACTIVATED`, `DELETED`, `MEMBERSHIP_CHANGED`,
  `UPDATED`) are derived from the committed diff, ordered by `revision`, and delivered post-commit to a listener and,
  through `PendingEvents`, to a transactional outbox. One audit record per write names changed paths, never values.
- **Vendor compatibility.** A per-connection `CompatProfile`: lenient (RFC plus documented Entra, Okta and OneLogin
  shapes), RFC (exactly what the RFC allows) or the interop profile (narrower, opt-in).

## Quick start

```kotlin
val registry = ScimSchemaRegistry.default()
val engine = ScimEngine(registry, InMemoryScimStore(registry), listener = { event -> println(event) })

val ctx = ScimRequestContext(
    tenantId = "tenant-a",
    connectionId = "entra-prod",
    scope = ProvisioningScope.perConnection("tenant-a", "entra-prod"),
    principal = ScimPrincipal("entra-client"),
    permissions = ScimPermission.all("User", "Group"),
    requestId = "req-1",
    baseUri = "https://example.com/scim/v2/entra-prod",
    compat = CompatProfile.entra(),
)

val created = engine.create(ctx, "User", body)          // ScimResponse(201, body, Location + ETag)
val found = engine.search(ctx, "User", SearchParams(filter = "userName eq \"bjensen\""))
```

`ScimResponse` carries the status, the JSON body and the headers to send. Errors are thrown as `ScimException`;
`toJson()` produces the RFC 7644 §3.12 error body.

Typed views read documents without a second model: `ScimUserView(doc).primaryEmail`,
`doc.edit(registry) { set("active", false) }` (edits go through the same validation as client input).

## Writing a store

Implement `ScimResourceStore` (and optionally `ScimMembershipStore`), declare what it supports in
`StoreCapabilities`, and run the contract kit from `waltid-scim-testkit` in your tests:

```kotlin
@Test fun contract() = runTest { ScimStoreContract(newStore = { MyStore(it) }).runAll() }
```

The kit checks isolation (including two tenants with the same connection id), identity correlation, membership rules,
atomic rollback, conditional deletes, parallel PATCHes with no lost updates, non-commuting membership changes,
monotonic revisions and declared capabilities. A store without compare-and-set reports
`ConcurrencyMode.SINGLE_WRITER_ONLY` and is only accepted with `ScimEngineConfig(singleWriter = true)`.

`InMemoryScimStore` is the reference implementation, with an outbox, for tests and demos.

## Build and test

```shell
./gradlew :waltid-libraries:protocols:waltid-scim:allTests
```
