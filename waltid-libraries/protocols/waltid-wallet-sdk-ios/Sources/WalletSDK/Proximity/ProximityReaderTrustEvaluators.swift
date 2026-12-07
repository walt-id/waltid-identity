import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

/// iOS reader-certificate and RICAL policy backed by WalletCore.
/// See [Require a trusted reader and current status](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#require-a-trusted-reader-and-current-status).
public final class ProximityConfiguredReaderTrustEvaluator:
    ProximityReaderTrustEvaluator,
    KMPBackedProximityReaderTrustEvaluator,
    @unchecked Sendable {
    /// Creates an evaluator for the reader trust policy applied to a proximity session.
    /// - Parameter configuration: The app's trust anchors, RICAL providers and certificate checks.
    public init(configuration: ProximityReaderTrustConfiguration) {
        WalletCoreRuntime.initializeIfNeeded()
        evaluator = WalletCore.ProximityConfiguredReaderTrustEvaluator(
            configuration: configuration.toKMPConfiguration()
        )
    }

    /// Applies direct anchors first, then ordered lists until a path matches. A failed signer
    /// check disqualifies only that list. Reader checks apply to the selected path.
    /// - Parameter evidence: Evidence from an already verified request signature.
    /// - Returns: Independent path, status and trust facts. This call grants no consent.
    /// - Throws: Cancellation or an error if WalletCore cannot project the result.
    public func evaluate(
        _ evidence: ProximityReaderEvidence
    ) async throws -> ProximityReaderTrustDecision {
        try Task.checkCancellation()
        do {
            let result = try await evaluator.evaluate(evidence: evidence.toKMPEvidence())
            try Task.checkCancellation()
            return try result.toSwiftDecision()
        } catch {
            try Task.checkCancellation()
            throw error
        }
    }

    private let evaluator: WalletCore.ProximityConfiguredReaderTrustEvaluator

    var kmpReaderTrustEvaluator: any WalletCore.ProximityReaderTrustEvaluator {
        evaluator
    }
}

/// iOS verification of direct complete X.509 v2 CRLs through WalletCore.
///
/// The application supplies issuer lookup certificates, selects the checked path scope, and owns
/// transport/cache policy. Lookup certificates do not establish trust. Unsupported CRL forms and
/// unavailable status remain indeterminate; verified revocation prevents disclosure.
public final class ProximityCRLRevocationEvaluator: ProximityReaderRevocationEvaluator, @unchecked Sendable {
    /// Creates an explicit CRL evaluator for a reader revocation policy.
    /// - Parameters:
    ///   - issuerCertificatesDER: Public issuer lookup certificates, up to ten certificates.
    ///   - scope: Whether to check only the reader or also its issuing authorities.
    ///   - fetcher: Application transport with explicit timeout, redirect and destination policy.
    /// - Throws: ``WalletError/invalidInput(_:)`` when issuer input is invalid or exceeds bounds.
    public init(
        issuerCertificatesDER: [Data],
        scope: ProximityCRLScope,
        fetcher: any ProximityCRLFetcher
    ) throws {
        guard (1...10).contains(issuerCertificatesDER.count),
              issuerCertificatesDER.allSatisfy({ !$0.isEmpty && $0.count <= 65_536 }) else {
            throw WalletError.invalidInput("CRL issuer certificates exceed the supported bounds.")
        }
        WalletCoreRuntime.initializeIfNeeded()
        let kmpScope: WalletCore.ProximityCrlScope
        switch scope {
        case .readerCertificate: kmpScope = .readerCertificate
        case .validatedPath: kmpScope = .validatedPath
        case .readerCertificateAndIssuingAuthorities: kmpScope = .readerCertificateAndIssuingAuthorities
        }
        do {
            evaluator = try WalletCore.ProximityCrlRevocationEvaluator(
                issuerCertificatesDerBase64Url: issuerCertificatesDER.map { $0.base64URLEncodedString() },
                scope: kmpScope,
                fetcher: KMPProximityCRLFetcherAdapter(fetcher)
            )
        } catch {
            throw WalletError.invalidInput("CRL issuer certificates are invalid or exceed the supported bounds.")
        }
    }

    /// Checks raw evidence in the reader-only or through-authorities scope. For `.validatedPath`,
    /// this call returns indeterminate without fetching, including through a forwarding wrapper.
    /// Install the evaluator directly in `revocationPolicy` for that scope.
    /// - Throws: Cancellation or a bridge failure. Ordinary fetch failures leave status unknown.
    /// - Parameter evidence: Authenticated reader evidence for one request scope.
    /// - Returns: Good, revoked or indeterminate status, independently of certificate-path trust.
    public func evaluate(_ evidence: ProximityReaderEvidence) async throws -> ProximityCertificateRevocationResult {
        try Task.checkCancellation()
        let result: any WalletCore.ProximityCertificateRevocationResult
        do {
            result = try await evaluator.evaluate(evidence: evidence.toKMPEvidence())
        } catch {
            try Task.checkCancellation()
            throw WalletError.internalFailure("CRL evaluation could not complete.")
        }
        try Task.checkCancellation()
        switch onEnum(of: result) {
        case .good:
            return .good
        case let .revoked(value):
            return try .revoked(reason: value.reason)
        case let .indeterminate(value):
            return try .indeterminate(reason: value.reason)
        }
    }

    let evaluator: WalletCore.ProximityCrlRevocationEvaluator
}
#endif
