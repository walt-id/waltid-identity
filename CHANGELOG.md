# Unreleased

### MCP server for the Community Stack

- New `waltid-mcp-server` lets AI assistants issue, receive, present and verify credentials through Issuer 2, Verifier 2 and Wallet 2. It runs locally over stdio, for development with test data.
- Presenting a credential requires the user's approval in an MCP client that supports elicitation. Claim values are left out of tool results unless requested.

### Wallet attestation status lists signed by the provider's revocation service

- Issuer2 can require authenticated wallet provider issuance and revocation roles for WIA and KA status checks. Enable `statusPolicy.acceptProviderRevocationSigner` with `x509-trust-registry` and `WALLET_PROVIDER`. Both chains must identify the same wallet solution. The default still checks the list against the attester key.
- The trust registry gives providers in ETSI TS 119 602 Annex E JSON lists source-scoped IDs. Refresh stored lists and resolve saved provider IDs again after upgrading.

### Azure HSM signing keys (WAL-1895)

- Fix `EC-HSM` and `RSA-HSM` public-key parsing in the Azure SDK and REST adapters. The SDK keeps signing with the vault version matching the stored public key after rotation.
- SDK key IDs should use the bare key name. Legacy `keys/<name>` records are also accepted again; 1.3.0 requires the bare name. REST key IDs remain vault URLs.
- Preserve crypto exception causes while limiting normal Issuer2 failure logs to the request ID and failure class. Credential error responses keep their generic `server_error` description.

### Issuer 2 mdoc claim paths loaded from HOCON

- In `credential-issuer-metadata.conf`, unquoted JSON integers beyond the 64-bit range now retain their exact numeric value in `mso_mdoc` claim paths after the namespace and data-element segments. Quoted values and oversized zero-padded tokens remain strings. Other configuration files and JSON-valued fields retain their existing parsing behaviour.

### Issuer 2 and Wallet 2 API responses

- Issuer 2 profile and session responses now report the issuer signing key as `{"type":"redacted"}`. The generated OpenAPI profile examples use the same value.
- With Wallet 2 authentication enabled, `GET /wallet` returns only the caller's wallet IDs with `Cache-Control: no-store`. Accounts without wallets receive an empty list.

### Issuer trust for keys from `x5c`

New `x509-trust` credential policy (verification policies 2). It takes caller-supplied `trustRoots` (PEM or base64 DER) and trusts the credential issuer when the signing certificate is one of them or chains to one. Certificates inside the credential are never used as anchors, and no system trust store is consulted. It supports SD-JWT VC, W3C VCs secured as JWT or COSE, and mdoc.

```json
{ "policy": "x509-trust", "trustRoots": ["-----BEGIN CERTIFICATE-----..."] }
```

`x509-trust` also binds the signing certificate to the claimed issuer. An `https` issuer must equal a URI SAN of the certificate exactly, or its host must equal a DNS SAN (no wildcards). For a W3C VC the claimed issuer is `issuer` (or `vc.issuer`): a JWT `iss` must equal it when both are present, and a W3C VC with neither is rejected. An SD-JWT VC or mdoc without an issuer is accepted, because the certificate subject is then the issuer. DID and other issuer forms are rejected. The result reports `issuer_binding` (`URI`, `DNS` or `CERTIFICATE_SUBJECT`).

`signature` still checks only the signature: it does not check an `x5c` chain against any root. Pair it with `x509-trust`, `etsi-trust-list` or (for mdoc) `vical`. `x509-trust` in turn does not verify the signature, so run both.

### Wallet2 client attestation compatibility

Client attestation freshness adds `CLIENT_ATTESTATION_FRESHNESS` to the public issuance-record enum. Exhaustive enum consumers must handle this value. Storage is forward-only: older library/service versions cannot read a wallet store containing these records. Downgrading or sharing that store with older readers is unsupported while freshness records remain. No database schema migration is required.

Authorization server discovery now checks the issuer identifier exactly, including trailing slashes, through both legacy and detailed resolver methods. A mismatch raises `AuthorizationServerIssuerMismatchException` immediately; it is not treated as a parse failure or retried through another discovery document. HTTP, network and parse fallback remains supported.

### Breaking: `waltid-dcql-jvm` ABI

`DcqlDisclosure` now includes optional `location: List<JsonElement>? = null`. Kotlin source that used the two-argument constructor or `copy` remains valid because of the default. JVM consumers compiled against `waltid-dcql-jvm` 1.0.0 must rebuild: constructor and `copy` descriptors change from `(Ljava/lang/String;Lkotlinx/serialization/json/JsonElement;)` to three-argument forms. This is an approved breaking release; there is no dual-ABI shim.

# 2025.1:

Here's a look at what's new in our latest update! We've been busy aligning with major industry
standards and building powerful new tools to make your life easier.

---

### 🚀 Major Upgrade: Our New OpenID4VP Verifier Service

The digital identity world is buzzing, and for good reason: **OpenID for Verifiable Presentations (
OpenID4VP) 1.0** has officially been released! 🥳

