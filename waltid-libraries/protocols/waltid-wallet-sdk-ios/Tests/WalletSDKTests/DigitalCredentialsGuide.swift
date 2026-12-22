#if os(iOS) && canImport(WalletCore)
import Foundation
import IdentityDocumentServices
import IdentityDocumentServicesUI
import WalletSDK

@available(iOS 26.0, *)
private enum DigitalCredentialsGuide {

    static func publishing(access: WalletCrossProcessAccess, account: WalletConfiguration) {
        // doc-snippet:start swift-dc-publish
        var configuration = account
        configuration.crossProcessAccess = access
        configuration.registersDigitalCredentials = true
        // doc-snippet:end swift-dc-publish
        _ = configuration
    }

    // doc-snippet:start swift-dc-store
    enum RegistrationIssue: Error { case unavailable, changed }

    static func reconcile(group: String, activeWalletID: String, entitledTypes: Set<String>) async throws {
        let store = IdentityDocumentProviderRegistrationStore()
        func read() -> DesiredRegistrationProjection {
            DigitalCredentialRegistrationStorage.desiredRegistrations(appGroupIdentifier: group)
        }
        let desired = read()
        guard case .published(let id, let entries) = desired, id == activeWalletID else {
            throw RegistrationIssue.changed
        }
        func checkCurrent() throws {
            try Task.checkCancellation()
            guard read() == desired else { throw RegistrationIssue.changed }
        }
        let prefix = "walt-demo.mdoc."
        var wanted = [String: String]()
        for item in entries where entitledTypes.contains(item.documentType) {
            let key = prefix + item.documentIdentifier
            guard wanted[key] == nil else { throw RegistrationIssue.changed }
            wanted[key] = item.documentType
        }
        func status() async -> IdentityDocumentProviderRegistrationStore.Status {
            let value = await store.status
            DigitalCredentialRegistrationStorage.persist(status: value, appGroupIdentifier: group)
            return value
        }
        func add(_ key: String, _ type: String) async throws {
            try checkCurrent()
            try await store.addRegistration(MobileDocumentRegistration(
                mobileDocumentType: type, supportedAuthorityKeyIdentifiers: [], documentIdentifier: key
            ))
        }
        if await status() == .notDetermined, let first = wanted.first {
            do { try await add(first.key, first.value) }
            catch {
                _ = await status()
                throw error
            }
        }
        guard await status() == .authorized else { throw RegistrationIssue.unavailable }
        func current() async throws -> [String: String] {
            var result = [String: String]()
            for entry in try await store.registrations where entry.documentIdentifier.hasPrefix(prefix) {
                result[entry.documentIdentifier] = (entry as? MobileDocumentRegistration)?.mobileDocumentType ?? ""
            }
            try checkCurrent()
            return result
        }
        let existing = try await current()
        for (key, type) in existing where wanted[key] != type {
            try checkCurrent()
            try await store.removeRegistration(forDocumentIdentifier: key)
        }
        for (key, type) in wanted where existing[key] != type {
            try await add(key, type)
        }
        guard try await current() == wanted else { throw RegistrationIssue.changed }
    }
    // doc-snippet:end swift-dc-store

    static func review(
        access: WalletCrossProcessAccess, account: WalletConfiguration, entitledTypes: Set<String>,
        evaluator: any ProximityReaderTrustEvaluator, context: ISO18013MobileDocumentRequestContext
    ) async throws {
        // doc-snippet:start swift-dc-review
        let projection = DigitalCredentialRegistrationStorage.desiredRegistrations(
            appGroupIdentifier: access.appGroupIdentifier
        )
        guard case .published(let walletID, let entries) = projection,
              walletID == account.walletID, let origin = context.requestingWebsiteOrigin else {
            context.cancel()
            return
        }
        let ids = entries.filter { entitledTypes.contains($0.documentType) }.map(\.documentIdentifier)
        guard !ids.isEmpty else {
            context.cancel()
            return
        }
        var configuration = account
        configuration.crossProcessAccess = access
        configuration.registersDigitalCredentials = false
        configuration.annexCReaderPolicy = .requireTrusted(evaluator)
        let wallet = try await Wallet(configuration: configuration)
        let preview = try await wallet.previewAnnexCPresentation(
            parsedRequest: AnnexCParsedRequest(context.request),
            verifiedOrigin: origin.absoluteString,
            selectedRegistryEntryIDs: ids
        )
        // doc-snippet:end swift-dc-review
        _ = preview
        try await wallet.close()
    }

    static func send(
        context: ISO18013MobileDocumentRequestContext, wallet: Wallet, preview: AnnexCPresentationPreview,
        approved: [PresentationCredentialSelection], checkCurrentAccountAndEntries: @escaping @Sendable () throws -> Void
    ) async throws {
        // doc-snippet:start swift-dc-send
        struct RawRequest: Decodable {
            let deviceRequest: String
            let encryptionInfo: String
        }

        try await context.sendResponse { raw in
            let request = try JSONDecoder().decode(RawRequest.self, from: raw.requestData)
            try checkCurrentAccountAndEntries()
            let response = try await wallet.submitAnnexCPresentation(AnnexCSubmission(
                preview: preview,
                deviceRequestBase64URL: request.deviceRequest,
                encryptionInfoBase64URL: request.encryptionInfo,
                selectedCredentialOptions: approved
            ))
            let bytes = try sealedBytes(response.dataJSON)
            try Task.checkCancellation()
            try checkCurrentAccountAndEntries()
            return ISO18013MobileDocumentResponse(responseData: bytes)
        }
        // doc-snippet:end swift-dc-send
    }

    // doc-snippet:start swift-dc-decode
    static func sealedBytes(_ json: String) throws -> Data {
        struct Envelope: Decodable { let response: String }
        let encoded = try JSONDecoder().decode(Envelope.self, from: Data(json.utf8)).response
        var base64 = encoded.replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        base64 += String(repeating: "=", count: (4 - base64.count % 4) % 4)
        guard let data = Data(base64Encoded: base64), !data.isEmpty else {
            throw CocoaError(.coderReadCorrupt)
        }
        return data
    }
    // doc-snippet:end swift-dc-decode
}
#endif
