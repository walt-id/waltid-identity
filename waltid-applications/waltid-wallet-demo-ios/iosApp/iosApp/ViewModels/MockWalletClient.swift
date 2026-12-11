import Foundation
#if DEBUG
import notify
@testable import WalletSDK
#else
import WalletSDK
#endif

actor MockWalletClient: WalletClient {
    enum PaymentTransaction {
        case none, legacy, issuerInstructed

        init(scenario: String?) {
            switch scenario {
            case nil: self = .legacy
            case "none": self = .none
            default: self = .issuerInstructed
            }
        }
    }

    enum VerifierStyle {
        case named
        case did
    }

    private var storedCredentials: [Credential]
    var nextSubmissionError: WalletError?
    func failNextSubmission(_ error: WalletError) { nextSubmissionError = error }
    private var statusSnapshot: CredentialStatusSnapshot?
    private let reconcileStatus: @Sendable (Bool, Bool) async throws -> CredentialStatusMaintenanceEnrollment?
    private var statusCollectors: [UUID: AsyncThrowingStream<CredentialStatusSnapshot, Error>.Continuation] = [:]
    var statusCollectorCount: Int { statusCollectors.count }
    private(set) var statusRefreshCalls = 0
    private var statusRefreshResults: [CredentialStatusRefreshResult] = []
    private var statusRefreshFails = false
    private var statusRefreshWait: (@Sendable () async -> Void)?
    private(set) var statusSnapshotReads = 0
    private var initialCredentialRead: (@Sendable () async throws -> Void)?
    private let journeyStep: (@Sendable () async throws -> Void)?
    private let operationDelayNanoseconds: UInt64
    private let verifierStyle: VerifierStyle
    private let duplicatePresentationOptions: Bool
    private let emptyPresentationOptions: Bool
    private let transactionCodeRequired: Bool
    private var dismissSigningOnce: Bool
    private let issuanceGrant: IssuanceGrant
    private let revokeWalletUnitAfterIssuance: Bool
    private let presentationPreviewResultOverride: PresentationPreviewResult?
    private let claimPreparation: (@Sendable ([PresentationCredentialSelection], [PresentationDisclosureSelection]) async throws -> ReviewedPresentationClaims)?
    private(set) var submittedClaimSelections: [[PresentationDisclosureSelection]] = []
    private let paymentConsent: @Sendable () async throws -> PaymentConsent?
    private let paymentTransaction: [PresentationTransactionData]
    private(set) var submittedPaymentConsentRevisions: [String?] = []
    private let rejectionResult: PresentationResult
    private let responseEncryptionRequired: Bool
    private let idTokenSubject: SelfIssuedIDTokenSubject?
    private let mdocMetadata: Bool
    private let sampleCredentialDataJSON: String?
    private let samplePortraitDisclosureValueJSON: String?
    private let deleteLocalDataDelayNanoseconds: UInt64
    private let deleteLocalDataError: Error?
    private(set) var rejectedPresentationPreviewHandles: [PresentationPreviewHandle] = []
    private(set) var discardedPresentationPreviewHandles: [PresentationPreviewHandle] = []

    init(
        storedCredentials: [Credential] = [],
        initialCredentialRead: (@Sendable () async throws -> Void)? = nil,
        journeyStep: (@Sendable () async throws -> Void)? = nil,
        operationDelayMilliseconds: UInt64 = 0,
        verifierStyle: VerifierStyle = .named,
        duplicatePresentationOptions: Bool = false,
        emptyPresentationOptions: Bool = false,
        transactionCodeRequired: Bool = false,
        dismissSigningOnce: Bool = false,
        issuanceGrant: IssuanceGrant = .preAuthorizedCode,
        revokeWalletUnitAfterIssuance: Bool = false,
        presentationPreviewResult: PresentationPreviewResult? = nil,
        claimPreparation: (@Sendable ([PresentationCredentialSelection], [PresentationDisclosureSelection]) async throws -> ReviewedPresentationClaims)? = nil,
        paymentConsent: @escaping @Sendable () async throws -> PaymentConsent? = { nil },
        paymentTransaction: PaymentTransaction = .legacy,
        rejectionResult: PresentationResult = .acknowledged(verifierResponseJSON: "{}"),
        responseEncryptionRequired: Bool = true,
        idTokenSubject: SelfIssuedIDTokenSubject? = nil,
        mdocMetadata: Bool = false,
        sampleCredentialDataJSON: String? = nil,
        samplePortraitDisclosureValueJSON: String? = nil,
        deleteLocalDataDelayMilliseconds: UInt64 = 0,
        deleteLocalDataError: Error? = nil,
        credentialStatusSnapshot: CredentialStatusSnapshot? = nil,
        reconcileStatus: @escaping @Sendable (Bool, Bool) async throws -> CredentialStatusMaintenanceEnrollment? = { _, _ in nil }
    ) {
        self.statusSnapshot = credentialStatusSnapshot
        self.reconcileStatus = reconcileStatus
        self.storedCredentials = storedCredentials
        self.initialCredentialRead = initialCredentialRead
        self.journeyStep = journeyStep
        self.operationDelayNanoseconds = operationDelayMilliseconds * 1_000_000
        self.verifierStyle = verifierStyle
        self.duplicatePresentationOptions = duplicatePresentationOptions
        self.emptyPresentationOptions = emptyPresentationOptions
        self.transactionCodeRequired = transactionCodeRequired
        self.dismissSigningOnce = dismissSigningOnce
        self.issuanceGrant = issuanceGrant
        self.revokeWalletUnitAfterIssuance = revokeWalletUnitAfterIssuance
        self.presentationPreviewResultOverride = presentationPreviewResult
        self.claimPreparation = claimPreparation
        self.paymentConsent = paymentConsent
        switch paymentTransaction {
        case .none: self.paymentTransaction = []
        case .legacy: self.paymentTransaction = [Self.paymentAuthorizationTransactionData]
        case .issuerInstructed: self.paymentTransaction = [Self.scaPaymentTransaction]
        }
        self.rejectionResult = rejectionResult
        self.responseEncryptionRequired = responseEncryptionRequired
        self.idTokenSubject = idTokenSubject
        self.mdocMetadata = mdocMetadata
        self.sampleCredentialDataJSON = sampleCredentialDataJSON
        self.samplePortraitDisclosureValueJSON = samplePortraitDisclosureValueJSON
        self.deleteLocalDataDelayNanoseconds = deleteLocalDataDelayMilliseconds * 1_000_000
        self.deleteLocalDataError = deleteLocalDataError
    }

    #if DEBUG
    nonisolated static func uiTestCredentialStatusSnapshot(_ json: String?) -> CredentialStatusSnapshot? {
        guard let json else { return nil }
        return try? decodeCredentialStatusSnapshot(json)
    }

    nonisolated static func uiTestPaymentConsent(_ scenario: String?) async throws -> PaymentConsent? {
        guard let scenario, scenario != "none" else { return nil }
        if scenario == "blocked" { throw WalletError.internalFailure("Required issuer payment labels are missing.") }
        if scenario == "recurring" {
            let fields: [PaymentConsentField] = [
                .init(label: "Payee", description: nil, value: "Super Store", placement: .prominent, path: ["payee", "name"]),
                .init(label: "Payee ID", description: nil, value: "merchant-001", placement: .main, path: ["payee", "id"]),
                .init(label: "Payee website", description: nil, value: "https://shop.example", placement: .details, path: ["payee", "website"]),
                .init(label: "Payee logo", description: nil, value: "data:image/png;base64,AA==", placement: .details, path: ["payee", "logo"]),
                .init(label: "Amount", description: nil, value: "11.56", placement: .prominent, path: ["amount"]),
                .init(label: "Currency", description: nil, value: "EUR", placement: .prominent, path: ["currency"]),
                .init(label: "Payment frequency", description: nil, value: "Monthly", placement: .main, path: ["recurrence", "frequency"]),
                .init(label: "First payment", description: nil, value: "2099-01-01T12:00:00Z", placement: .main, path: ["recurrence", "start_date"]),
                .init(label: "Last payment", description: nil, value: "2100-01-01T12:00:00Z", placement: .main, path: ["recurrence", "end_date"]),
                .init(label: "Payment count", description: nil, value: "12", placement: .main, path: ["recurrence", "number"]),
                .init(label: "Maximum payment amount", description: nil, value: "9007199254740993.01", placement: .main, path: ["recurrence", "mit_options", "max_amount"]),
                .init(label: "Annual percentage rate", description: nil, value: "0.1234567890123456789", placement: .main, path: ["recurrence", "mit_options", "apr"]),
                .init(label: "PISP legal name", description: nil, value: "Example Payments Ltd", placement: .details, path: ["pisp", "legal_name"]),
                .init(label: "Transaction ID", description: nil, value: "recurring-ui-test", placement: .details, path: ["transaction_id"]),
            ]
            return PaymentConsent(revision: "ui-test-recurring", locale: "en", title: "Confirm payment", securityHint: nil,
                affirmativeAction: "Confirm payment", denialAction: "Cancel payment", requiresUnsignedRequestWarning: false, fields: fields)
        }
        let english = scenario == "english"
        return PaymentConsent(revision: "ui-test-payment", locale: english ? "en" : "de",
            title: english ? "Confirm this payment" : "Zahlung prüfen", securityHint: nil,
            affirmativeAction: english ? "Confirm payment" : "Zahlen",
            denialAction: english ? "Cancel payment" : "Ablehnen", requiresUnsignedRequestWarning: scenario == "unsigned",
            fields: [
                .init(label: english ? "Amount" : "Betrag", description: nil, value: "11.56", placement: .prominent, path: ["amount"]),
                .init(label: english ? "Currency" : "Währung", description: nil, value: "EUR", placement: .prominent, path: ["currency"]),
                .init(label: english ? "Payee" : "Empfänger", description: nil, value: "Super Store", placement: .prominent, path: ["payee", "name"]),
                .init(label: english ? "Payee ID" : "Empfänger-ID", description: nil, value: "merchant-001", placement: .main, path: ["payee", "id"]),
                .init(label: english ? "Transaction ID" : "Transaktions-ID", description: nil, value: "txn-1", placement: .details, path: ["transaction_id"]),
                .init(label: "Omitted", description: nil, value: "bound-but-hidden", placement: .omitted),
            ])
    }
    #endif

    private(set) var bootstrapCalls = 0

    func bootstrap(signingProtection: WalletDemoSigningProtection) async throws -> WalletDemoBootstrapResult {
        bootstrapCalls += 1
        return WalletDemoBootstrapResult(
            keyID: "mock-key-1",
            did: nil,
            publicJWK: #"{"kty":"OKP","crv":"Ed25519","x":"test"}"#,
            keyUseAuthorizationPolicy: signingProtection.authorizationPolicy
        )
    }

    func signingProtectionAvailability(
        _ signingProtection: WalletDemoSigningProtection
    ) async throws -> WalletDemoSigningProtectionAvailability {
        .available
    }

    func credentialSummaries() async throws -> [CredentialSummary] {
        try await visibleCredentials().map(CredentialSummary.init)
    }

    func credential(id: String) async throws -> Credential? {
        try await visibleCredentials().first { $0.id == id }
    }

    private func visibleCredentials() async throws -> [Credential] {
        if let initialCredentialRead {
            self.initialCredentialRead = nil
            try await initialCredentialRead()
        }
        try await delayOperation()
        return storedCredentials
    }

    #if DEBUG
    private let receiptRefreshSignal = ProcessInfo.processInfo.environment["E2E_MOCK_RECEIPT_REFRESH_SIGNAL"]
    private let pendingReceipt = DeferredCredential(id: DeferredIssuanceID(rawValue: "pending")!, credentialConfigurationID: "ExampleCredential",
        intervalSeconds: nil, status: .awaitingIssuer)
    private var returnedPendingReceipt = false

    private func receiptCredential(named name: String) -> Credential {
        Credential(id: "cred-1", format: "jwt_vc_json", credentialDataJSON: #"{"given_name":"\#(name)"}"#,
            issuer: "Example Issuer", label: "Example Credential")
    }
    #endif

    func listDeferredIssuance() async throws -> [DeferredCredential] {
        #if DEBUG
        if let receiptRefreshSignal, !storedCredentials.isEmpty {
            if returnedPendingReceipt {
                try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                    var token: Int32 = 0
                    let result = notify_register_dispatch(receiptRefreshSignal, &token, .main) { receivedToken in
                        notify_cancel(receivedToken)
                        continuation.resume()
                    }
                    if result != NOTIFY_STATUS_OK { continuation.resume(throwing: POSIXError(.EINVAL)) }
                }
                storedCredentials = [receiptCredential(named: "Grace")]
            }
            returnedPendingReceipt = true
            return [pendingReceipt]
        }
        #endif
        return []
    }

    func startIssuance(_ request: IssuanceRequest) async throws -> ReviewedIssuanceOffer {
        try await journeyStep?()
        try await delayOperation()
        return ReviewedIssuanceOffer(
            id: IssuanceSessionID(rawValue: "mock-session")!,
            offer: .init(
                grant: issuanceGrant,
                issuer: .init(
                    identifier: "https://issuer.example",
                    metadataProvenance: .unsigned,
                    display: .init(name: "Example Issuer")
                ),
                credentials: [.init(
                    configurationID: "ExampleCredential",
                    format: "dc+sd-jwt",
                    display: .init(name: "Example")
                )],
                transactionCode: transactionCodeRequired
                    ? .init(inputMode: "numeric", length: 6, descriptionText: "Enter the six-digit code")
                    : nil
            ),
        )
    }

    func beginAuthorizationIssuance(sessionID: IssuanceSessionID, credentials: [IssuanceCredentialSelection]?) async throws -> BrowserIssuanceRequest {
        guard issuanceGrant == .authorizationCode else {
            throw WalletError.internalFailure("Mock issuance session is not authorization-code based")
        }
        guard let authorizationID = IssuanceAuthorizationID(rawValue: sessionID.rawValue) else {
            throw WalletError.invalidInput("Invalid issuance authorization ID")
        }
        return .init(id: authorizationID, request: IssuanceAuthorization(
            url: URL(string: "https://issuer.example/authorize")!,
            state: "mock-state",
            redirectURI: URL(string: "openid://")!,
            pkce: .init(codeChallenge: "mock-challenge", codeChallengeMethod: "S256"),
            pushedAuthorizationRequestUsed: false
        ))
    }

    func continuePreAuthorizedIssuance(sessionID: IssuanceSessionID, transactionCode: String?, credentials: [IssuanceCredentialSelection]?) async throws -> IssuanceOutcome {
        try await journeyStep?()
        return try await finishIssuance(sessionID)
    }

    func completeAuthorization(_ authorizationID: IssuanceAuthorizationID, callback: URL) async throws -> IssuanceOutcome {
        try await finishIssuance(IssuanceSessionID(rawValue: authorizationID.rawValue)!)
    }

    func approveSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome { try await finishIssuance(sessionID) }
    func declineSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome { .cancelled(sessionID: sessionID) }
    func cancelIssuance(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome { .cancelled(sessionID: sessionID) }

    func resumeDeferredIssuance(_ id: DeferredIssuanceID) async throws -> IssuanceOutcome {
        .failed(
            sessionID: nil,
            error: .init(code: .invalidSession, message: "No mock deferred credential"),
            stored: [], deferredCredentials: []
        )
    }

    func previewPresentation(request: URL) async throws -> PresentationPreviewResult {
        try await journeyStep?()
        try await delayOperation()
        if let presentationPreviewResultOverride {
            return presentationPreviewResultOverride
        }
        if request.host == "mock-invalid" {
            return try .invalid(.init(previewHandle: .init(value: "mock-invalid"),
                request: .init(clientID: verifierClientID,
                    requestAuthentication: .authenticated(compactRequestObject: "mock", algorithm: "ES256",
                        keyID: nil, clientIdentificationMethod: .preRegistered),
                    responseEncryption: responseEncryption,
                    responseURI: URL(string: "https://verifier.example/report?session=a%2Fb")!,
                    verifierMetadata: .init(
                        display: .init(name: "Example Verifier", locale: "en", logoURI: nil, logoAltText: nil),
                        clientURI: nil, policyURI: nil, termsOfServiceURI: nil, fromRegistration: true)),
                code: .invalidRequest, message: "Missing nonce"))
        }
        return .ready(
            PresentationPreview(
                previewHandle: try PresentationPreviewHandle(value: "mock-presentation-preview"),
                request: try previewRequest(signed: request.host == "mock-signed", differentDestination: request.host == "mock-different-destination"),
                credentialOptions: emptyPresentationOptions ? [] : (duplicatePresentationOptions ? try makeDuplicateOptions() : [try makeDefaultOption()]),
                credentialRequirements: [
                    try PresentationCredentialRequirement(options: [duplicatePresentationOptions ? ["identity", "age"] : ["pid"]])
                ]
            )
        )
    }

    func reviewPresentation(_ handle: PresentationPreviewHandle, selection: PresentationSelection, did: String?) async throws -> DemoPresentationReview {
        let disclosures = selection.disclosures ?? []
        let claims: ReviewedPresentationClaims
        if let claimPreparation {
            claims = try await claimPreparation(selection.credentials, disclosures)
        } else {
            claims = try sampleClaims(for: selection)
        }
        let payment = try await paymentConsent()
        let ids = Set(selection.credentials.map(\.credentialID))
        let statuses = statusSnapshot?.credentials.filter { ids.contains($0.credentialID) } ?? []
        return DemoPresentationReview(claims: claims, statuses: statuses, mockPayment: payment) {
            try await self.submit(disclosures, payment?.revision, ids, statuses)
        }
    }

    private func submit(_ selectedDisclosureOptions: [PresentationDisclosureSelection], _ paymentConsentRevision: String?,
                        _ ids: Set<String>, _ reviewed: [CredentialStatusRecord]) async throws -> PresentationResult {
        if let error = nextSubmissionError { nextSubmissionError = nil; throw error }
        let current = statusSnapshot?.credentials.filter { ids.contains($0.credentialID) } ?? []
        func revisions(_ records: [CredentialStatusRecord]) -> [String: String] {
            Dictionary(uniqueKeysWithValues: records.map { ($0.credentialID, $0.value.presentation.advisoryRevision) })
        }
        guard revisions(current) == revisions(reviewed) else { throw WalletError.credentialStatusReviewChanged }
        submittedClaimSelections.append(selectedDisclosureOptions)
        submittedPaymentConsentRevisions.append(paymentConsentRevision)
        try await delayOperation()
        return .acknowledged(verifierResponseJSON: "{}")
    }

    func rejectPresentation(previewHandle: PresentationPreviewHandle) async throws -> PresentationResult {
        try await delayOperation()
        rejectedPresentationPreviewHandles.append(previewHandle)
        return rejectionResult
    }

    func discardPresentationPreview(_ previewHandle: PresentationPreviewHandle) async throws {
        discardedPresentationPreviewHandles.append(previewHandle)
    }

    func deleteCredential(id: String) async throws -> Bool {
        let remaining = storedCredentials.filter { $0.id != id }
        let removed = remaining.count != storedCredentials.count
        storedCredentials = remaining
        return removed
    }

    func deleteLocalData() async throws {
        if deleteLocalDataDelayNanoseconds > 0 {
            try await Task.sleep(nanoseconds: deleteLocalDataDelayNanoseconds)
        }
        if let deleteLocalDataError {
            throw deleteLocalDataError
        }
        storedCredentials = []
    }

    func credentialStatusSnapshot() async throws -> CredentialStatusSnapshot? { statusSnapshotReads += 1; return statusSnapshot }
    func credentialStatusUpdates() async throws -> AsyncThrowingStream<CredentialStatusSnapshot, Error> {
        let id = UUID()
        return AsyncThrowingStream(bufferingPolicy: .bufferingNewest(1)) { continuation in
            statusCollectors[id] = continuation
            if let statusSnapshot { continuation.yield(statusSnapshot) }
            continuation.onTermination = { [weak self] _ in Task { await self?.removeStatusCollector(id) } }
        }
    }
    private func finishIssuance(_ sessionID: IssuanceSessionID) async throws -> IssuanceOutcome {
        try await delayOperation()
        if dismissSigningOnce {
            dismissSigningOnce = false
            return .failed(sessionID: sessionID,
                error: .init(code: .crypto, message: "Signing approval was not completed.",
                    targetFailure: .init(target: .init(configurationID: "ExampleCredential", credentialIdentifier: "record-1"),
                                         stage: .proof, notAttempted: [.init(configurationID: "ExampleCredential", credentialIdentifier: "record-2")]),
                    retry: .signing),
                stored: [], deferredCredentials: [])
        }
        #if DEBUG
        if receiptRefreshSignal != nil {
            storedCredentials = [receiptCredential(named: "Ada")]
            return .deferred(sessionID: sessionID, stored: storedCredentials.map { .init(id: $0.id) }, credentials: [pendingReceipt])
        }
        #endif
        if revokeWalletUnitAfterIssuance, !storedCredentials.isEmpty {
            return .failed(sessionID: sessionID,
                error: .init(code: .walletUnitRevoked, message: "private provider diagnostic"),
                stored: [], deferredCredentials: [])
        }
        storedCredentials = [mdocMetadata ? Self.photoIDCredential : sampleCredential]
        return .stored(sessionID: sessionID, stored: storedCredentials.map { .init(id: $0.id) })
    }

    private func removeStatusCollector(_ id: UUID) { statusCollectors.removeValue(forKey: id) }
    func setCredentialStatusSnapshot(_ snapshot: CredentialStatusSnapshot) {
        statusSnapshot = snapshot
        for continuation in statusCollectors.values { continuation.yield(snapshot) }
    }
    #if DEBUG
    func acknowledgeCredentialStatusNotice(credentialID: String, version: String) async throws {
        guard let snapshot = statusSnapshot else { return }
        setCredentialStatusSnapshot(CredentialStatusSnapshot(
            evaluatedAt: snapshot.evaluatedAt,
            credentials: snapshot.credentials,
            refreshingCredentialIDs: snapshot.refreshingCredentialIDs,
            nextRefreshAt: snapshot.nextRefreshAt,
            pendingNotices: snapshot.pendingNotices.filter { $0.credentialID != credentialID || $0.version != version }
        ))
    }
    #endif

    func failCredentialStatusObservation() {
        for continuation in statusCollectors.values {
            continuation.finish(throwing: NSError(domain: "MockWalletStatusRead", code: 1))
        }
    }

    func reconcileBackgroundStatus(automaticChecks: Bool, resumePaused: Bool) async throws -> CredentialStatusMaintenanceEnrollment? {
        try await reconcileStatus(automaticChecks, resumePaused)
    }

    func refreshCredentialStatuses(ids: [String]?, force: Bool) async throws -> [CredentialStatusRefreshResult] {
        statusRefreshCalls += 1
        await statusRefreshWait?()
        try await delayOperation()
        if statusRefreshFails { throw NSError(domain: "MockWalletStatusTransport", code: 1) }
        return statusRefreshResults
    }
    func setStatusRefreshResults(_ results: [CredentialStatusRefreshResult], fails: Bool = false, waitFor: (@Sendable () async -> Void)? = nil) {
        statusRefreshResults = results; statusRefreshFails = fails; statusRefreshWait = waitFor
    }

    private func delayOperation() async throws {
        guard operationDelayNanoseconds > 0 else { return }
        try await Task.sleep(nanoseconds: operationDelayNanoseconds)
    }

    private func previewRequest(signed: Bool, differentDestination: Bool) throws -> PresentationRequest {
        try PresentationRequest(
            clientID: signed ? "x509_san_dns:verifier.example" : verifierClientID,
            requestAuthentication: signed
                ? .authenticated(compactRequestObject: "mock", algorithm: "ES256", keyID: nil, clientIdentificationMethod: .x509SanDNS)
                : .unauthenticated,
            nonce: "nonce-456",
            responseEncryption: responseEncryption,
            responseURI: URL(string: differentDestination
                ? "https://response.processor.example:8443/wallet/presentation/receive?transaction=partner%2Fsession"
                : "https://verifier.example/response")!,
            verifierMetadata: verifierName.map {
                VerifierMetadata(
                    display: MetadataDisplay(
                        name: $0,
                        locale: "en",
                        logoURI: nil,
                        logoAltText: nil
                    ),
                    clientURI: "https://verifier.example",
                    policyURI: "https://verifier.example/privacy",
                    termsOfServiceURI: "https://verifier.example/terms"
                )
            },
            state: "state-123",
            transactionData: paymentTransaction
        )
    }

    private var verifierClientID: String {
        switch verifierStyle {
        case .named: return "https://verifier.example/client"
        case .did: return Self.didClientID
        }
    }

    private var responseEncryption: PresentationResponseEncryption {
        guard responseEncryptionRequired else { return .notRequired }
        return .required(
            ResponseEncryptionDetails(
                keyManagementAlgorithm: "ECDH-ES",
                contentEncryptionAlgorithm: "A256GCM",
                verifierKeyID: "verifier-key-1",
                verifierKeyThumbprint: "thumbprint-1"
            )
        )
    }

    private var verifierName: String? {
        switch verifierStyle {
        case .named: return "Example Verifier"
        case .did: return nil
        }
    }

    private static let didClientID = "decentralized_identifier:did:jwk:abc"

    private static let scaPaymentTransaction = try! PresentationTransactionData(
        type: "urn:eudi:sca:payment:1", displayName: "Payment", credentialQueryIDs: ["pid"],
        rawJSON: #"{"type":"urn:eudi:sca:payment:1","credential_ids":["pid"],"payload":{"amount":"11.56","currency":"EUR"}}"#,
        detailsJSON: #"{"payload":{"amount":"11.56","currency":"EUR"}}"#
    )

    private static let paymentAuthorizationTransactionData = try! PresentationTransactionData(
        type: "org.waltid.transaction-data.payment-authorization",
        displayName: "Payment Authorization",
        credentialQueryIDs: ["pid"],
        rawJSON: """
        {
          "type": "org.waltid.transaction-data.payment-authorization",
          "credential_ids": ["pid"],
          "transaction_data_hashes_alg": ["sha-256"],
          "amount": "129.90",
          "currency": "EUR",
          "payee": "Example Merchant"
        }
        """,
        detailsJSON: """
        {
          "amount": "129.90",
          "currency": "EUR",
          "payee": "Example Merchant"
        }
        """
    )

    private func sampleClaims(for selection: PresentationSelection) throws -> ReviewedPresentationClaims {
        let options = duplicatePresentationOptions ? try makeDuplicateOptions() : [try makeDefaultOption()]
        let contributions = try selection.credentials.map { selected in
            guard let option = options.first(where: { $0.selection == selected }) else {
                throw WalletError.invalidInput("Unknown sample credential")
            }
            if option.credential.format == "mso_mdoc" {
                func location(_ path: String, field: String? = nil, retain: Bool? = nil) -> PresentationClaimLocation {
                    .init(sourcePathJSON: path, receivedPathJSON: path,
                          sharedBy: field.map { ["\"org.iso.23220.1\".\"\($0)\""] } ?? [],
                          alwaysCarried: false, intentToRetain: retain)
                }
                return PresentationCredentialClaims(queryID: selected.queryID, credentialID: selected.credentialID,
                    format: option.credential.format,
                    claimsJSON: #"{"org.iso.23220.1":{"given_name":"Erika","family_name":"Mustermann"}}"#,
                    wholeCredential: false, locations: [
                        location("[]"), location(#"["org.iso.23220.1"]"#),
                        location(#"["org.iso.23220.1","given_name"]"#, field: "given_name", retain: true),
                        location(#"["org.iso.23220.1","family_name"]"#, field: "family_name", retain: false),
                    ])
            }
            var values: [String: Any] = [:]
            var locations = [PresentationClaimLocation(sourcePathJSON: "[]", receivedPathJSON: "[]",
                                                       sharedBy: [], alwaysCarried: false)]
            for claim in option.disclosures {
                let choice = PresentationDisclosureSelection(queryID: selected.queryID, credentialID: selected.credentialID, path: claim.path)
                guard claim.required || (selection.disclosures?.contains(choice) ?? claim.requested) else { continue }
                let field = String(claim.path.dropFirst(2))
                let path = String(decoding: try JSONEncoder().encode([field]), as: UTF8.self)
                values[field] = try JSONSerialization.jsonObject(with: Data(claim.valueJSON.utf8), options: .fragmentsAllowed)
                locations.append(.init(sourcePathJSON: path, receivedPathJSON: path, sharedBy: [claim.path], alwaysCarried: false))
            }
            let data = try JSONSerialization.data(withJSONObject: values, options: .sortedKeys)
            return PresentationCredentialClaims(queryID: selected.queryID, credentialID: selected.credentialID,
                format: option.credential.format, claimsJSON: String(decoding: data, as: UTF8.self), wholeCredential: false, locations: locations)
        }
        return ReviewedPresentationClaims(credentials: contributions, idTokenSubject: idTokenSubject)
    }

    private func makeDefaultOption() throws -> PresentationCredentialOption {
        if mdocMetadata {
            return try PresentationCredentialOption(queryID: "pid", credential: CredentialSummary(Self.photoIDCredential),
                disclosures: [
                    .init(path: #""org.iso.23220.1"."given_name""#, valueJSON: #""Erika""#, disposition: .requiredSelective),
                    .init(path: #""org.iso.23220.1"."family_name""#, valueJSON: #""Mustermann""#, disposition: .requiredSelective),
                ])
        }
        var disclosures = [
            PresentationDisclosure(
                path: "$.given_name",
                valueJSON: "\"Ada\"",
                disposition: .requiredSelective,
                name: "given_name",
                displayValue: "Ada"
            )
        ]
        if let samplePortraitDisclosureValueJSON {
            disclosures.append(PresentationDisclosure(
                path: "$.portrait",
                valueJSON: samplePortraitDisclosureValueJSON,
                disposition: .selectable
            ))
        }
        return try PresentationCredentialOption(
            queryID: "pid", credential: CredentialSummary(sampleCredential),
            disclosures: disclosures
        )
    }

    private func makeDuplicateOptions() throws -> [PresentationCredentialOption] {
        [
            try PresentationCredentialOption(queryID: "identity", credential: CredentialSummary(sampleCredential), disclosures: [
                PresentationDisclosure(
                    path: "$.given_name",
                    valueJSON: "\"Ada\"",
                    disposition: .requiredSelective,
                    name: "Identity disclosure",
                    displayValue: "Ada"
                )
            ]),
            try PresentationCredentialOption(queryID: "age", credential: CredentialSummary(sampleCredential), disclosures: [
                PresentationDisclosure(
                    path: "$.age_over_18",
                    valueJSON: "\"Over 18\"",
                    disposition: .requiredSelective,
                    name: "Age disclosure",
                    displayValue: "Over 18"
                )
            ])
        ]
    }

    private var sampleCredential: Credential {
        Credential(
            id: "cred-1",
            format: "dc+sd-jwt",
            credentialDataJSON: sampleCredentialDataJSON ?? Self.defaultSampleCredentialDataJSON,
            issuer: "Example Issuer",
            subject: nil,
            label: "Example Credential",
            addedAt: ISO8601DateFormatter().date(from: "2026-07-09T12:00:00Z")
        )
    }

    private static let defaultSampleCredentialDataJSON = """
    {
      "vct": "https://issuer.example/credential-types/mobile-driving-licence",
      "given_name": "Ada",
      "age_over_18": true,
      "family_name": "Lovelace",
      "valid_to": 1781654400,
      "resident_address": {
        "street_address": "Main Street 1",
        "locality": "Vienna"
      }
    }
    """

    private static let photoIDCredential = Credential(
        id: "photo-id-1",
        format: "mso_mdoc",
        credentialDataJSON: """
        {
          "org.iso.23220.1": {
            "given_name": "Erika",
            "family_name": "Mustermann",
            "age_over_18": true,
            "age_over_62": null,
            "age_over_65": false
          },
          "org.iso.23220.dtc.1": {
            "dtc_version": "1.0",
            "dtc_sod": [1, 2, 3],
            "dtc_dg1": [1, 2, 3, 4],
            "dtc_dg2": null
          }
        }
        """,
        issuer: "Example Issuer",
        subject: nil,
        label: "Photo ID",
        addedAt: ISO8601DateFormatter().date(from: "2026-07-09T12:00:00Z")
    )
}
