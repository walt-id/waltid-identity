# walt.id MCP server

A [Model Context Protocol](https://modelcontextprotocol.io) server that lets AI assistants use the walt.id Community Stack.
It runs locally over stdio and calls the v2 services over HTTP.

This is an early version for local development. It has no authentication of its own.

## Tools

| Tool | Calls | Returns |
|---|---|---|
| `issuer_list_profiles` | `GET /issuer2/profiles` on [Issuer API 2](../waltid-issuer-api2) | Profile ID, name, credential configuration ID and issuer DID. Keys and subject data are left out. |

## Run

Requires Java 21. From `waltid-identity`:

```bash
./gradlew :waltid-services:waltid-issuer-api2:run          # in its own terminal, port 7005
./gradlew :waltid-services:waltid-mcp-server:installDist
```

Then register it with your MCP client, for example Claude Code:

```bash
claude mcp add waltid -- "$PWD/waltid-services/waltid-mcp-server/build/install/waltid-mcp-server/bin/waltid-mcp-server"
```

| Environment variable | Default |
|---|---|
| `WALTID_ISSUER_URL` | `http://localhost:7005` |

## Develop

```bash
./gradlew :waltid-services:waltid-mcp-server:check
```

- stdout carries the protocol. Log to stderr only.
- Do not add dependencies on other walt.id modules. The MCP SDK needs a newer `kotlinx-serialization` than the patched
  version those modules use.
