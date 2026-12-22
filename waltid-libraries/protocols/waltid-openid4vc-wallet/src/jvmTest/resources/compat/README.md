# Released session-store compatibility fixture

`ReleasedSessionStore.class.bin` was compiled once from the adjacent Java source against
`id.walt.protocols:waltid-openid4vc-wallet-jvm:1.1.0` with `javac --release 11 -proc:none`.
The test loads that unchanged bytecode against the candidate library. Do not regenerate
it against candidate classes: doing so would conceal changes to the released interface.

Released JAR SHA-256: `ccc08776788361f36cf820d8ef95735efb5311a1d1a9d6f2bc5557d65bae18b9`.
Fixture SHA-256: `0345c2cdc940da91102d87b9dca8390382caf32c0ae2a03be1527ec360c56868`.

## Deferred deliveries from Wallet2 1.3.1

These are synthetic payloads from the published `waltid-openid4vc-wallet-jvm:1.3.1` writer
(JAR SHA-256 `c7a8e4cd90318f4a8a64bb15f4d2e038f442ffece63b61fb2cc50e1f8c6013f0`).
Keep the released JSON independent of the current serializer.

- `remote-1.3.1.json` comes from a pre-authorized offer followed by a deferred response.
  The test substitutes a fresh holder key ID and public JWK. The snapshot taken in the
  mock issuer during collection differs only by the top-level `"claimed": true` field.
- `received-1.3.1.json` comes from a two-card response to a single-key delivery.
  The writer retained the batch after the storage callback failed before the first save.
