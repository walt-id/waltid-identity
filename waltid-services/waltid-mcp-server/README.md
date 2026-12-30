# walt.id MCP server

A [Model Context Protocol](https://modelcontextprotocol.io) server that lets AI assistants issue, receive, present and
verify credentials with the walt.id Community Stack. It runs locally over stdio and calls the v2 services over HTTP.

This is an early version for local development with test data. It has no authentication of its own, and tool results
are sent to the AI model you use.

## Tools

| Tool | What it does |
|---|---|
| `issuer_list_profiles` | List the credential profiles that can be issued |
| `issuer_create_offer` | Create a pre-authorized offer, optionally overriding claims |
| `issuer_get_session` | Get the status of an issuance, without the issued claims |
| `verifier_create_session` | Create a presentation request from a DCQL query |
| `verifier_get_session` | Get the verification result. Claims are returned only with `includeClaims` |
| `wallet_create` | Create a wallet with a key and a DID |
| `wallet_list_credentials` | List stored credentials, without their claims |
| `wallet_receive` | Accept an offer and store the credentials |
| `wallet_preview_presentation` | Show who is asking, for which claims, and which credentials match |
| `wallet_present` | Present credentials after the user approves |

`wallet_present` asks the user directly, through MCP elicitation, and shows the verifier and every claim value. It shares
only the required claims, and nothing if the user declines or the request changes in the meantime. MCP clients without
elicitation support cannot use it.

## Run

Requires Java 21. Start [Issuer API 2](../waltid-issuer-api2), [Verifier API 2](../waltid-verifier-api2) and
[Wallet API v2](../waltid-wallet-api2) from `waltid-identity`, each in its own terminal:

```bash
./gradlew :waltid-services:waltid-issuer-api2:run
./gradlew :waltid-services:waltid-verifier-api2:run
./gradlew :waltid-services:waltid-wallet-api2:run
```

By default the wallet refuses `localhost` offers and requests. For local development only, set `allowLoopback = true` in
`waltid-wallet-api2/config/network-fetch-guard.conf`.

Then build the MCP server and register it with your MCP client, for example Claude Code:

```bash
./gradlew :waltid-services:waltid-mcp-server:installDist
claude mcp add waltid -- "$PWD/waltid-services/waltid-mcp-server/build/install/waltid-mcp-server/bin/waltid-mcp-server"
```

| Environment variable | Default |
|---|---|
| `WALTID_ISSUER_URL` | `http://localhost:7005` |
| `WALTID_VERIFIER_URL` | `http://localhost:7004` |
| `WALTID_WALLET_URL` | `http://localhost:7006` |
| `WALTID_WALLET_TOKEN` | None. Bearer token, needed when wallet authentication is enabled |

## Develop

```bash
./gradlew :waltid-services:waltid-mcp-server:check
```

- stdout carries the protocol. Log to stderr only, and never log offers, request URLs or claims.
- Return named fields only (`pick`), so that new service fields are not passed to the model by accident.
- Do not add dependencies on other walt.id modules. The MCP SDK needs a newer `kotlinx-serialization` than the patched
  version those modules use.
