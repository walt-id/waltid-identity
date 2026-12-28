import Foundation
import TestHelpers

/// EUDI test backend helper for unit tests.
/// Uses the shared implementation from TestHelpers framework.
actor EudiTestBackend {
    static let shared = EudiTestBackend()

    /// PID Issuer CA 02, pinned by the EUDI reference verifier test flows.
    ///
    /// Keep this test fixture aligned with
    /// `EudiTestBackend.verifierTrustAnchorPem` in waltid-mobile-test-utils.
    nonisolated static let verifierTrustAnchorPEM = """
        -----BEGIN CERTIFICATE-----
        MIIC0zCCAnmgAwIBAgIUXRXxkLbUM6+njr/XT0IIw/HA/uowCgYIKoZIzj0EAwMw
        VzEZMBcGA1UEAwwQUElEIElzc3VlciBDQSAwMjEtMCsGA1UECgwkRVVESSBXYWxs
        ZXQgUmVmZXJlbmNlIEltcGxlbWVudGF0aW9uMQswCQYDVQQGEwJFVTAeFw0yNTA0
        MDkwMDAzMzBaFw0zNDA3MDYwMDAzMjlaMFcxGTAXBgNVBAMMEFBJRCBJc3N1ZXIg
        Q0EgMDIxLTArBgNVBAoMJEVVREkgV2FsbGV0IFJlZmVyZW5jZSBJbXBsZW1lbnRh
        dGlvbjELMAkGA1UEBhMCRVUwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAARkqdLm
        wIlv+SSWr00tAIrt7EAMztgd3w9qA6qEm16yVfsLcyx2f4oIWuH45wa37J9GoNWp
        deo27VoSoNMCzxOYo4IBITCCAR0wEgYDVR0TAQH/BAgwBgEB/wIBADAfBgNVHSME
        GDAWgBRCUFC+ELgQ8J1EXI2/qxAI7ifcSTATBgNVHSUEDDAKBggrgQICAAABBzBD
        BgNVHR8EPDA6MDigNqA0hjJodHRwczovL3ByZXByb2QucGtpLmV1ZGl3LmRldi9j
        cmwvcGlkX0NBX0VVXzAyLmNybDAdBgNVHQ4EFgQUQlBQvhC4EPCdRFyNv6sQCO4n
        3EkwDgYDVR0PAQH/BAQDAgEGMF0GA1UdEgRWMFSGUmh0dHBzOi8vZ2l0aHViLmNv
        bS9ldS1kaWdpdGFsLWlkZW50aXR5LXdhbGxldC9hcmNoaXRlY3R1cmUtYW5kLXJl
        ZmVyZW5jZS1mcmFtZXdvcmswCgYIKoZIzj0EAwMDSAAwRQIhAIavYfC5o0VVLKfg
        TKkzzWgc09hzDMsCl3O2le2sQfG7AiA2soqAN5gtUOLQKWK00DUz22EW79rvaV+V
        JPvfdQeokA==
        -----END CERTIFICATE-----
    """

    private let client = WalletE2EClient()
    private let offerFlow: EudiOfferFlow
    private static let verifierBackendURL = URL(string: "https://verifier-backend.eudiw.dev")!

    /// Pinned EUDI test registrar CA. Kept in sync with the JVM/Android test helper,
    /// which cannot depend on this Swift test module.
    /// SHA-256: f5d8b03daf986de86202f886b98dc42a05bab4486ba3e262e9c5760bdf5c4500.
    // Explicit test-only signer, checked against the pinned registrar CA. Mirrored in the Kotlin test helper.
    nonisolated static let registrationStatusListURI = "https://dev.issuer.eudiw.dev/token_status_list/FC/wrprc/f072d541-fa09-4b17-93ac-88d8445401e6"
    nonisolated static let registrationStatusSignerPEM = """
    -----BEGIN CERTIFICATE-----
    MIIDNzCCAt2gAwIBAgIUSONSyGRckE8twss5mNnMxB8HRZUwCgYIKoZIzj0EAwIw
    XDEeMBwGA1UEAwwVUElEIElzc3VlciBDQSAtIFVUIDAyMS0wKwYDVQQKDCRFVURJ
    IFdhbGxldCBSZWZlcmVuY2UgSW1wbGVtZW50YXRpb24xCzAJBgNVBAYTAlVUMB4X
    DTI2MDcyMzExMTAwM1oXDTI3MTAxNjExMTAwMlowbTEVMBMGA1UEAwwMUElEIERT
    IC0gMDAyMRgwFgYDVQRhDA9MRUlFVS0xMjM0NTY3ODkxLTArBgNVBAoMJEVVREkg
    V2FsbGV0IFJlZmVyZW5jZSBJbXBsZW1lbnRhdGlvbjELMAkGA1UEBhMCVVQwWTAT
    BgcqhkjOPQIBBggqhkjOPQMBBwNCAARGN6sws/wYPaKYMu/amB7nnoYioc3AQ8nN
    bp5Mam0nlFWieB72sc/bcpxxwPNCJ4CxRGS3LEz/XKJ2BIlmuQbCo4IBajCCAWYw
    DAYDVR0TAQH/BAIwADAfBgNVHSMEGDAWgBRix5RHKL0PohYgp5rCSZRE8QHTxzBZ
    BggrBgEFBQcBAQRNMEswSQYIKwYBBQUHMAKGPWh0dHBzOi8vcHJlcHJvZC5wa2ku
    ZXVkaXcuZGV2L2FpYS9QSURJc3N1ZXJDQTAyLVVULmNhY2VydC5wZW0wLgYDVR0g
    BCcwJTAjBgMqAwQwHDAaBggrBgEFBQcCARYOZXhhbXBsZS5wb2xpY3kwGwYDVR0l
    BBQwEgYHKIGMXQUBAgYHKIG1NAQBAjBDBgNVHR8EPDA6MDigNqA0hjJodHRwczov
    L3ByZXByb2QucGtpLmV1ZGl3LmRldi9jcmwvcGlkX0NBX1VUXzAyLmNybDAdBgNV
    HQ4EFgQUi/n2XnNLIPbwSquWtxK3QGPUVr0wDgYDVR0PAQH/BAQDAgeAMBkGCCsG
    AQUFBwEDBA0wCzAJBgcEAIvsTgEBMAoGCCqGSM49BAMCA0gAMEUCIE2P3fwlpoNh
    fcj/RWSWZMS0ZZMOpbwFjoPFB5VYKw9yAiEAyGnVf4/ksE9A9vuWJU2CJddn3GyY
    tb35WncJBuiTRnk=
    -----END CERTIFICATE-----
    """

    nonisolated static let registrationTrustAnchorPEM = """
        -----BEGIN CERTIFICATE-----
        MIIC3TCCAoOgAwIBAgIUEwybFc9Jw+az3r188OiHDaxCfHEwCgYIKoZIzj0EAwMw
        XDEeMBwGA1UEAwwVUElEIElzc3VlciBDQSAtIFVUIDAyMS0wKwYDVQQKDCRFVURJ
        IFdhbGxldCBSZWZlcmVuY2UgSW1wbGVtZW50YXRpb24xCzAJBgNVBAYTAlVUMB4X
        DTI1MDMyNDIwMjYxNFoXDTM0MDYyMDIwMjYxM1owXDEeMBwGA1UEAwwVUElEIElz
        c3VlciBDQSAtIFVUIDAyMS0wKwYDVQQKDCRFVURJIFdhbGxldCBSZWZlcmVuY2Ug
        SW1wbGVtZW50YXRpb24xCzAJBgNVBAYTAlVUMFkwEwYHKoZIzj0CAQYIKoZIzj0D
        AQcDQgAEesDKj9rCIcrGj0wbSXYvCV953bOPSYLZH5TNmhTz2xa7VdlvQgQeGZRg
        1PrF5AFwt070wvL9qr1DUDdvLp6a1qOCASEwggEdMBIGA1UdEwEB/wQIMAYBAf8C
        AQAwHwYDVR0jBBgwFoAUYseURyi9D6IWIKeawkmURPEB08cwEwYDVR0lBAwwCgYI
        K4ECAgAAAQcwQwYDVR0fBDwwOjA4oDagNIYyaHR0cHM6Ly9wcmVwcm9kLnBraS5l
        dWRpdy5kZXYvY3JsL3BpZF9DQV9VVF8wMi5jcmwwHQYDVR0OBBYEFGLHlEcovQ+i
        FiCnmsJJlETxAdPHMA4GA1UdDwEB/wQEAwIBBjBdBgNVHRIEVjBUhlJodHRwczov
        L2dpdGh1Yi5jb20vZXUtZGlnaXRhbC1pZGVudGl0eS13YWxsZXQvYXJjaGl0ZWN0
        dXJlLWFuZC1yZWZlcmVuY2UtZnJhbWV3b3JrMAoGCCqGSM49BAMDA0gAMEUCIQCe
        4R9rO4JhFp821kO8Gkb8rXm4qGG/e5/Oi2XmnTQqOQIgfFs+LDbnP2/j1MB4rwZ1
        FgGdpr4oyrFB9daZyRIcP90=
        -----END CERTIFICATE-----
        """

    private init() {
        self.offerFlow = EudiOfferFlow(client: client)
    }

    struct VerifierTransaction {
        let transactionId: String
        let authorizationRequestUri: String
    }

    func generateOffer(credentialId: String = "eu.europa.ec.eudi.pid_vc_sd_jwt") async throws -> EudiGeneratedOffer {
        try await offerFlow.generate(credentialID: credentialId)
    }

    func extractCredentialIdFromOfferUrl(offerUrl: String) -> String {
        guard let url = URL(string: offerUrl),
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              let offerParam = components.queryItems?.first(where: { $0.name == "credential_offer" })?.value,
              let offerData = offerParam.data(using: .utf8),
              let offerJson = try? JSONSerialization.jsonObject(with: offerData) as? [String: Any],
              let configIds = offerJson["credential_configuration_ids"] as? [String],
              let firstId = configIds.first else {
            return "eu.europa.ec.eudi.pid_vc_sd_jwt"
        }
        return firstId
    }

    func createVerifierTransaction(credentialId: String = "eu.europa.ec.eudi.pid_vc_sd_jwt") async throws -> VerifierTransaction {
        let intendedUseID = try await resolveVerifierIntendedUseID()
        let payload: [String: Any] = [
            "dcql_query": TestHelpers.buildDcqlQuery(credentialID: credentialId),
            "nonce": UUID().uuidString,
            "request_uri_method": "post",
            "profile": "openid4vp",
            "authorization_request_uri": "openid4vp://",
            "intended_use_id": intendedUseID,
        ]

        let response = try await client.jsonRequest(
            url: Self.verifierBackendURL.appendingPathComponent("ui/presentations/v2"),
            method: "POST",
            headers: ["Content-Type": "application/json"],
            body: Data(try jsonString(payload).utf8)
        )

        guard let transactionId = response["transaction_id"] as? String,
              let authRequestUri = response["authorization_request_uri"] as? String else {
            throw NSError(domain: "EudiTestBackend", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid verifier response"])
        }

        return VerifierTransaction(transactionId: transactionId, authorizationRequestUri: authRequestUri)
    }

    private func resolveVerifierIntendedUseID() async throws -> String {
        let response = try await client.jsonRequest(
            url: Self.verifierBackendURL.appendingPathComponent("ui/intended-uses")
        )

        guard let intendedUses = response["intended_uses"] as? [[String: Any]] else {
            throw NSError(
                domain: "EudiTestBackend",
                code: 2,
                userInfo: [NSLocalizedDescriptionKey: "Verifier response did not contain an intended_uses array"]
            )
        }

        if let intendedUseID = intendedUses
            .compactMap({ $0["intended_use_id"] as? String })
            .first(where: { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }) {
            return intendedUseID
        }

        throw NSError(
            domain: "EudiTestBackend",
            code: 3,
            userInfo: [NSLocalizedDescriptionKey: "Verifier exposes no configured intended use"]
        )
    }

}
