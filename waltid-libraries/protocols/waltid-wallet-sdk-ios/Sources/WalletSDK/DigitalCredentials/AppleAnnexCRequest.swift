#if canImport(IdentityDocumentServices)
import Foundation
import IdentityDocumentServices
import Security

public extension AnnexCParsedRequest {
    /// Preserve Apple's pre-consent requirements, retention flags and reported certificate chains.
    /// The wallet verifies the raw request and enforces the configured reader policy after Share.
    ///
    /// - Parameter request: The request supplied by Identity Document Services for this interaction.
    /// - Throws: A wallet input error when a choice, constraint or empty group cannot be reviewed.
    @available(iOS 26.0, macOS 26.0, *)
    init(_ request: ISO18013MobileDocumentRequest) throws {
        var documents: [AnnexCDocumentRequest] = []
        for presentment in request.presentmentRequests {
            guard presentment.documentRequestSets.count == 1,
                  let group = presentment.documentRequestSets.first, !group.requests.isEmpty else {
                throw WalletError.invalidInput("Expected one nonempty document set per request. Alternatives are unsupported.")
            }
            guard presentment.isMandatory || group.requests.count == 1 else {
                throw WalletError.invalidInput("Optional groups of multiple documents are unsupported.")
            }
            for document in group.requests {
                // Older SDKs cannot expose this field. The wallet also rejects the constraint in the raw request.
                #if compiler(>=6.4)
                if #available(iOS 27.0, macOS 27.0, *), !document.issuerKeyIdentifiers.isEmpty {
                    throw WalletError.invalidInput("Issuer key restrictions are unsupported.")
                }
                #endif
                documents.append(AnnexCDocumentRequest(
                    documentType: document.documentType,
                    intentToRetain: document.namespaces.mapValues { $0.mapValues(\.isRetaining) },
                    mandatory: presentment.isMandatory
                ))
            }
        }
        guard !documents.isEmpty else { throw WalletError.invalidInput("No documents requested.") }
        self.init(
            documents: documents,
            readerCertificateChains: request.requestAuthentications.map { authentication in
                authentication.authenticationCertificateChain.map { SecCertificateCopyData($0) as Data }
            }
        )
    }
}
#endif
