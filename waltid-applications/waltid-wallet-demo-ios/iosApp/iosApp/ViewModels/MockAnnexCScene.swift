#if DEBUG
import SwiftUI
import WalletDemoIdentityDocumentSupport
import WalletSDK

/// Hosts the provider's production view with a synthetic system request for UI testing.
@available(iOS 26.0, *)
struct MockAnnexCScene: View {
    @StateObject private var request = MockAnnexCRequest()

    var body: some View {
        VStack {
            AnnexCReviewView(model: AnnexCPresentationModel(
                context: request, supportedDocumentTypes: IdentityDocumentNamespace.demoDocumentTypes,
                projection: { .published(walletID: "test", registrations: [
                    .init(documentIdentifier: "card", documentType: "org.iso.18013.5.1.mDL")
                ]) },
                makeWallet: { _ in request }
            ), showDcApiPresentationPreview: false)
            Text("Response calls: \(request.responseCalls)")
            Text("Cancelled: \(request.cancelled ? "yes" : "no")")
            Text("Delivered responses: \(request.delivered)")
        }
    }
}

@MainActor
private final class MockAnnexCRequest: ObservableObject, AnnexCRequestContext, AnnexCPresentationWallet {
    @Published private(set) var responseCalls = 0
    @Published private(set) var cancelled = false
    @Published private(set) var delivered = 0
    nonisolated var verifiedOrigin: URL? { URL(string: "https://reader.example") }
    nonisolated func parsedRequest() -> AnnexCParsedRequest {
        .init(documents: [
            .init(documentType: "org.iso.18013.5.1.mDL", intentToRetain: ["org.iso.18013.5.1": ["family_name": false]], mandatory: true)
        ], readerCertificateChains: [])
    }

    nonisolated func cancelRequest() { Task { @MainActor in cancelled = true } }

    func sendResponse(_ build: @escaping @Sendable @concurrent (RawAnnexCRequest) async throws -> Data) async throws {
        responseCalls += 1
        let raw = Data(#"{"deviceRequest":"AQ","encryptionInfo":"Ag"}"#.utf8)
        let sealed = try await build(RawAnnexCRequest(data: raw))
        guard sealed == Data([3]) else { throw WalletError.internalFailure("Unexpected response") }
        delivered += 1
    }

    func cachedCredentialStatuses() async throws -> CredentialStatusSnapshot? {
        MockWalletClient.uiTestCredentialStatusSnapshot(ProcessInfo.processInfo.environment["E2E_MOCK_STATUS_JSON"])
    }

    func previewAnnexCPresentation(parsedRequest: AnnexCParsedRequest, verifiedOrigin: String,
                                   selectedRegistryEntryIDs: [String]) async throws -> AnnexCPresentationPreview {
        let credential = Credential(id: "cred-1", format: "mso_mdoc", credentialDataJSON: "{}", label: "Mobile Driving Licence")
        let option = try PresentationCredentialOption(queryID: "annexC.0", credential: CredentialSummary(credential), disclosures: [
            .init(path: #"["org.iso.18013.5.1","family_name"]"#, valueJSON: #""Example""#, disposition: .requiredSelective,
                  name: "Family name", displayValue: "Example", intentToRetain: false)
        ])
        return AnnexCPresentationPreview(requestID: "annex-c-test", verifiedOrigin: verifiedOrigin,
            parsedRequest: parsedRequest, credentialOptions: [option],
            credentialRequirements: [try PresentationCredentialRequirement(options: [[option.queryID]])],
            readerTrust: .pendingRawRequest)
    }

    func submitAnnexCPresentation(_ submission: AnnexCSubmission) async throws -> DigitalCredentialResponse {
        if ProcessInfo.processInfo.environment["E2E_ANNEX_C_SCENARIO"] == "retry" {
            throw NSError(domain: "MockAnnexC", code: 1, userInfo: [NSLocalizedDescriptionKey: "Direct response failed"])
        }
        return DigitalCredentialResponse(protocolIdentifier: "org-iso-mdoc", dataJSON: #"{"response":"Aw"}"#)
    }

    func submitStatusReviewedAnnexCPresentation(_ submission: AnnexCSubmission, reviewedStatus: [String: String]) async throws -> DigitalCredentialResponse {
        guard let status = try await cachedCredentialStatuses()?.credentials.first?.value,
              reviewedStatus == ["cred-1": status.presentation.advisoryRevision],
              submission.selectedCredentialOptions.map(\.credentialID) == ["cred-1"] else {
            throw WalletError.internalFailure("Expected the selected credential and its reviewed revision")
        }
        return DigitalCredentialResponse(protocolIdentifier: "org-iso-mdoc", dataJSON: #"{"response":"Aw"}"#)
    }
}
#endif