This isn't just a minor update; versions from draft 28 onwards represent a complete overhaul of the
specification. The old approach, which relied on Presentation Exchange (PEX), is gone. The new
standard is now built on the powerful and flexible **Digital Credentials Query Language (DCQL)**.

To support this massive shift, we've built a brand-new **Verifier service** within our Enterprise
stack. This includes a completely re-designed REST API to give you a modern, streamlined experience
for handling verifiable presentations.

#### Get Started

You can create a new verification session by sending a `POST` request to
`/v1/{target}/verifier2-service-api/verification-session/create` with your DCQL query.

```json
{
  "dcql_query": {
    "credentials": [
      {
        "id": "pid",
        "format": "dc+sd-jwt",
        "meta": {
          "vct_values": ["https://org1.enterprise.waltid.cloud/v1/org1.issuer/issuer-service-api/openid4vc/draft13/identity_credential"]
        },
        "claims": [
          { "path": [ "given_name" ] },
          { "path": [ "family_name" ] },
          { "path": [ "address", "street_address" ] }
        ]
      }
    ]
  },
  "policies": {
    "vc_policies": [ "signature", "expiration" ],
    "vp_policies": [ "signature", "holder_binding" ]
  }
}
```

---

### 🔧 New Tool in the Box: waltid-cose for COSE Signatures

We're excited to introduce `waltid-cose`, a simple and powerful new library for handling COSE (CBOR
Object Signing and Encryption). It's perfect for managing credential signatures and is built on our
multiplatform `waltid-crypto` library and `kotlinx-serialization`.

Here's how easy it is to sign and verify data:

#### Sign Data

```kotlin
val signer = key.toCoseSigner() // your key
val signed = CoseSign1.createAndSign(
    protectedHeaders = protectedHeaders,
    unprotectedHeaders = unprotectedHeaders,
    payload = payload,
    signer = signer,
    externalAad = externalAad
)

val signedHex: String = signed.toTagged().toHexString()

println(signedHex) // d28443a10126a1044231315454...
```

#### Verify Signature

```kotlin
val signedHex = "d28443a10126a1044231315454..."

val coseSign1 = CoseSign1.fromTagged(signedHex) // provide signature as hex string or ByteArray

val verifier = key.toCoseVerifier()
val verified: Boolean = coseSelf.verify(verifier, externalAad)

println(verified) // true / false
```

---

### ✅ Trust at Scale: Introducing the VICAL Library

Building on our new COSE library, we're also releasing waltid-vical, a library for issuing and
verifying VICAL (Verified Issuer Certificate Authority Lists). VICAL, defined in the ISO/IEC 18013-5
standard for mobile Driver's Licenses (mDL), provides a standardized way to trust and manage lists
of authorized credential issuers.

Here's a quick example showing how to verify the AAMVA (American Association of Motor Vehicles
Administrators) VICAL and list its allowed issuers.

```kotlin
/* -- Decode the VICAL file -- */
val rawFile: ByteArray = readFile("vicals/aamva.cbor").readBytes()

val vical = Vical.decode(rawFile)

/* -- Verify the VICAL Signature -- */

// 1. Extract the signer's certificate from the VICAL header
val x5Chain = vical.getCertificateChain()
requireNotNull(x5Chain) { "Signer certificate chain (x5chain) not found in header." }
val signerCertificate = x5Chain.first().rawBytes // select a certificate to verify

// 2. Import the certificate as a key that can be used for verification
val signerKey = JWKKey.importFromDerCertificate(signerCertificate).getOrThrow()

// 3. Verify the signature
val isSignatureValid: Boolean = vical.verify(signerKey.toCoseVerifier())
println(isSignatureValid) // true/false

/* -- List allowed issuers -- */
val allowedIssuers = vical.vicalData.getAllAllowedIssuers().entries
vical.vicalData.getAllAllowedIssuers().entries.forEachIndexed { idx, (certificateInfo, certKeyResult) ->
    println("--- ${idx + 1}: Certificate key for: ${certificateInfo.issuingAuthority}")
    val certKey = certKeyResult.getOrNull()
    println("Key: $certKeyResult (${certKey?.getKeyId() ?: "Error"})")
}
println("Allowed issuers per this VICAL: ${allowedIssuers.size}")
```

### 🔐 Custom authentication methods (Enterprise feature)

For on-prem deployments of the Enterprise stacks, you can now configure custom authentication
methods to be used. This feature is based on the multiplatform waltid-ktor-authnz library.

This library provides various authentication methods to choose from besides email/username +
password,
including OIDC, LDAP, RADIUS.

To get started using this feature, edit your `auth.conf` configuration file to set the
authentication flow:

```hocon
# Configure the Auth Flow (refer to: waltid-ktor-authnz)
authFlow = {
    method: radius
    config: {
        radiusServerHost: "localhost"
        radiusServerPort: 1812
        radiusServerSecret: "testing123"
    }
    expiration: "7d" # optional: Set expiration time for login tokens, e.g. a week
    ok: true # Auth flow ends successfuly with this step
}
```

Just like that, users can now authenticate against `POST /auth/account/radius` with their RADIUS
credentials.
