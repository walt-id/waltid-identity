import Foundation
import CryptoKit
import Combine
import UIKit
import WalletDemoIdentityDocumentSupport
import WalletDemoKeyAttestation
import WalletDemoSharingUI
import WalletSDK
import WalletDemoBackgroundStatus
import WalletSDKKeychainRecovery

enum WalletTab: Hashable {
    case credentials
    case receive
    case present
}

enum WalletStatusKind: Hashable {
    case busy
    case info
    case success
    case error
}

private struct WalletStatusBannerModel {
    let message: String
    let kind: WalletStatusKind
    let occurrenceId: UInt64

    var key: String { "\(kind):\(message):\(occurrenceId)" }
}

private enum WalletStatusText {
    static let startingWallet = "Starting wallet..."
    static let walletReady = "Wallet ready"
    static let resolvingCredentialOffer = "Resolving credential offer..."
    static let reviewCredentialOffer = "Review credential offer"
    static let credentialOfferDeclined = "Credential offer declined"
    static let decliningSigning = "Declining signing..."
    static let declineSigningFailed = "Could not decline signing"
    static let receivingCredential = "Receiving credential..."
    static let resolvingPresentation = "Resolving presentation..."
    static let presentingCredential = "Presenting credential..."
    static let decliningPresentation = "Declining presentation..."
    static let bootstrappingWallet = "Bootstrapping wallet..."
    static let reviewPresentationRequest = "Review presentation request"
    static let reviewPresentationError = "Review presentation error"
    static let presentationSent = "Presentation sent"
    static let verifierNotified = "Verifier notified"
    static let presentationReviewCancelled = "Presentation review cancelled"
    static let presentationRejected = "Presentation rejected"
    static let receiveFailed = "Receive failed"
    static let previewFailed = "Preview failed"
    static let presentFailed = "Present failed"
    static let rejectFailed = "Reject failed"
    static let presentationContinuationFailed = "Could not deliver the verifier response"
    static let bootstrapFailed = "Bootstrap failed"
    static let resetWalletFailed = "Reset wallet failed"
    static let signingProtectionChangeFailed = "Signing protection change failed"
    static let deleteCredentialFailed = "Delete credential failed"
    static let invalidOfferURL = "invalid offer URL"
    static let invalidRequestURL = "invalid request URL"
    static let selectCredentialForEveryRequest = "select a credential for every requested credential"
    static let biometricUnlockNotAuthorized = "Biometric unlock was not authorized. Use the PIN instead."
    static let receivedCredentialsUnavailable = "received credentials are not available locally"
    static let transactionDataProfilesUnavailable = "Transaction data profiles could not be loaded; transaction-data presentation requests will be rejected."

    static func receivedCredentials(_ count: Int) -> String {
        "Received \(count) credential(s)"
    }

    static func issuanceProgress(saved: Int, pending: Int, notAttempted: Int? = nil) -> String {
        let progress = "Saved credentials: \(saved). Pending targets: \(pending)."
        guard let notAttempted else { return progress }
        return progress + " Failed targets: 1. Not attempted: \(notAttempted)."
    }

    static func issuanceFailure(_ error: IssuanceFailure, saved: Int, pending: Int) -> String {
        guard saved > 0 || pending > 0 || error.targetFailure != nil else { return error.message }
        return error.message + "\n" + issuanceProgress(saved: saved, pending: pending,
            notAttempted: error.targetFailure?.notAttempted.count)
    }

    // The same status goes to NSLog. Never interpolate offer URLs or transport diagnostics.
    static func offerFailure(_ error: Error) -> String {
        switch error {
        case WalletError.invalidInput:
            return String(localized: "Could not read this credential offer. Check the link with the issuer.")
        case WalletError.databaseKeyMissing, WalletError.databaseUnlockFailed, WalletError.unsupportedDatabaseVersion,
             WalletError.encryptionConfigurationFailed, WalletError.storage, WalletError.storageInUse:
            return String(localized: "Wallet storage is unavailable. Try opening the offer again later.")
        default:
            return String(localized: "Could not open this credential offer. Try again or contact the issuer.")
        }
    }

    static func failure(_ prefix: String, _ reason: String) -> String {
        "\(prefix): \(reason)"
    }

    static func safeFailureMessage(_ error: Error) -> String {
        if error is ReviewedOfferUnavailable { return "The offer is no longer available." }
        if error is SigningProtectionMismatch { return "Reprovisioned wallet did not apply the selected signing protection." }
        return (error as? WalletError)?.localizedDescription ?? "The wallet operation could not be completed."
    }

    static func failure(_ prefix: String, _ error: Error) -> String {
        failure(prefix, safeFailureMessage(error))
    }
}

private struct SigningProtectionMismatch: Error {}

@MainActor
class WalletViewModel: ObservableObject {
    let proximityPresentation: ProximityPresentationViewModel
    let readerTrustSettings: DemoReaderTrustSettingsController
    @Published var identityScreen: WalletIdentityScreenModel?
    let providerStore: DemoProviderStore?
    @Published private(set) var credentialStatuses: [String: CredentialStatus] = [:]
    @Published private(set) var credentialStatusReadState = CredentialStatusReadState.loading
    var credentialStatusAvailable: Bool { credentialStatusReadState == .available }
    private var credentialStatusStoreIndices: [String: Int] = [:]
    @Published private(set) var refreshingCredentialIDs: Set<String> = []
    @Published private(set) var checkingCredentialStatuses = false
    @Published private(set) var presentationStatusRefresh: PresentationStatusRefresh?
    @Published var credentialStatusSummary: CredentialStatusRefreshSummary?
    @Published private(set) var credentialStatusBatchError: String?
    @Published var credentialStatusError: String?
    @Published private(set) var walletStatusNotices: [PendingCredentialStatusNotice] = []
    @Published var statusNotificationOpened = false
    @Published var automaticCredentialStatusChecks = true {
        didSet {
            UserDefaults.standard.set(automaticCredentialStatusChecks, forKey: statusPreferenceKey)
            if automaticCredentialStatusChecks {
                checkCredentialStatuses(force: false)
            } else {
                credentialStatusTimer?.cancel()
                if credentialStatusRefreshIsAutomatic { credentialStatusRefreshTask?.cancel() }
            }
        }
    }
    @Published private(set) var backgroundStatusChecks: Bool?
    @Published private(set) var savingBackgroundStatus = false
    @Published private(set) var backgroundStatusSaveFailed = false
    @Published private(set) var backgroundStatusSchedulingAvailable = false
    let backgroundStatusScheduler: WalletDemoBackgroundStatusScheduler?
    private var backgroundStatusTask: Task<Void, Never>?

    private var statusPreferenceKey = "wallet.status.automatic"
    @Published private var applicationForeground = true
    private let statusNow: @MainActor () -> Date
    private let statusSleep: @MainActor (TimeInterval) async throws -> Void
    private var credentialStatusGeneration = 0
    @Published private var reconciledStatusGeneration: Int?
    private var credentialStatusTimer: Task<Void, Never>?
    private var nextCredentialStatusRefreshAt: Date?
    private var lastAutomaticStatusCheckAt: Date?
    private var automaticallyCheckedInventory: Set<String>?
    private var credentialStatusObservationTask: Task<Void, Never>?
    private var credentialStatusRefreshTask: Task<Void, Never>?
    private var credentialStatusRefreshIsAutomatic = false
    private var credentialStatusRefreshID: UUID?
    private struct StatusReviewOwner: Equatable {
        let handle: PresentationPreviewHandle
        let navigationKey: Int
        let generation: Int
    }
    private var statusReviewOwner: StatusReviewOwner?
    @Published var isReady = false { didSet { if isReady { startCredentialStatusObservation() } else { cancelCredentialStatusWork() } } }
    @Published var did: String?
    @Published var keyID = ""
    @Published var publicJWK = ""
    private(set) var credentialRevision: UInt = 0
    @Published var credentials: [CredentialSummary] = [] {
        didSet {
            credentialRevision &+= 1
            scheduleCredentialStatusCheck()
        }
    }
    @Published var statusMessage = WalletStatusText.startingWallet
    @Published var isLoading = false { didSet { if !isLoading { scheduleCredentialStatusCheck() } } }
    @Published var isError = false
    @Published private(set) var signingProtectionMode: WalletDemoSigningProtectionMode
    @Published var selectedSigningProtection: WalletDemoSigningProtection
    @Published private(set) var appliedSigningProtection: WalletDemoSigningProtection?
    @Published private(set) var pendingSigningProtectionChange: WalletDemoSigningProtection?
    @Published private(set) var signingProtectionReprovisionTarget: WalletDemoSigningProtection?
    @Published private(set) var isChangingSigningProtection = false
    @Published var signingProtectionError: String?
    @Published private(set) var biometricSigningAvailability: WalletDemoSigningProtectionAvailability? = nil
    @Published private(set) var signingProtectionWarning: String? = nil
    @Published var offerUrl = "" {
        didSet {
            guard offerUrl != oldValue else { return }
            receiveTask?.cancel()
            cancelIssuanceIfPresent()
            txCode = ""
            offerPreview = nil
        }
    }
    @Published var txCode = ""
    @Published var presentationRequestUrl = ""
    @Published private(set) var presentationPreviewResult: PresentationPreviewResult? {
        didSet {
            if let owner = statusReviewOwner, !isCurrentStatusReview(owner) { cancelReviewStatusRefresh(owner) }
            presentationReviewTask?.cancel()
            paymentReview = .notRequired
            claimReview = .loading()
            retainedPresentationReview = nil
            if presentationPreviewResult == nil { scheduleCredentialStatusCheck() }
        }
    }
    @Published var selectedPresentationCredentialOptions: Set<PresentationCredentialSelection> = []
    @Published var selectedPresentationDisclosureOptions: Set<PresentationDisclosureSelection> = []
    @Published var externalFlow: WalletExternalFlow?
    @Published var incomingLinkNotice: String?
    @Published private(set) var flowIsCommitting = false
    @Published var selectedTab: WalletTab = .credentials {
        didSet { if selectedTab != oldValue { scheduleCredentialStatusCheck() } }
    }
    @Published var issuanceCopyCounts: [String: Int] = [:]
    @Published var offerPreview: IssuanceOfferPreview?
    @Published private(set) var authorizationRequestURL: URL?
    @Published var deferredCredentials: [DeferredCredential] = []
    @Published var issuanceReceipt: IssuanceResultSummary?
    @Published var lastReceivedCredentialIDs: [String] = []
    @Published var receiveCompleted = false
    @Published var presentationCompleted = false
    @Published var receiveNavigationResetKey = 0
    @Published var presentationNavigationResetKey = 0 {
        didSet { if let owner = statusReviewOwner, !isCurrentStatusReview(owner) { cancelReviewStatusRefresh(owner) } }
    }
    @Published var inputFocusResetKey = 0
    @Published var transactionDataProfilesWarning: String?
    @Published var statusExpanded = false
    let access: WalletAccessController
    private var accessObservation: AnyCancellable?
    var auth: WalletAuthState { get { access.auth } set { access.auth = newValue } }
    var pin: String { get { access.pin } set { access.pin = newValue } }
    var pinConfirmation: String { get { access.confirmation } set { access.confirmation = newValue } }
    var pinSetupStep: PinSetupStep { access.step }
    var biometricSigningRecoveryAvailability: DemoBiometricAvailability {
        biometricSigningAvailability?.recoveryAvailability(unlock: access.biometricAvailability) ?? .unavailable
    }
    var isBiometricUnlockAvailable: Bool { access.biometricAvailable }
    @Published var proximityTransportProfile: WalletDemoProximityTransportProfile =
        DemoSharingSettings.proximityTransportProfile(
            appGroupIdentifier: IdentityDocumentSharedConfiguration.appGroupIdentifier
        ) {
            didSet {
                DemoSharingSettings.setProximityTransportProfile(
                    proximityTransportProfile,
                    appGroupIdentifier: IdentityDocumentSharedConfiguration.appGroupIdentifier
                )
                proximityPresentation.refreshPreferences()
            }
        }
    @Published var proximityApprovalMode: WalletDemoProximityApprovalMode = DemoSharingSettings.proximityApprovalMode(
        appGroupIdentifier: IdentityDocumentSharedConfiguration.appGroupIdentifier
    ) {
        didSet {
            DemoSharingSettings.setProximityApprovalMode(proximityApprovalMode,
                appGroupIdentifier: IdentityDocumentSharedConfiguration.appGroupIdentifier)
            proximityPresentation.refreshPreferences()
        }
    }
    var pinError: String? { access.pinError }
    var isAuthenticating: Bool { access.isBusy }
    private(set) var presentationDeliveryDeadline: Date?
    @Published private(set) var pendingPresentationContinuationURL: URL?
    @Published private(set) var pendingPresentationFormPostHTML: String?
    private var statusTab: WalletTab?
    private var statusOccurrenceId: UInt64 = 0
    private var statusDismissedKey: String?
    private var statusHideTask: Task<Void, Never>?
    private var receiveTask: Task<Void, Never>?
    private let browserAuthorizationKey: String
    private var pendingAuthorizationID: IssuanceAuthorizationID? {
        get { UserDefaults.standard.string(forKey: browserAuthorizationKey).flatMap(IssuanceAuthorizationID.init(rawValue:)) }
        set { UserDefaults.standard.set(newValue?.rawValue, forKey: browserAuthorizationKey) }
    }
    private var queuedAuthorizationCallback: URL?
    @Published private var signingReview: IssuanceOutcome?
    var signingTargets: [IssuanceCredentialTarget] {
        guard case let .failed(_, failure, _, _) = signingReview, let targets = failure.targetFailure else { return [] }
        return [targets.target] + targets.notAttempted
    }
    var awaitingSigning: Bool { signingReview != nil }
    // Submitted grants may have delivered credentials before the result reaches the UI.
    private var issuanceSubmitted = false
    @Published private(set) var selectionLocked = false
    private var issuanceSession: ReviewedIssuanceOffer? {
        didSet {
            selectionLocked = false
            signingReview = nil
            issuanceSubmitted = false
        }
    }
    private var pendingPresentationSuccessMessage: String?
    private var presentationTask: Task<Void, Never>?
    private var presentationReviewTask: Task<Void, Never>?
    @Published var paymentReview: PaymentReviewState = .notRequired
    @Published private(set) var retainedPresentationReview: DemoPresentationReview?
    @Published private(set) var claimReview: ClaimReviewState = .loading()
    private var biometricSigningAvailabilityTask: Task<Void, Never>?
    private var foregroundSequence = 0
    private var lastWarnedForegroundSequence: Int?

    var presentationPreview: PresentationPreview? {
        if case .ready(let preview)? = presentationPreviewResult { return preview }
        return nil
    }

    var presentationError: PresentationPreviewError? {
        if case .invalid(let error)? = presentationPreviewResult { return error }
        return nil
    }

    var receiveUrlEntryEnabled: Bool {
        !isLoading && offerPreview == nil
    }

    var receiveActionEnabled: Bool {
        isReady &&
            !offerUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            receiveUrlEntryEnabled
    }

    var offerReviewEnabled: Bool {
        !isLoading && offerPreview != nil
    }

    var acceptOfferEnabled: Bool {
        if awaitingSigning { return offerReviewEnabled }
        return offerReviewEnabled && hasValidTransactionCode &&
            (offerPreview?.credentials.contains { (issuanceCopyCounts[$0.configurationID] ?? 1) > 0 } ?? false)
    }

    private var hasValidTransactionCode: Bool {
        guard let requirement = offerPreview?.transactionCode else { return true }
        let normalizedCode = normalizedTransactionCode(txCode, requirement: requirement)
        guard !normalizedCode.isEmpty else { return false }
        guard let length = requirement.length else { return true }
        return normalizedCode.count == length
    }

    func credential(id: String) async throws -> Credential? {
        try await walletClient.credential(id: id)
    }

    var receivedCredentials: [CredentialSummary] {
        var credentialsByID: [String: CredentialSummary] = [:]
        credentials.forEach { credential in
            credentialsByID[credential.id] = credential
        }
        return lastReceivedCredentialIDs.compactMap { credentialsByID[$0] }
    }

    var missingReceivedCredentialIDs: Set<String> {
        let available = Set(credentials.map(\.id))
        return Set(lastReceivedCredentialIDs).subtracting(available)
    }

    var receivedDetailsUnavailable: Bool { issuanceReceipt?.detailsError != nil || !missingReceivedCredentialIDs.isEmpty }

    var issuanceReceiptComplete: Bool {
        issuanceReceipt?.problem == nil && issuanceReceipt?.pendingIDs.isEmpty == true &&
            !lastReceivedCredentialIDs.isEmpty && !receivedDetailsUnavailable
    }

    var presentationUrlEntryEnabled: Bool {
        !isLoading && presentationPreviewResult == nil
    }

    var presentationPreviewActionEnabled: Bool {
        isReady &&
            !presentationRequestUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            presentationUrlEntryEnabled
    }

    var presentationReviewEnabled: Bool {
        applicationForeground && isReady && auth == .unlocked && !isLoading && presentationPreviewResult != nil
    }

    /// The review the shared SwiftUI surface renders for a ready OpenID4VP preview.
    var presentationSharingReview: SharingReviewModel? {
        presentationPreview?.sharingReview()
    }

    /// Credentials and disclosures the user has chosen so far.
    var presentationSharingSelection: SharingSelection {
        SharingSelection(
            credentials: selectedPresentationCredentialOptions,
            disclosures: selectedPresentationDisclosureOptions
        )
    }

    var presentationCredentialSelectionComplete: Bool {
        presentationSharingReview?.hasCompleteCredentialSelection(selectedPresentationCredentialOptions) == true
    }

    func statusMessage(for tab: WalletTab) -> String {
        statusApplies(to: tab) ? statusMessage : fallbackStatusMessage(for: tab)
    }

    func statusIsLoading(for tab: WalletTab) -> Bool {
        isLoading && statusApplies(to: tab)
    }

    func statusIsError(for tab: WalletTab) -> Bool {
        isError && statusApplies(to: tab)
    }

    func isStatusVisible(for tab: WalletTab) -> Bool {
        guard let banner = statusBanner(for: tab) else { return false }
        return statusDismissedKey != banner.key
    }

    func statusKind(for tab: WalletTab) -> WalletStatusKind? {
        statusBanner(for: tab)?.kind
    }

    func dismissStatus() {
        guard let banner = statusBanner(for: selectedTab) else { return }
        guard banner.kind == .success || banner.kind == .error else { return }
        statusHideTask?.cancel()
        statusDismissedKey = banner.key
        statusExpanded = false
    }

    func toggleStatusExpanded() {
        guard statusBanner(for: selectedTab)?.kind == .error, isStatusVisible(for: selectedTab) else { return }
        statusExpanded.toggle()
    }

    func deleteCredential(id: String) {
        Task {
            do {
                let removed = try await walletClient.deleteCredential(id: id)
                guard removed else { return }
                credentials = try await walletClient.credentialSummaries()
                reconcileIdentityDocumentRegistrations()
                if presentationPreviewResult != nil {
                    discardPresentationPreviewIfPresent()
                    presentationPreviewResult = nil
                    selectedPresentationCredentialOptions = []
                    selectedPresentationDisclosureOptions = []
                    presentationCompleted = false
                    presentationNavigationResetKey += 1
                }
            } catch {
                setError(WalletStatusText.failure(WalletStatusText.deleteCredentialFailed, error), tab: selectedTab)
            }
        }
    }

    enum ResetState: Equatable {
        case resetting
        case failed(String)
    }

    @Published private(set) var resetState: ResetState?

    func resetWallet() {
        guard resetState != .resetting else { return }
        let resuming = resetState != nil || providerStore?.isResetting == true
        resetState = .resetting
        access.cancelAttempt()
        receiveTask?.cancel()
        presentationReviewTask?.cancel()
        presentationTask?.cancel()
        cancelIssuanceIfPresent()
        discardPresentationPreviewIfPresent()
        clearPendingPresentationContinuation()
        Task {
            cancelActiveWalletOperations()
            do {
                await proximityPresentation.closeAndAwait()
                try providerStore?.setResetting(true)
                do {
                    try await deleteWalletAndReconcileBackground()
                } catch WalletError.storageInUse(let reason) where !resuming {
                    // This attempt changed nothing. An earlier interrupted reset may have removed keys.
                    try providerStore?.setResetting(false)
                    resetState = nil
                    setError(WalletStatusText.failure(WalletStatusText.resetWalletFailed, reason))
                    return
                }
                if let providerStore {
                    try providerStore.finishReset(clearPin: access.reset)
                } else {
                    try access.reset()
                }
                identityScreen = nil
                clearWalletState()
                resetState = nil
                refreshBiometricSigningAvailability()
                reconcileIdentityDocumentRegistrations()
            } catch {
                // Cleanup may have removed keys before failing. Keep reset available, but do not
                // present the old identity and credentials as a usable wallet.
                identityScreen = nil
                clearWalletState()
                let message = WalletStatusText.failure(WalletStatusText.resetWalletFailed, error)
                resetState = .failed(message)
                setError(message)
            }
        }
    }

    var credentialStatusUIContext: CredentialStatusUIContext {
        CredentialStatusUIContext(values: credentialStatuses, refreshing: refreshingCredentialIDs,
            check: { [weak self] id in self?.checkCredentialStatuses(ids: [id]) },
            storeIndices: credentialStatusStoreIndices, readState: credentialStatusReadState,
            contextKey: StatusContextKey(owner: ObjectIdentifier(self), generation: credentialStatusGeneration),
            checking: checkingCredentialStatuses)
    }

    deinit {
        credentialStatusTimer?.cancel()
        credentialStatusObservationTask?.cancel()
        credentialStatusRefreshTask?.cancel()
    }

    func setAutomaticCredentialStatusChecks(_ enabled: Bool) {
        guard backgroundStatusScheduler != nil else {
            automaticCredentialStatusChecks = enabled
            return
        }
        let generation = credentialStatusGeneration
        changeBackgroundStatus { model in
            model.reconciledStatusGeneration = nil
            if enabled { model.automaticCredentialStatusChecks = true }
            let enrollment = try await model.walletClient.reconcileBackgroundStatus(automaticChecks: enabled, resumePaused: enabled)
            if !enabled { model.automaticCredentialStatusChecks = false }
            model.reconciledStatusGeneration = generation
            if enabled { model.checkCredentialStatuses(force: false) }
            model.publishBackgroundStatus(enrollment)
        }
    }

    func setBackgroundCredentialStatusChecks(_ enabled: Bool) {
        guard automaticCredentialStatusChecks, backgroundStatusChecks != nil, !enabled || backgroundStatusSchedulingAvailable else { return }
        changeBackgroundStatus { model in
            model.publishBackgroundStatus(try await model.walletClient.setBackgroundStatusPreference(enabled ? .enabled : .off))
        }
    }

    private func changeBackgroundStatus(_ update: @escaping @MainActor (WalletViewModel) async throws -> Void) {
        guard backgroundStatusScheduler != nil, backgroundStatusTask == nil, isReady, auth == .unlocked else { return }
        let generation = credentialStatusGeneration
        savingBackgroundStatus = true
        backgroundStatusSaveFailed = false
        backgroundStatusTask = Task { [weak self] in
            guard let self else { return }
            defer {
                savingBackgroundStatus = false
                backgroundStatusTask = nil
                // A resume during a settings write or earlier recovery needs its own local read.
                if credentialStatusGeneration != generation && credentialStatusObservationTask != nil {
                    reconcileBackgroundStatusEnrollment()
                }
            }
            do { try await update(self) }
            catch is CancellationError {}
            catch { backgroundStatusSaveFailed = true }
        }
    }

    private func reconcileBackgroundStatusEnrollment() {
        let generation = credentialStatusGeneration
        changeBackgroundStatus { model in
            let enrollment = try await model.walletClient.reconcileBackgroundStatus(
                automaticChecks: model.automaticCredentialStatusChecks, resumePaused: false
            )
            guard model.credentialStatusGeneration == generation else { return }
            if model.automaticCredentialStatusChecks, enrollment?.preference == .paused {
                model.automaticCredentialStatusChecks = false
            }
            model.reconciledStatusGeneration = generation
            model.publishBackgroundStatus(enrollment)
            model.scheduleCredentialStatusCheck()
        }
    }

    private func publishBackgroundStatus(_ enrollment: CredentialStatusMaintenanceEnrollment?) {
        backgroundStatusScheduler?.reconcile(binding: enrollment?.binding)
        backgroundStatusChecks = enrollment.map { $0.preference != .off }
        backgroundStatusSchedulingAvailable = backgroundStatusScheduler?.canSchedule == true
    }

    private func deleteWalletAndReconcileBackground() async throws {
        await backgroundStatusTask?.value
        try await walletClient.deleteLocalData()
        pendingAuthorizationID = nil
        queuedAuthorizationCallback = nil
        publishBackgroundStatus(nil)
        WalletDemoCredentialStatusNotifications.shared.clear()
    }

    func invalidateBackgroundStatusSnapshot() {
        guard applicationForeground, isReady, auth == .unlocked else { return }
        Task { [walletClient] in try? await walletClient.invalidateCredentialStatusSnapshot() }
    }

    private func startCredentialStatusObservation() {
        guard applicationForeground, isReady, auth == .unlocked, credentialStatusObservationTask == nil else { return }
        reconcileBackgroundStatusEnrollment()
        let generation = credentialStatusGeneration
        let client = walletClient
        credentialStatusObservationTask = Task { [weak self] in
            defer { if self?.credentialStatusGeneration == generation { self?.credentialStatusObservationTask = nil } }
            while !Task.isCancelled {
                do {
                    for try await snapshot in try await client.credentialStatusUpdates() {
                        try Task.checkCancellation()
                        guard let self, credentialStatusGeneration == generation else { return }
                        installCredentialStatuses(snapshot)
                    }
                    guard let self, credentialStatusGeneration == generation, !Task.isCancelled else { return }
                    if credentialStatusReadState == .loading { credentialStatusReadState = .unavailable }
                    return
                } catch is CancellationError { return } catch {
                    guard let self, credentialStatusGeneration == generation else { return }
                    credentialStatusReadState = .unavailable
                    credentialStatusError = String(localized: "Credential status is unavailable. Try checking again.")
                }
                do { try await Task.sleep(nanoseconds: 5_000_000_000) } catch { return }
            }
        }
        if backgroundStatusScheduler == nil && automaticCredentialStatusChecks { checkCredentialStatuses(force: false) }
    }

    private func cancelCredentialStatusWork() {
        credentialStatusRefreshID = nil; statusReviewOwner = nil; presentationStatusRefresh = nil
        credentialStatusReadState = credentialStatusReadState.awaitingRead
        credentialStatusTimer?.cancel(); credentialStatusTimer = nil
        credentialStatusGeneration += 1
        credentialStatusObservationTask?.cancel(); credentialStatusObservationTask = nil
        credentialStatusRefreshTask?.cancel(); credentialStatusRefreshTask = nil
        credentialStatusRefreshIsAutomatic = false
        checkingCredentialStatuses = false; refreshingCredentialIDs = []
        walletStatusNotices = []
    }

    func checkCredentialStatuses(ids: [String]? = nil, force: Bool = true) {
        startCredentialStatusRefresh(ids: ids, force: force)
    }

    var automaticStatusChecksAllowed: Bool {
        applicationForeground && isReady && auth == .unlocked && automaticCredentialStatusChecks &&
            (backgroundStatusScheduler == nil || reconciledStatusGeneration == credentialStatusGeneration) &&
            selectedTab == .credentials && externalFlow == nil && presentationPreviewResult == nil &&
            !isLoading && !proximityPresentation.active
    }

    func checkCredentialStatusOnDetails(_ credentialID: String) async {
        guard !Task.isCancelled, automaticStatusChecksAllowed else { return }
        _ = try? await walletClient.refreshCredentialStatuses(ids: [credentialID], force: false)
    }

    func handleCredentialStatusNotification() {
        statusNotificationOpened = true
        invalidateBackgroundStatusSnapshot()
    }

    func acknowledgeCredentialStatusNotice(_ notice: PendingCredentialStatusNotice) {
        let generation = credentialStatusGeneration
        Task {
            guard auth == .unlocked, generation == credentialStatusGeneration else { return }
            do {
                try await walletClient.acknowledgeCredentialStatusNotice(credentialID: notice.credentialID, version: notice.version)
            } catch {
                guard generation == credentialStatusGeneration else { return }
                credentialStatusError = String(localized: "Could not dismiss the credential status notice.")
            }
        }
    }

    func checkPresentationCredentialStatus(_ credentialID: String, handle: PresentationPreviewHandle, navigationKey: Int) {
        let owner = StatusReviewOwner(handle: handle, navigationKey: navigationKey, generation: credentialStatusGeneration)
        guard isCurrentStatusReview(owner), presentationReviewEnabled,
              presentationPreview?.credentialOptions.contains(where: { $0.credential.id == credentialID }) == true else { return }
        startCredentialStatusRefresh(ids: [credentialID], force: true, reviewOwner: owner)
    }

    func presentationStatusRefreshRendered(_ id: UUID) {
        guard presentationStatusRefresh?.id == id, presentationStatusRefresh?.phase == .awaitingRender else { return }
        presentationStatusRefresh = nil; statusReviewOwner = nil
    }

    func releasePresentationStatusRefresh(handle: PresentationPreviewHandle, navigationKey: Int) {
        cancelReviewStatusRefresh(StatusReviewOwner(handle: handle, navigationKey: navigationKey, generation: credentialStatusGeneration))
    }

    private func isCurrentStatusReview(_ owner: StatusReviewOwner) -> Bool {
        owner.handle == presentationPreview?.previewHandle && owner.navigationKey == presentationNavigationResetKey &&
            owner.generation == credentialStatusGeneration && auth == .unlocked
    }

    private func cancelReviewStatusRefresh(_ owner: StatusReviewOwner) {
        guard statusReviewOwner == owner else { return }
        credentialStatusRefreshID = nil; statusReviewOwner = nil; presentationStatusRefresh = nil
        credentialStatusRefreshTask?.cancel(); credentialStatusRefreshTask = nil
        checkingCredentialStatuses = false; refreshingCredentialIDs = []
    }

    private func startCredentialStatusRefresh(ids: [String]?, force: Bool, reviewOwner: StatusReviewOwner? = nil) {
        guard applicationForeground, isReady, auth == .unlocked, !checkingCredentialStatuses, presentationStatusRefresh == nil else { return }
        if let reviewOwner, !isCurrentStatusReview(reviewOwner) { return }
        let generation = credentialStatusGeneration
        let refreshID = UUID()
        if !force && !automaticStatusChecksAllowed { return }
        let settingsBatch = force && ids == nil
        if !force {
            lastAutomaticStatusCheckAt = statusNow()
            automaticallyCheckedInventory = Set(credentials.map(\.id))
        }
        credentialStatusTimer?.cancel(); credentialStatusTimer = nil
        checkingCredentialStatuses = true
        credentialStatusRefreshID = refreshID
        credentialStatusRefreshIsAutomatic = !force
        statusReviewOwner = reviewOwner
        if reviewOwner != nil, let credentialID = ids?.first {
            presentationStatusRefresh = PresentationStatusRefresh(id: refreshID, credentialID: credentialID, phase: .checking)
        }
        credentialStatusError = nil
        if settingsBatch { credentialStatusSummary = nil; credentialStatusBatchError = nil }
        credentialStatusRefreshTask = Task { [weak self] in
            guard let self else { return }
            defer {
                if credentialStatusGeneration == generation && credentialStatusRefreshID == refreshID {
                    checkingCredentialStatuses = false; refreshingCredentialIDs = []
                    if let reviewOwner, isCurrentStatusReview(reviewOwner), !Task.isCancelled, let credentialID = ids?.first {
                        presentationStatusRefresh = PresentationStatusRefresh(id: refreshID, credentialID: credentialID, phase: .awaitingRender)
                    } else { presentationStatusRefresh = nil; statusReviewOwner = nil }
                    scheduleCredentialStatusCheck()
                }
            }
            do {
                guard !Task.isCancelled, force || automaticStatusChecksAllowed else { return }
                let result = try await walletClient.refreshCredentialStatuses(ids: ids, force: force)
                try Task.checkCancellation()
                guard credentialStatusGeneration == generation, credentialStatusRefreshID == refreshID else { return }
                if let reviewOwner, !isCurrentStatusReview(reviewOwner) { return }
                let snapshot = try await walletClient.credentialStatusSnapshot()
                try Task.checkCancellation()
                guard credentialStatusGeneration == generation, credentialStatusRefreshID == refreshID else { return }
                if let reviewOwner, !isCurrentStatusReview(reviewOwner) { return }
                if let snapshot { installCredentialStatuses(snapshot) }
                if settingsBatch { credentialStatusSummary = CredentialStatusRefreshSummary(results: result) }
            } catch is CancellationError {} catch {
                if credentialStatusGeneration == generation && credentialStatusRefreshID == refreshID {
                    credentialStatusError = String(localized: "Could not check credential status. Previous results are retained.")
                    if settingsBatch { credentialStatusBatchError = String(localized: "Could not check statuses. Try again.") }
                }
            }
        }
    }

    private func installCredentialStatuses(_ snapshot: CredentialStatusSnapshot) {
        let context = CredentialStatusUIContext(snapshot: snapshot)
        let next = context.values
        if !credentialStatusAvailable { credentialStatusError = nil }
        credentialStatusStoreIndices = context.storeIndices
        credentialStatusReadState = .available
        nextCredentialStatusRefreshAt = snapshot.nextRefreshAt
        credentialStatuses = next
        if let review = retainedPresentationReview, presentationPreview != nil, !flowIsCommitting {
            let reviewed = Dictionary(uniqueKeysWithValues: review.statuses.map { ($0.credentialID, $0.value.presentation.advisoryRevision) })
            if selectedPresentationCredentialOptions.contains(where: { reviewed[$0.credentialID] != next[$0.credentialID]?.presentation.advisoryRevision }) {
                preparePresentationReview()
            }
        }
        refreshingCredentialIDs = snapshot.refreshingCredentialIDs
        walletStatusNotices = snapshot.pendingNotices
        if snapshot.pendingNotices.isEmpty, applicationForeground, auth == .unlocked {
            WalletDemoCredentialStatusNotifications.shared.clear()
        }
        scheduleCredentialStatusCheck()
    }

    func scheduleCredentialStatusCheck() {
        credentialStatusTimer?.cancel(); credentialStatusTimer = nil
        guard automaticStatusChecksAllowed, !checkingCredentialStatuses,
              backgroundStatusScheduler == nil || credentialStatusReadState == .available else { return }
        let inventory = Set(credentials.map(\.id))
        let due = inventory != automaticallyCheckedInventory ? statusNow() : nextCredentialStatusRefreshAt
        guard let due else { return }
        let earliest = max(due, lastAutomaticStatusCheckAt?.addingTimeInterval(30) ?? due)
        let delay = max(0, min(3_600, earliest.timeIntervalSince(statusNow())))
        let generation = credentialStatusGeneration
        let sleep = statusSleep
        credentialStatusTimer = Task { [weak self] in
            do { try await sleep(delay) } catch { return }
            guard !Task.isCancelled, let self, credentialStatusGeneration == generation else { return }
            checkCredentialStatuses(force: false)
        }
    }

    func handleApplicationEnteredBackground() {
        applicationForeground = false
        cancelCredentialStatusWork()
    }

    func lock() {
        identityScreen?.forgetDraftSession()
        cancelCredentialStatusWork()
        externalFlow = nil
        selectedTab = .credentials
        access.cancelAttempt()
        proximityPresentation.dismiss()
        receiveTask?.cancel()
        presentationReviewTask?.cancel()
        presentationTask?.cancel()
        if pendingAuthorizationID != nil { issuanceSession = nil } else { cancelIssuanceIfPresent() }
        discardPresentationPreviewIfPresent()
        offerUrl = ""
        txCode = ""
        offerPreview = nil
        presentationRequestUrl = ""
        presentationPreviewResult = nil
        selectedPresentationCredentialOptions = []
        selectedPresentationDisclosureOptions = []
        lastReceivedCredentialIDs = []
        issuanceReceipt = nil
        receiveCompleted = false
        presentationCompleted = false
        clearPendingPresentationContinuation()
        receiveNavigationResetKey += 1
        presentationNavigationResetKey += 1
        isLoading = false
        isError = false
        statusTab = nil
        statusMessage = isReady ? WalletStatusText.walletReady : WalletStatusText.startingWallet
        statusExpanded = false
        statusHideTask?.cancel()
        access.lock()
    }

    func updatePin(_ value: String) { access.updatePin(value) }
    func updatePinConfirmation(_ value: String) { access.updatePin(value, confirming: true) }
    func editSetupPin() { access.back() }
    func clearPin() { access.clearPin() }
    func submitPin() { access.submitPin() }
    func unlockWithBiometrics(force: Bool = false) { access.unlockWithBiometrics(force: force) }
    func retryBiometricSetup() { access.retryBiometricSetup() }
    func continueWithoutBiometrics() { access.continueWithoutBiometrics() }
    func startPinChange() { access.startPinChange() }
    func cancelPinChange() { access.cancelPinChange() }
    func setBiometricUnlockEnabled(_ enabled: Bool) { access.setBiometricUnlock(enabled) }

    func unlockForTests(pin: String = "1234") {
        updatePin(pin)
        if auth == .setup && pinSetupStep == .confirm { updatePinConfirmation(pin) }
    }

    func promptBiometricUnlockIfNeeded() { access.unlockWithBiometrics() }

    func handleApplicationBecameActive() {
        applicationForeground = true
        scheduleCredentialStatusCheck()
        refreshBiometricAvailability()
        foregroundSequence += 1
        refreshBiometricSigningAvailability(warningSequence: foregroundSequence)
        backgroundStatusSchedulingAvailable = backgroundStatusScheduler?.canSchedule == true
        startCredentialStatusObservation()
        if backgroundStatusScheduler == nil && automaticCredentialStatusChecks { checkCredentialStatuses(force: false) }
    }

    var isBiometricUnlockEnabled: Bool { access.biometricEnabled }
    var shouldPromptBiometricUnlock: Bool { access.shouldPromptBiometrics }
    func refreshBiometricAvailability() { access.refreshBiometrics() }

    var isBiometricSigningAvailable: Bool {
        biometricSigningAvailability == .available
    }

    func selectSigningProtection(_ protection: WalletDemoSigningProtection) {
        guard auth == .setup,
              signingProtectionMode == .optional,
              !isAuthenticating,
              !protection.requiresBiometrics || isBiometricSigningAvailable else { return }
        selectedSigningProtection = protection
        signingProtectionError = nil
    }

    func dismissSigningProtectionWarning() {
        signingProtectionWarning = nil
    }

    func requestSigningProtectionChange(_ protection: WalletDemoSigningProtection) {
        guard signingProtectionMode.allows(protection), !isChangingSigningProtection, !isLoading else { return }
        guard !protection.requiresBiometrics || isBiometricSigningAvailable else { return }
        if signingProtectionReprovisionTarget != nil {
            reprovisionWallet(
                target: protection,
                previousSelection: selectedSigningProtection,
                recovering: true
            )
            return
        }
        guard protection != appliedSigningProtection else {
            selectedSigningProtection = protection
            signingProtectionError = nil
            return
        }

        let previousSelection = selectedSigningProtection
        selectedSigningProtection = protection
        isChangingSigningProtection = true
        signingProtectionError = nil
        Task {
            defer { isChangingSigningProtection = false }
            guard await validateSigningProtection(protection) else {
                selectedSigningProtection = previousSelection
                return
            }
            if isReady {
                pendingSigningProtectionChange = protection
            } else {
                signingProtectionStore.save(protection)
                bootstrap(signingProtection: protection)
            }
        }
    }

    func cancelSigningProtectionChange() {
        pendingSigningProtectionChange = nil
        selectedSigningProtection = appliedSigningProtection ?? signingProtectionMode.resolve(signingProtectionStore.load())
        signingProtectionError = nil
    }

    func confirmSigningProtectionChange() {
        guard let target = pendingSigningProtectionChange, !isChangingSigningProtection, !isLoading else { return }
        pendingSigningProtectionChange = nil
        reprovisionWallet(
            target: target,
            previousSelection: appliedSigningProtection
                ?? signingProtectionMode.resolve(signingProtectionStore.load()),
            recovering: false
        )
    }

    private func reprovisionWallet(
        target: WalletDemoSigningProtection,
        previousSelection: WalletDemoSigningProtection,
        recovering: Bool
    ) {
        isChangingSigningProtection = true
        signingProtectionError = nil

        Task {
            defer { isChangingSigningProtection = false }
            guard await validateSigningProtection(target) else {
                if recovering {
                    selectedSigningProtection = target
                    signingProtectionReprovisionTarget = target
                    setError(signingProtectionError ?? WalletStatusText.signingProtectionChangeFailed)
                } else {
                    selectedSigningProtection = previousSelection
                }
                return
            }

            cancelActiveWalletOperations()
            signingProtectionStore.save(target)
            selectedSigningProtection = target
            do {
                try await deleteWalletAndReconcileBackground()
                identityScreen = nil
                clearWalletState()
                setLoading(WalletStatusText.bootstrappingWallet)
                try await loadWallet(
                    signingProtection: target,
                    requiredAppliedSigningProtection: target
                )
                signingProtectionReprovisionTarget = nil
                setSuccess(WalletStatusText.walletReady)
            } catch {
                clearWalletState()
                reconcileIdentityDocumentRegistrations()
                selectedSigningProtection = target
                signingProtectionReprovisionTarget = target
                signingProtectionError = WalletStatusText.failure(
                    WalletStatusText.signingProtectionChangeFailed,
                    error
                )
                setError(signingProtectionError ?? WalletStatusText.signingProtectionChangeFailed)
            }
        }
    }

    private let walletClient: any WalletClient
    private let historyWalletID: String
    var historyNavigationScope: String? {
        guard auth == .unlocked, isReady, !keyID.isEmpty else { return nil }
        return Data(SHA256.hash(data: Data((historyWalletID + "\u{0}" + keyID).utf8))).base64EncodedString()
    }
    private let signingProtectionStore: any WalletDemoSigningProtectionStore
    private let identityDocumentRegistrationUpdate: @Sendable () async throws -> Void
    private var identityDocumentRegistrationTask: Task<Void, Never>?
    private var identityDocumentRegistrationNeedsUpdate = false

    init(
        walletID: String = "default",
        transactionDataProfilesUrl: String? = nil,
        signingProtectionMode: WalletDemoSigningProtectionMode = .disabled,
        signingProtectionStore: (any WalletDemoSigningProtectionStore)? = nil,
        walletClient: (any WalletClient)? = nil,
        providerStore: DemoProviderStore? = nil,
        proximityWalletClient: (any ProximityWalletClient)? = nil,
        backgroundStatusScheduler: WalletDemoBackgroundStatusScheduler? = nil,
        readerTrustSettingsPersistence: (any DemoReaderTrustSettingsPersistence)? = nil,
        identityDocumentRegistrationUpdate: (@Sendable () async throws -> Void)? = nil,
        pinStore: DemoPinStore? = nil,
        biometricAuthenticator: (any DemoBiometricAuthenticator)? = nil,
        statusNow: @escaping @MainActor () -> Date = { Date() },
        statusSleep: @escaping @MainActor (TimeInterval) async throws -> Void = { seconds in
            try await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
        }
    ) {
        self.historyWalletID = walletID
        self.statusNow = statusNow
        self.statusSleep = statusSleep
        browserAuthorizationKey = "wallet.\(walletID).browser-authorization"
        let resolvedStore = signingProtectionStore ?? UserDefaultsWalletDemoSigningProtectionStore(walletID: walletID)
        let storedProtection = resolvedStore.load()
        let selectedProtection = signingProtectionMode.resolve(storedProtection)
        let transactionDataProfiles: TransactionDataProfilesConfiguration
        if walletClient == nil {
            transactionDataProfiles = Self.resolveTransactionDataProfiles(from: transactionDataProfilesUrl)
        } else {
            transactionDataProfiles = TransactionDataProfilesConfiguration(profiles: [])
        }
        let accessStore = pinStore ?? (walletClient == nil ? UserDefaultsDemoPinStore(walletID: walletID) : InMemoryDemoPinStore())
        let providers = providerStore ?? (walletClient == nil ? DemoProviderStore(walletID: walletID) : nil)
        self.providerStore = providers
        let presentation = WalletConfiguration.Presentation(
            verifierTrust: DemoClientIdTrust.clientIDTrustConfiguration,
            transactionDataProfiles: transactionDataProfiles.profiles,
            paymentCredentialIssuers: [
                WalletPaymentCredentialIssuer(
                    issuer: "https://issuer2.demo.walt.id/openid4vci",
                    publicJWKJSON: #"{"kty":"EC","crv":"P-256","x":"G0RINBiF-oQUD3d5DGnegQuXenI29JDaMGoMvioKRBM","y":"ed3eFGs2pEtrp7vAZ7BLcbrUtpKkYWAT2JPUQK4lN4E"}"#
                ),
                WalletPaymentCredentialIssuer(
                    issuer: "https://waltid.enterprise.test.waltid.cloud/v2/waltid.bank-tenant.issuer2/issuer-service-api/openid4vci",
                    publicJWKJSON: #"{"kty":"EC","crv":"P-256","x":"dUpq6W-c6yLniF3k5Lj5j4rFysYXmnHTSK_aOb2JV_A","y":"urKlUBnHoHIeBP9YuCj9ZwVBewS4yNkaT1J64gQLnEw"}"#
                )
            ]
        )
        #if DEBUG
        let testOrigins = Set([ProcessInfo.processInfo.environment["WALLET_TEST_HTTP_ORIGIN"]].compactMap { $0 })
        #else
        let testOrigins: Set<String> = []
        #endif
        let configuration = Result {
            let access = try Self.crossProcessAccessConfiguration()
            return try WalletConfiguration(
                walletID: walletID,
                keyAuthorization: .init(
                    policy: signingProtectionMode.defaultSelection.authorizationPolicy,
                    prompt: WalletKeyUseAuthorizationPrompt(
                        message: "Authorize wallet signing",
                        cancelText: "Cancel"
                    )
                ),
                signingIdentity: .init(alternativeAuthorizations: signingProtectionMode.alternativeAuthorizations,
                    keychain: .init(accessGroup: access.keychainAccessGroup),
                    recoveryProviders: [KeychainIdentityRecovery(namespace: "wallet-demo",
                        accessGroup: access.keychainAccessGroup)]),
                issuance: .init(
                    walletProvider: { try providers?.connection() },
                    migrationProfiles: try ProcessInfo.processInfo.environment["WALLET_MIGRATION_PROFILES"].map {
                        try JSONDecoder().decode([MigrationCredentialProfile].self, from: Data($0.utf8))
                    } ?? [],
                    keyAttestation: { try await DemoKeyAttestationProviders.resolve(credentialIssuer: $0) },
                    developmentHttpOrigins: testOrigins
                ),
                presentation: presentation,
                crossProcessAccess: access,
                registersDigitalCredentials: true
            )
        }
        let resolvedWalletClient = walletClient ?? SDKWalletClient(configuration: configuration)
        self.signingProtectionMode = signingProtectionMode
        selectedSigningProtection = selectedProtection
        appliedSigningProtection = nil
        pendingSigningProtectionChange = nil
        signingProtectionReprovisionTarget = nil
        self.signingProtectionStore = resolvedStore
        self.walletClient = resolvedWalletClient
        self.backgroundStatusScheduler = backgroundStatusScheduler
        applicationForeground = backgroundStatusScheduler == nil
        statusPreferenceKey = "wallet.\(walletID).status.automatic"
        automaticCredentialStatusChecks = UserDefaults.standard.object(forKey: statusPreferenceKey) == nil || UserDefaults.standard.bool(forKey: statusPreferenceKey)
        let readerTrustSettings = DemoReaderTrustSettingsController(
            persistence: readerTrustSettingsPersistence
                ?? UserDefaultsDemoReaderTrustSettingsPersistence(
                    appGroupIdentifier: IdentityDocumentSharedConfiguration.appGroupIdentifier
                )
        )
        self.readerTrustSettings = readerTrustSettings
        self.proximityPresentation = ProximityPresentationViewModel(
            client: proximityWalletClient
                ?? (resolvedWalletClient as? any ProximityWalletClient)
                ?? UnavailableProximityWalletClient(),
            configurationProvider: {
                try readerTrustSettings.sessionSnapshot().applying(
                    to: DemoSharingSettings.proximityTransportProfile(
                        appGroupIdentifier: IdentityDocumentSharedConfiguration.appGroupIdentifier
                    ).configuration.withApproval(DemoSharingSettings.proximityApprovalMode(
                        appGroupIdentifier: IdentityDocumentSharedConfiguration.appGroupIdentifier
                    ).approval)
                ).displayingReaderName()
            }
        )
        self.identityDocumentRegistrationUpdate = identityDocumentRegistrationUpdate ?? {
            try await Self.defaultIdentityDocumentRegistrationUpdate()
        }
        let accessBiometrics = biometricAuthenticator ?? (
            walletClient == nil
                ? LocalAuthenticationBiometricAuthenticator()
                : UnavailableDemoBiometricAuthenticator()
        )
        self.access = WalletAccessController(store: accessStore, biometrics: accessBiometrics)
        transactionDataProfilesWarning = transactionDataProfiles.warning
        access.beforeSetupSave = { [weak self] in
            guard let self else { return }
            let selection = self.signingProtectionMode.resolve(self.selectedSigningProtection)
            self.providerStore?.beginSetup()
            self.signingProtectionStore.save(selection)
            self.selectedSigningProtection = selection
        }
        access.onUnlocked = { [weak self] in
            guard let self else { return }
            showBiometricSigningWarningIfNeeded(warningSequence: foregroundSequence > 0 ? foregroundSequence : nil)
            bootstrapIfNeeded()
            if isReady, let callback = queuedAuthorizationCallback { continueAuthorization(callbackURI: callback) }
            startCredentialStatusObservation()
        }
        accessObservation = access.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }
        refreshBiometricAvailability()
        refreshBiometricSigningAvailability()
        if providers?.isResetting == true { resetWallet() }
    }

    private static func resolveTransactionDataProfiles(from urlString: String?) -> TransactionDataProfilesConfiguration {
        guard let trimmed = urlString?.trimmingCharacters(in: .whitespacesAndNewlines),
              !trimmed.isEmpty,
              let url = URL(string: trimmed) else {
            return transactionDataProfilesUnavailable("TRANSACTION_DATA_PROFILES_URL is not configured")
        }

        let semaphore = DispatchSemaphore(value: 0)
        var fetchResult: Result<[WalletTransactionDataProfile], Error>?
        URLSession.shared.dataTask(with: url) { data, response, error in
            defer { semaphore.signal() }
            if let error {
                fetchResult = .failure(error)
                return
            }

            guard let status = (response as? HTTPURLResponse)?.statusCode else {
                fetchResult = .failure(TransactionDataProfileFetchError.missingResponse)
                return
            }
            guard (200..<300).contains(status) else {
                fetchResult = .failure(TransactionDataProfileFetchError.httpStatus(status))
                return
            }
            guard let data else {
                fetchResult = .failure(TransactionDataProfileFetchError.missingBody)
                return
            }

            do {
                let advertised = try JSONDecoder().decode([RemoteTransactionDataProfile].self, from: data)
                let profiles = try demoTransactionProfiles(advertised: Set(advertised.map(\.type)))
                guard !profiles.isEmpty else { throw TransactionDataProfileFetchError.emptyProfiles }
                fetchResult = .success(profiles)
            } catch {
                fetchResult = .failure(error)
            }
        }.resume()

        guard semaphore.wait(timeout: .now() + 3) == .success else {
            return transactionDataProfilesUnavailable("Timed out fetching transaction data profiles from \(url.absoluteString)")
        }

        switch fetchResult {
        case .success(let profiles):
            return TransactionDataProfilesConfiguration(profiles: profiles)
        case .failure(let error):
            return transactionDataProfilesUnavailable("Could not fetch transaction data profiles from \(url.absoluteString): \(error)")
        case nil:
            return transactionDataProfilesUnavailable("Could not fetch transaction data profiles from \(url.absoluteString)")
        }
    }

    private static func transactionDataProfilesUnavailable(_ reason: String) -> TransactionDataProfilesConfiguration {
        NSLog("[WalletE2E] Transaction data profiles unavailable: \(reason)")
        return TransactionDataProfilesConfiguration(
            profiles: [],
            warning: WalletStatusText.transactionDataProfilesUnavailable
        )
    }

    private struct TransactionDataProfilesConfiguration {
        let profiles: [WalletTransactionDataProfile]
        let warning: String?

        init(profiles: [WalletTransactionDataProfile], warning: String? = nil) {
            self.profiles = profiles
            self.warning = warning
        }
    }

    private struct RemoteTransactionDataProfile: Decodable {
        let type: String
    }

    private enum TransactionDataProfileFetchError: Error {
        case emptyProfiles
        case httpStatus(Int)
        case missingBody
        case missingResponse
    }

    func handleDeepLink(_ url: URL) {
        logE2E("Deep link received: \(url.scheme ?? "unknown")")
        let kind = WalletLinkKind.classify(url.absoluteString)
        if ["http", "https"].contains(url.scheme?.lowercased() ?? ""), kind != .authorizationCallback { return }
        openResolvedLink(url, kind: kind)
    }

    /// Resolved scanner and external links enter the same authenticated task sheet.
    func openResolvedLink(_ url: URL, kind: WalletLinkKind) {
        if kind == .authorizationCallback { continueAuthorization(callbackURI: url); return }
        let flowKind: WalletExternalFlow.Kind
        switch kind {
        case .offer: flowKind = .offer
        case .presentation: flowKind = .presentation
        default: return
        }
        if externalFlow?.url == url { return }
        guard !awaitingSigning && canAcceptExternalRequest && !proximityPresentation.active else {
            incomingLinkNotice = "Finish the current operation before opening another link."
            return
        }
        resetInputFocus()
        receiveTask?.cancel()
        presentationReviewTask?.cancel()
        presentationTask?.cancel()
        cancelIssuanceIfPresent()
        discardPresentationPreviewIfPresent()
        selectedTab = flowKind == .offer ? .receive : .present
        offerUrl = flowKind == .offer ? url.absoluteString : ""
        presentationRequestUrl = flowKind == .presentation ? url.absoluteString : ""
        txCode = ""
        offerPreview = nil
        lastReceivedCredentialIDs = []
        issuanceReceipt = nil
        receiveCompleted = false
        receiveNavigationResetKey += 1
        presentationPreviewResult = nil
        selectedPresentationCredentialOptions = []
        selectedPresentationDisclosureOptions = []
        presentationCompleted = false
        clearPendingPresentationContinuation()
        presentationNavigationResetKey += 1
        resetFlowStatusForIncomingURL()
        externalFlow = .pending(url, flowKind)
    }

    private var canAcceptExternalRequest: Bool {
        !flowIsCommitting && pendingPresentationContinuationURL == nil && pendingPresentationFormPostHTML == nil
    }

    var canDismissExternalFlow: Bool {
        canAcceptExternalRequest && !isAuthenticating && identityScreen?.busy != true
    }

    func prepareExternalFlow() {
        guard resetState == nil, case let .pending(url, kind) = externalFlow, auth == .unlocked, isReady, !isLoading else { return }
        externalFlow = .active(url, kind)
        switch kind {
        case .offer: previewOffer()
        case .presentation: previewPresentation()
        }
    }

    @discardableResult func closeExternalFlow() -> Bool {
        guard externalFlow != nil, canDismissExternalFlow else { return false }
        if awaitingSigning {
            declineOffer()
            return true
        }
        externalFlow = nil
        incomingLinkNotice = nil
        startNewReceiveFlow()
        startNewPresentationFlow()
        selectedTab = .credentials
        return true
    }

    func startNewReceiveFlow() {
        receiveTask?.cancel()
        cancelIssuanceIfPresent()
        resetInputFocus()
        offerUrl = ""
        txCode = ""
        offerPreview = nil
        authorizationRequestURL = nil
        lastReceivedCredentialIDs = []
        issuanceReceipt = nil
        receiveCompleted = false
        receiveNavigationResetKey += 1
        isLoading = false
        isError = false
        statusTab = nil
        statusMessage = WalletStatusText.walletReady
    }

    func startNewPresentationFlow() {
        presentationReviewTask?.cancel()
        presentationTask?.cancel()
        discardPresentationPreviewIfPresent()
        resetInputFocus()
        presentationRequestUrl = ""
        presentationPreviewResult = nil
        selectedPresentationCredentialOptions = []
        selectedPresentationDisclosureOptions = []
        presentationCompleted = false
        clearPendingPresentationContinuation()
        presentationNavigationResetKey += 1
        isLoading = false
        isError = false
        statusTab = nil
        statusMessage = WalletStatusText.walletReady
    }

    func migrationWallet() async throws -> Wallet { try await walletClient.migrationWallet() }

    func refreshAfterMigration() async throws {
        let refreshed = try await walletClient.credentialSummaries()
        try Task.checkCancellation()
        credentials = refreshed
        reconcileIdentityDocumentRegistrations()
    }

    func resumeMigrationIssuance(_ id: DeferredIssuanceID) async throws {
        let pending = try await walletClient.listDeferredIssuance()
        try Task.checkCancellation()
        guard !isLoading, let credential = pending.first(where: { $0.id == id && $0.canResume }) else {
            throw WalletError.invalidInput("Reopen pending issuer requests")
        }
        deferredCredentials = pending
        selectedTab = .receive
        resumeDeferredCredential(credential)
    }

    func reviewMigrationIssuance(_ session: IssuanceSession) {
        if issuanceSession?.id == session.id {
            selectedTab = .receive
            return
        }
        startNewReceiveFlow()
        selectedTab = .receive
        issuanceSession = ReviewedIssuanceOffer(id: session.id, offer: session.offer)
        offerPreview = session.offer
        issuanceCopyCounts = Dictionary(uniqueKeysWithValues: session.offer.credentials.map { ($0.configurationID, 1) })
        setSuccess(WalletStatusText.reviewCredentialOffer, tab: .receive)
    }

    func previewOffer() {
        resetInputFocus()
        guard !isLoading, offerPreview == nil else { return }
        do {
            _ = try providerStore?.connection()?.bearerToken()
        } catch let repair as DemoProviderRepair {
            setError(repair.localizedDescription, tab: .receive)
            return
        } catch {
            setError(WalletStatusText.offerFailure(error), tab: .receive)
            return
        }
        let trimmedOfferUrl = offerUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let offer = URL(string: trimmedOfferUrl) else {
            setError(WalletStatusText.offerFailure(WalletError.invalidInput(WalletStatusText.invalidOfferURL)), tab: .receive)
            return
        }
        let request = ReceiveRequest(offerURL: offer.absoluteString, navigationResetKey: receiveNavigationResetKey)
        setLoading(WalletStatusText.resolvingCredentialOffer, tab: .receive)
        receiveTask = Task {
            do {
                let session = try await walletClient.startIssuance(
                    IssuanceRequest(
                        offer: offer
                    )
                )
                guard !Task.isCancelled, isCurrent(request) else {
                    // A late success may own a retained offer. Run cleanup outside the cancelled task.
                    _ = try? await Task { try await walletClient.cancelIssuance(sessionID: session.id) }.value
                    return
                }
                issuanceSession = session
                offerPreview = session.offer
                issuanceCopyCounts = Dictionary(uniqueKeysWithValues: session.offer.credentials.map { ($0.configurationID, 1) })
                setSuccess(WalletStatusText.reviewCredentialOffer, tab: .receive)
                Task {
                    await prefetchCredentialCardArt(
                        uris: session.offer.credentials.map { $0.display.backgroundImageURI }
                    )
                }
            } catch is CancellationError {
                return
            } catch {
                if !Task.isCancelled, isCurrent(request) {
                    setError(WalletStatusText.offerFailure(error), tab: .receive)
                }
            }
        }
    }

    func updateIssuanceCopies(_ configurationID: String, _ count: Int) {
        guard offerReviewEnabled, !awaitingSigning, !selectionLocked,
              offerPreview?.credentials.contains(where: { $0.configurationID == configurationID }) == true else { return }
        issuanceCopyCounts[configurationID] = min(max(0, count), max(1, offerPreview?.batchSize ?? 1))
    }

    private func issuanceSelections(_ preview: IssuanceOfferPreview) throws -> [IssuanceCredentialSelection] {
        let selections = try preview.credentials.compactMap { credential -> IssuanceCredentialSelection? in
            let count = issuanceCopyCounts[credential.configurationID] ?? 1
            guard count > 0 else { return nil }
            return try IssuanceCredentialSelection(configurationID: credential.configurationID,
                holders: count == 1 ? .existing([.init(keyID: keyID)]) : .newKeys(count: count))
        }
        guard !selections.isEmpty else { throw WalletError.invalidInput("Select at least one credential") }
        return selections
    }

    func acceptOffer() {
        resetInputFocus()
        guard acceptOfferEnabled else { return }
        let trimmedOfferUrl = offerUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedTxCode = offerPreview?.transactionCode.map { normalizedTransactionCode(txCode, requirement: $0) }
        guard let session = issuanceSession else { return }
        let previousCredentials = credentials
        let request = ReceiveRequest(offerURL: trimmedOfferUrl, navigationResetKey: receiveNavigationResetKey)

        setLoading(WalletStatusText.receivingCredential, tab: .receive, committing: true)
        let previouslySubmitted = issuanceSubmitted
        receiveTask = Task {
            do {
                if awaitingSigning {
                    let result = try await walletClient.approveSigning(sessionID: session.id)
                    try await completeIssuanceOutcome(result, previousCredentials: previousCredentials, request: request)
                    return
                }
                try Task.checkCancellation()
                guard isCurrent(request) else { return }
                let selections = try issuanceSelections(session.offer)
                switch session.offer.grant {
                case .preAuthorizedCode:
                    issuanceSubmitted = true
                    try await completeIssuanceOutcome(
                        try await walletClient.continuePreAuthorizedIssuance(
                            sessionID: session.id,
                            transactionCode: trimmedTxCode,
                            credentials: selections
                        ),
                        previousCredentials: previousCredentials,
                        request: request
                    )
                case .authorizationCode:
                    let authorization = try await walletClient.beginAuthorizationIssuance(sessionID: session.id, credentials: selections)
                    try Task.checkCancellation()
                    guard isCurrent(request) else { return }
                    pendingAuthorizationID = authorization.id
                    authorizationRequestURL = authorization.request.url
                    setSuccess(WalletStatusText.reviewCredentialOffer, tab: .receive)
                }
            } catch is CancellationError {
                return
            } catch let lookup as ReviewedOfferReadFailure {
                guard isCurrent(request) else { return }
                // Only a failed lookup proves that this attempt never reached acceptance.
                issuanceSubmitted = previouslySubmitted
                setError(WalletStatusText.failure(WalletStatusText.receiveFailed, lookup.failure), tab: .receive)
            } catch {
                guard isCurrent(request) else { return }
                if session.offer.grant == .authorizationCode && !awaitingSigning && !(error is ReviewedOfferUnavailable)
                    && error as? WalletError != .issuanceOutcomeUncertain {
                    let state = try? await walletClient.issuanceReviewState(sessionID: session.id)
                    guard !Task.isCancelled, isCurrent(request), issuanceSession?.id == session.id else { return }
                    if state == .unavailable {
                        cancelIssuanceIfPresent()
                        offerPreview = nil
                    } else {
                        selectionLocked = state != .editable
                    }
                }
                if error is ReviewedOfferUnavailable || error as? WalletError == .issuanceOutcomeUncertain {
                    issuanceSession = nil
                    offerPreview = nil
                    authorizationRequestURL = nil
                    txCode = ""
                }
                setError(WalletStatusText.failure(WalletStatusText.receiveFailed, error), tab: .receive)
            }
        }
    }

    func declineOffer() {
        if awaitingSigning, let sessionID = issuanceSession?.id {
            guard offerReviewEnabled else { return }
            setLoading(WalletStatusText.decliningSigning, tab: .receive, committing: true)
            receiveTask = Task {
                do {
                    let outcome = try await walletClient.declineSigning(sessionID: sessionID)
                    try Task.checkCancellation()
                    guard issuanceSession?.id == sessionID else { return }
                    switch outcome {
                    case .cancelled:
                        issuanceSession = nil
                        finishDecliningOffer()
                    case let .failed(_, error, _, _):
                        setError(WalletStatusText.failure(WalletStatusText.declineSigningFailed, error.message), tab: .receive)
                    default:
                        setError(WalletStatusText.declineSigningFailed, tab: .receive)
                    }
                } catch is CancellationError {
                    return
                } catch {
                    guard issuanceSession?.id == sessionID else { return }
                    setError(WalletStatusText.failure(WalletStatusText.declineSigningFailed, error), tab: .receive)
                }
            }
            return
        }
        receiveTask?.cancel()
        cancelIssuanceIfPresent()
        finishDecliningOffer()
    }

    private func finishDecliningOffer() {
        offerPreview = nil
        authorizationRequestURL = nil
        offerUrl = ""
        txCode = ""
        receiveCompleted = false
        receiveNavigationResetKey += 1
        externalFlow = nil
        selectedTab = .credentials
        setSuccess(WalletStatusText.credentialOfferDeclined, tab: .credentials)
    }

    func authorizationRequestOpened() {
        authorizationRequestURL = nil
    }

    private func continueAuthorization(callbackURI: URL) {
        guard canAcceptExternalRequest, !issuanceSubmitted else { return }
        guard let authorizationID = pendingAuthorizationID else {
            if !proximityPresentation.active && externalFlow == nil && !isLoading && offerPreview == nil && presentationPreviewResult == nil {
                externalFlow = .unavailableCallback(callbackURI)
                selectedTab = .receive
            }
            return
        }
        guard auth == .unlocked, isReady else {
            queuedAuthorizationCallback = callbackURI
            return
        }
        queuedAuthorizationCallback = nil
        selectedTab = .receive
        let request = ReceiveRequest(
            offerURL: offerUrl.trimmingCharacters(in: .whitespacesAndNewlines),
            navigationResetKey: receiveNavigationResetKey
        )
        let previousCredentials = credentials
        setLoading(WalletStatusText.receivingCredential, tab: .receive, committing: true)
        receiveTask = Task {
            do {
                issuanceSubmitted = true
                defer {
                    if pendingAuthorizationID == authorizationID { issuanceSubmitted = false }
                }
                let outcome = try await walletClient.completeAuthorization(authorizationID, callback: callbackURI)
                // An unrelated return or a failed session read can leave the same browser handoff pending.
                if case let .failed(_, error, stored, pending) = outcome,
                   error.code == .invalidCallback ||
                   (error.code == .storage && error.retry == nil && stored.isEmpty && pending.isEmpty) {
                    if isCurrent(request) { setError(error.message, tab: .receive) }
                    return
                }
                if pendingAuthorizationID == authorizationID { pendingAuthorizationID = nil }
                try await completeIssuanceOutcome(outcome, previousCredentials: previousCredentials, request: request)
            } catch is CancellationError {
                return
            } catch {
                if isCurrent(request) {
                    setError(WalletStatusText.failure(WalletStatusText.receiveFailed, error), tab: .receive)
                }
            }
        }
    }

    private func receiveFailure(_ failure: IssuanceFailure) -> IssuanceFailure {
        switch failure.code {
        case .issuerNotTrusted, .issuerTrustUnavailable:
            let reason = failure.code == .issuerNotTrusted ? String(localized: "The credential issuer is not trusted.")
                : String(localized: "The configured trust source could not verify the issuer.")
            return IssuanceFailure(code: failure.code, message: reason, targetFailure: failure.targetFailure, retry: failure.retry)
        case .walletUnitRevoked: break
        default: return failure
        }
        let offered = offerPreview?.credentials ?? []
        let credential: IssuanceCredentialPreview?
        if let configurationID = failure.targetFailure?.target.configurationID {
            credential = offered.first { $0.configurationID == configurationID }
        } else {
            let selected = offered.filter { (issuanceCopyCounts[$0.configurationID] ?? 1) > 0 }
            credential = selected.count == 1 ? selected.first : nil
        }
        let name = credential?.display.name?.trimmingCharacters(in: .whitespacesAndNewlines)
        let opening: String
        if let name, !name.isEmpty {
            opening = String(localized: "This wallet can’t receive \(name).")
        } else {
            opening = String(localized: "This wallet can’t receive the credential.")
        }
        let recovery = String(localized: "Your wallet provider has deactivated this wallet on this device. Contact your wallet provider for help setting it up again.")
        return IssuanceFailure(code: failure.code, message: "\(opening) \(recovery)", targetFailure: failure.targetFailure)
    }

    private struct DeliveryEvidence {
        var completed = Set<DeferredIssuanceID>()
        var saved: [String] = []
    }

    private func deliveryEvidence(_ owner: IssuanceSessionID?, expected: Set<DeferredIssuanceID>) async throws -> DeliveryEvidence {
        var evidence = DeliveryEvidence()
        guard let owner, !expected.isEmpty else { return evidence }
        do {
            for result in try await walletClient.deliveryResults(owner) where expected.contains(result.id) {
                if result.complete && !result.saved.isEmpty { evidence.completed.insert(result.id) }
                evidence.saved.append(contentsOf: result.saved)
            }
        } catch is CancellationError { throw CancellationError() }
        catch { return evidence }
        return evidence
    }

    private func completeIssuanceOutcome(
        _ rawOutcome: IssuanceOutcome,
        previousCredentials: [CredentialSummary],
        request: ReceiveRequest
    ) async throws {
        try Task.checkCancellation()
        guard isCurrent(request) else { return }
        let owner = rawOutcome.offerSessionID ?? issuanceSession?.id
        let previousReview = signingReview.flatMap { $0.offerSessionID == owner ? $0 : nil }
        let earlier = previousReview?.pendingDeliveryIDs ?? []
        let latest = try await readContinuations(rawOutcome, signingReview: previousReview)
        let evidence = try await deliveryEvidence(owner, expected: earlier)
        try Task.checkCancellation()
        guard isCurrent(request) else { return }
        // An earlier delivery can remain unresolved on the receipt after it stops being actionable.
        let missing = latest.map { live in
            earlier.subtracting(live.filter { $0.retention?.sessionID == nil || $0.retention?.sessionID == owner }.map(\.id))
        } ?? []
        deferredCredentials.removeAll { evidence.completed.contains($0.id) || missing.contains($0.id) }
        let outcome = rawOutcome.withContinuations(latest, signingReview: previousReview,
            collected: evidence.completed, savedIDs: evidence.saved)
        let issuer = offerPreview?.issuer
        let credentialIDs: [String]
        switch outcome {
        case let .stored(_, issued):
            credentialIDs = issued.map(\.id)
        case let .deferred(sessionID, issued, deferred):
            let storedIDs = issued.map(\.id)
            issuanceSession = nil
            offerPreview = nil
            authorizationRequestURL = nil
            deferredCredentials = (deferredCredentials + deferred.filter { !missing.contains($0.id) }).reduce(into: [DeferredCredential]()) { result, credential in
                if let index = result.firstIndex(where: { $0.id == credential.id }) { result[index] = credential }
                else { result.append(credential) }
            }
            lastReceivedCredentialIDs = storedIDs
            issuanceReceipt = IssuanceResultSummary(issuer: issuer, pendingIDs: Set(deferred.map(\.id)), sessionID: sessionID)
            receiveCompleted = false
            if !storedIDs.isEmpty {
                let refreshed = try await receiptSummaries(storedIDs)
                try Task.checkCancellation()
                guard isCurrent(request) else { return }
                credentials = refreshed
            }
            setSuccess(WalletStatusText.issuanceProgress(saved: storedIDs.count, pending: deferred.count), tab: .receive)
            return
        case .cancelled:
            issuanceSession = nil
            offerPreview = nil
            authorizationRequestURL = nil
            offerUrl = ""
            txCode = ""
            receiveCompleted = false
            receiveNavigationResetKey += 1
            setSuccess(WalletStatusText.credentialOfferDeclined, tab: .receive)
            return
        case let .failed(owner, failure, issued, pending):
            let error = receiveFailure(failure)
            let storedIDs = issued.map(\.id)
            if error.retry == .signing && error.targetFailure == nil {
                signingReview = previousReview?.withContinuations(latest, signingReview: previousReview,
                    collected: evidence.completed, savedIDs: evidence.saved)
                lastReceivedCredentialIDs = storedIDs
                setError(WalletStatusText.failure(WalletStatusText.receiveFailed, error.message), tab: .receive)
                return
            }
            let terminal = error.retry == nil
            let shownInNewReceipt = terminal && issuanceReceipt == nil
            if error.retry != .signing && pending.isEmpty { issuanceSubmitted = false }
            deferredCredentials = (deferredCredentials + pending.filter { !missing.contains($0.id) }).reduce(into: []) { result, credential in
                if let index = result.firstIndex(where: { $0.id == credential.id }) { result[index] = credential }
                else { result.append(credential) }
            }
            lastReceivedCredentialIDs = storedIDs
            if let retry = error.retry, issuanceSession == nil {
                guard try await restoreIssuanceReview(owner, retry: retry, outcome: outcome, pending: pending, request: request) else { return }
            }
            signingReview = error.retry == .signing ? outcome : nil
            if terminal {
                issuanceReceipt = IssuanceResultSummary(issuer: issuer, pendingIDs: Set(pending.map(\.id)), problem: error, sessionID: owner)
                issuanceSession = nil
                offerPreview = nil
                authorizationRequestURL = nil
                txCode = ""
            }
            if !storedIDs.isEmpty {
                let refreshed = try await receiptSummaries(storedIDs)
                try Task.checkCancellation()
                guard isCurrent(request) else { return }
                credentials = refreshed
            }
            setError(WalletStatusText.issuanceFailure(error, saved: storedIDs.count, pending: pending.count),
                tab: .receive, shownInNewReceipt: shownInNewReceipt)
            return
        }
        try Task.checkCancellation()
        guard isCurrent(request) else { return }
        var detailsError: String? = nil
        let refreshedCredentials: [CredentialSummary]
        do { refreshedCredentials = try await walletClient.credentialSummaries() }
        catch is CancellationError { throw CancellationError() }
        catch {
            refreshedCredentials = try await readConfirmedRows(credentialIDs)
            if credentialIDs.contains(where: { id in !refreshedCredentials.contains { $0.id == id } }) {
                detailsError = WalletStatusText.receivedCredentialsUnavailable
            }
        }
        try Task.checkCancellation()
        guard isCurrent(request) else { return }
        let receivedCredentialIDs = Self.resolvedReceivedCredentialIDs(
            returnedCredentialIDs: credentialIDs,
            previousCredentials: previousCredentials,
            refreshedCredentials: refreshedCredentials
        )
        guard !receivedCredentialIDs.isEmpty else {
            credentials = refreshedCredentials
            issuanceSession = nil
            offerPreview = nil
            authorizationRequestURL = nil
            lastReceivedCredentialIDs = []
            issuanceReceipt = nil
            receiveCompleted = false
            setError(
                WalletStatusText.failure(
                    WalletStatusText.receiveFailed,
                    WalletStatusText.receivedCredentialsUnavailable
                ),
                tab: .receive
            )
            return
        }

        credentials = refreshedCredentials
        reconcileIdentityDocumentRegistrations()
        issuanceSession = nil
        offerPreview = nil
        authorizationRequestURL = nil
        lastReceivedCredentialIDs = receivedCredentialIDs
        issuanceReceipt = IssuanceResultSummary(issuer: issuer, detailsError: detailsError)
        self.txCode = ""
        offerUrl = ""
        receiveCompleted = issuanceReceiptComplete
        receiveNavigationResetKey += 1
        selectedTab = .receive
        setSuccess(WalletStatusText.receivedCredentials(receivedCredentialIDs.count), tab: selectedTab)
    }

    func updateTxCode(_ value: String) {
        guard !awaitingSigning else { return }
        txCode = offerPreview?.transactionCode.map { normalizedTransactionCode(value, requirement: $0) } ?? value
    }

    func resumeDeferredCredential(_ credential: DeferredCredential) {
        guard !isLoading, let retained = deferredCredentials.first(where: { $0.id == credential.id }), retained.canResume else { return }
        let priorReceipt = issuanceReceipt.flatMap { $0.pendingIDs.contains(credential.id) ? $0 : nil }
        if let priorReceipt, !priorReceipt.contains(retained) { return }
        let priorIDs = priorReceipt == nil ? [] : lastReceivedCredentialIDs
        func receipt(_ pending: [DeferredCredential], problem: IssuanceFailure? = nil) -> IssuanceResultSummary {
            let priorProblem = priorReceipt?.problemDeliveryID == credential.id ? nil : priorReceipt?.problem
            return IssuanceResultSummary(issuer: priorReceipt?.issuer,
                pendingIDs: (priorReceipt?.pendingIDs ?? []).subtracting([credential.id]).union(pending.map(\.id)),
                problem: priorProblem ?? problem,
                sessionID: priorReceipt?.sessionID ?? retained.retention?.sessionID,
                problemDeliveryID: priorProblem == nil ? (problem == nil ? nil : credential.id) : priorReceipt?.problemDeliveryID)
        }
        func receivedIDs(_ ids: [String]) -> [String] { (priorIDs + ids).reduce(into: []) { if !$0.contains($1) { $0.append($1) } } }
        let request = ReceiveRequest(offerURL: offerUrl.trimmingCharacters(in: .whitespacesAndNewlines), navigationResetKey: receiveNavigationResetKey)
        setLoading(WalletStatusText.receivingCredential, tab: .receive, committing: true)
        receiveTask = Task {
            do {
                let result = try await walletClient.resumeDeferredIssuance(credential.id)
                let latest = try await readContinuations(result, resuming: true)
                let outcome = result.withContinuations(latest, resumingID: credential.id)
                try Task.checkCancellation()
                guard isCurrent(request) else { return }
                switch outcome {
                case let .stored(_, issued):
                    let credentialIDs = issued.map(\.id)
                    var detailsError: String? = nil
                    let refreshedCredentials: [CredentialSummary]
                    do { refreshedCredentials = try await walletClient.credentialSummaries() }
                    catch is CancellationError { throw CancellationError() }
                    catch {
                        refreshedCredentials = try await readConfirmedRows(receivedIDs(credentialIDs))
                        if receivedIDs(credentialIDs).contains(where: { id in !refreshedCredentials.contains { $0.id == id } }) {
                            detailsError = WalletStatusText.receivedCredentialsUnavailable
                        }
                    }
                    try Task.checkCancellation()
                    guard isCurrent(request) else { return }
                    credentials = refreshedCredentials
                    reconcileIdentityDocumentRegistrations()
                    try Task.checkCancellation()
                    guard isCurrent(request) else { return }
                    deferredCredentials.removeAll { $0.id == credential.id }
                    lastReceivedCredentialIDs = receivedIDs(credentialIDs)
                    let originalReceipt = receipt([])
                    issuanceReceipt = IssuanceResultSummary(issuer: originalReceipt.issuer, pendingIDs: originalReceipt.pendingIDs,
                        problem: originalReceipt.problem, detailsError: detailsError,
                        sessionID: originalReceipt.sessionID, problemDeliveryID: originalReceipt.problemDeliveryID)
                    receiveCompleted = issuanceReceiptComplete
                    if deferredCredentials.isEmpty && !credentialIDs.isEmpty {
                        offerUrl = ""
                        receiveNavigationResetKey += 1
                        selectedTab = .receive
                        setSuccess(WalletStatusText.receivedCredentials(credentialIDs.count), tab: selectedTab)
                    } else {
                        setSuccess(WalletStatusText.receivedCredentials(credentialIDs.count), tab: .receive)
                    }
                case let .deferred(_, issued, pending):
                    let storedIDs = issued.map(\.id)
                    if !storedIDs.isEmpty {
                        let refreshed = try await receiptSummaries(storedIDs)
                        try Task.checkCancellation()
                        guard isCurrent(request) else { return }
                        credentials = refreshed
                    }
                    lastReceivedCredentialIDs = receivedIDs(storedIDs)
                    issuanceReceipt = receipt(pending)
                    deferredCredentials.removeAll { $0.id == credential.id }
                    deferredCredentials.append(contentsOf: pending)
                    setSuccess(WalletStatusText.issuanceProgress(saved: storedIDs.count, pending: pending.count), tab: .receive)
                case .cancelled:
                    issuanceReceipt = receipt([])
                    deferredCredentials.removeAll { $0.id == credential.id }
                    setSuccess(WalletStatusText.credentialOfferDeclined, tab: .receive)
                case let .failed(_, failure, issued, pending):
                    let error = receiveFailure(failure)
                    let storedIDs = issued.map(\.id)
                    deferredCredentials.removeAll { $0.id == credential.id }
                    deferredCredentials.append(contentsOf: pending)
                    // An empty failed lookup cannot replace the original owner or authorize a retry.
                    if pending.isEmpty, let live = latest?.first(where: { $0.id == credential.id }),
                       live.retention?.sessionID == nil || retained.retention?.sessionID == nil ||
                        live.retention?.sessionID == retained.retention?.sessionID {
                        deferredCredentials.append(live)
                    }
                    lastReceivedCredentialIDs = receivedIDs(storedIDs)
                    issuanceReceipt = receipt(pending.isEmpty ? [retained] : pending, problem: error)
                    if !storedIDs.isEmpty {
                        let refreshed = try await receiptSummaries(storedIDs)
                        try Task.checkCancellation()
                        guard isCurrent(request) else { return }
                        credentials = refreshed
                    }
                    setError(WalletStatusText.issuanceFailure(error, saved: storedIDs.count, pending: pending.count),
                             tab: .receive, shownInNewReceipt: priorReceipt?.problem == nil)
                }
            } catch is CancellationError {
                return
            } catch {
                if isCurrent(request) {
                    setError(WalletStatusText.failure(WalletStatusText.receiveFailed, error), tab: .receive)
                }
            }
        }
    }

    private func receiptSummaries(_ ids: [String]) async throws -> [CredentialSummary] {
        do { return try await walletClient.credentialSummaries() }
        catch is CancellationError { throw CancellationError() }
        catch {
            guard !ids.isEmpty else { throw error }
            return try await readConfirmedRows(ids)
        }
    }

    private func readConfirmedRows(_ ids: [String]) async throws -> [CredentialSummary] {
        let confirmed = Set(ids)
        var rows = credentials.filter { !confirmed.contains($0.id) }
        for id in confirmed {
            do {
                if let row = try await walletClient.credential(id: id) { rows.append(CredentialSummary(row)) }
            } catch is CancellationError { throw CancellationError() }
            catch { continue }
        }
        return rows
    }

    private func readContinuations(_ outcome: IssuanceOutcome, signingReview: IssuanceOutcome? = nil, resuming: Bool = false) async throws -> [DeferredCredential]? {
        guard resuming || outcome.hasPendingCredentials || signingReview?.hasPendingCredentials == true else { return nil }
        do { return try await walletClient.listDeferredIssuance() }
        catch is CancellationError { throw CancellationError() }
        catch { return nil } // A failed read cannot establish that an earlier delivery settled.
    }

    /// Refresh local state only; this never polls the issuer or takes over another writer.
    // A browser callback can reach signing after the app lost the in-memory offer.
    private func restoreIssuanceReview(
        _ owner: IssuanceSessionID?, retry: IssuanceRetry, outcome: IssuanceOutcome, pending: [DeferredCredential], request: ReceiveRequest
    ) async throws -> Bool {
        let pendingIDs = Set(pending.map(\.id))
        do {
            guard let id = owner,
                  let review = try await walletClient.pendingReview(id, retry: retry) else {
                guard isCurrent(request) else { return false }
                let message = "This review is no longer available."
                let shownInNewReceipt = issuanceReceipt == nil
                issuanceReceipt = IssuanceResultSummary(pendingIDs: pendingIDs, problem: .init(code: .invalidSession, message: message), sessionID: owner)
                setError(message, tab: .receive, shownInNewReceipt: shownInNewReceipt)
                return false
            }
            try Task.checkCancellation()
            guard isCurrent(request) else { return false }
            issuanceReceipt = nil
            issuanceSession = ReviewedIssuanceOffer(id: id, offer: review.offer)
            issuanceSubmitted = retry == .signing
            offerPreview = review.offer
            issuanceCopyCounts = review.copyCounts
            if retry != .signing {
                let state = try? await walletClient.issuanceReviewState(sessionID: id)
                try Task.checkCancellation()
                guard isCurrent(request), issuanceSession?.id == id else { return false }
                selectionLocked = state != .editable
            }
            return true
        } catch is CancellationError { throw CancellationError() }
        catch {
            guard isCurrent(request) else { return false }
            let message = "Could not load the review. Refresh status to try again."
            let shownInNewReceipt = issuanceReceipt == nil
            issuanceReceipt = IssuanceResultSummary(pendingIDs: pendingIDs, detailsError: message, pendingReview: outcome, sessionID: owner)
            setError(message, tab: .receive, shownInNewReceipt: shownInNewReceipt)
            return false
        }
    }

    func refreshIssuanceStatus() {
        guard !isLoading else { return }
        let request = ReceiveRequest(offerURL: offerUrl.trimmingCharacters(in: .whitespacesAndNewlines), navigationResetKey: receiveNavigationResetKey)
        setLoading("Refreshing receiving status…", tab: .receive)
        receiveTask = Task {
            do {
                if let pending = issuanceReceipt?.pendingReview {
                    try await completeIssuanceOutcome(pending, previousCredentials: credentials, request: request)
                    return
                }
                let pending = try await walletClient.listDeferredIssuance()
                let expected = signingReview?.pendingDeliveryIDs ?? issuanceReceipt?.pendingIDs ?? []
                let evidence = try await deliveryEvidence(issuanceSession?.id ?? issuanceReceipt?.sessionID, expected: expected)
                var ids = lastReceivedCredentialIDs
                for id in evidence.saved where !ids.contains(id) { ids.append(id) }
                let refreshed = try await receiptSummaries(ids)
                try Task.checkCancellation()
                guard isCurrent(request) else { return }
                credentials = refreshed
                lastReceivedCredentialIDs = ids
                deferredCredentials = pending
                signingReview = signingReview?.withContinuations(pending, signingReview: signingReview,
                    collected: evidence.completed, savedIDs: evidence.saved)
                if let receipt = issuanceReceipt {
                    let resolved = receipt.problemDeliveryID.map { evidence.completed.contains($0) } ?? false
                    issuanceReceipt = IssuanceResultSummary(issuer: receipt.issuer,
                        pendingIDs: receipt.pendingIDs.subtracting(evidence.completed), problem: resolved ? nil : receipt.problem,
                        sessionID: receipt.sessionID, problemDeliveryID: receipt.problemDeliveryID)
                }
                receiveCompleted = signingReview == nil && issuanceReceiptComplete
                setSuccess("Receiving status updated", tab: .receive)
            } catch is CancellationError { return }
            catch {
                if isCurrent(request) { setError(WalletStatusText.failure("Could not refresh receiving status", error), tab: .receive) }
            }
        }
    }

    private func normalizedTransactionCode(
        _ value: String,
        requirement: IssuanceTransactionCode
    ) -> String {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let normalized = requirement.inputMode?.lowercased() == "numeric"
            ? trimmed.filter { $0.isASCII && $0.isNumber }
            : trimmed
        return requirement.length.map { String(normalized.prefix($0)) } ?? normalized
    }

    private func isCurrent(_ request: ReceiveRequest) -> Bool {
        receiveNavigationResetKey == request.navigationResetKey &&
            offerUrl.trimmingCharacters(in: .whitespacesAndNewlines) == request.offerURL
    }

    private struct ReceiveRequest {
        let offerURL: String
        let navigationResetKey: Int
    }

    func previewPresentation() {
        resetInputFocus()
        guard !isLoading, presentationPreviewResult == nil else { return }
        let trimmedRequestUrl = presentationRequestUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let request = URL(string: trimmedRequestUrl) else {
            setError(WalletStatusText.failure(WalletStatusText.previewFailed, WalletStatusText.invalidRequestURL), tab: .present)
            return
        }

        let navigationResetKey = presentationNavigationResetKey
        let requestURL = trimmedRequestUrl
        setLoading(WalletStatusText.resolvingPresentation, tab: .present)
        presentationPreviewResult = nil
        selectedPresentationCredentialOptions = []
        selectedPresentationDisclosureOptions = []
        presentationCompleted = false
        clearPendingPresentationContinuation()
        presentationTask = Task {
            var newPreviewHandle: PresentationPreviewHandle?
            do {
                let result = try await walletClient.previewPresentation(request: request)
                newPreviewHandle = result.previewHandle
                try Task.checkCancellation()
                guard
                    presentationNavigationResetKey == navigationResetKey,
                    presentationRequestUrl.trimmingCharacters(in: .whitespacesAndNewlines) == requestURL
                else {
                    try? await walletClient.discardPresentationPreview(result.previewHandle)
                    return
                }
                presentationPreviewResult = result
                newPreviewHandle = nil
                switch result {
                case .ready(let preview):
                    let initial = preview.sharingReview().initialSelection()
                    selectedPresentationCredentialOptions = initial.credentials
                    selectedPresentationDisclosureOptions = initial.disclosures
                    setSuccess(WalletStatusText.reviewPresentationRequest, tab: .present)
                    preparePresentationReview()
                case .invalid:
                    selectedPresentationCredentialOptions = []
                    selectedPresentationDisclosureOptions = []
                    setSuccess(WalletStatusText.reviewPresentationError, tab: .present)
                }
            } catch is CancellationError {
                if let newPreviewHandle {
                    try? await walletClient.discardPresentationPreview(newPreviewHandle)
                }
            } catch {
                if let newPreviewHandle {
                    try? await walletClient.discardPresentationPreview(newPreviewHandle)
                }
                guard !Task.isCancelled else { return }
                setError(WalletStatusText.failure(WalletStatusText.previewFailed, error), tab: .present)
            }
        }
    }

    func togglePresentationCredential(_ selection: PresentationCredentialSelection) {
        guard let review = presentationSharingReview else { return }
        apply(review.toggling(credential: selection, in: presentationSharingSelection))
    }

    func togglePresentationDisclosure(_ selection: Set<PresentationDisclosureSelection>) {
        guard let review = presentationSharingReview else { return }
        apply(review.toggling(disclosures: selection, in: presentationSharingSelection))
    }

    private func apply(_ selection: SharingSelection) {
        selectedPresentationCredentialOptions = selection.credentials
        selectedPresentationDisclosureOptions = selection.disclosures
        preparePresentationReview()
    }

    func retryPresentationClaimReview() {
        guard presentationReviewEnabled else { return }
        preparePresentationReview()
    }

    private func preparePresentationReview() {
        retainedPresentationReview = nil
        presentationReviewTask?.cancel()
        guard let preview = presentationPreview, let model = presentationSharingReview else { return }
        let credentials = selectedPresentationCredentialOptions
        let disclosures = selectedPresentationDisclosureOptions
        claimReview = .loading(claimReview.previous)
        paymentReview = .loading
        guard presentationCredentialSelectionComplete else { return }
        presentationReviewTask = Task {
            do {
                let review = try await walletClient.reviewPresentation(preview.previewHandle,
                    selection: .init(credentials: Array(credentials), disclosures: Array(disclosures)), did: nil)
                let effective = try EffectivePresentationReview(prepared: review.claims, model: model,
                    selection: SharingSelection(credentials: credentials, disclosures: disclosures), transactions: review.transactions)
                try Task.checkCancellation()
                guard presentationPreview?.previewHandle == preview.previewHandle,
                      selectedPresentationCredentialOptions == credentials, selectedPresentationDisclosureOptions == disclosures else { return }
                retainedPresentationReview = review
                claimReview = .ready(effective)
                if let mdoc = review.transactions?.first(where: { $0.isMdocPayment }) {
                    paymentReview = .mdoc(unsigned: mdoc.requiresUnsignedRequestWarning)
                } else {
                    let payment = review.transactions?.compactMap(\.payment).first ?? review.mockPayment
                    paymentReview = payment.map { .ready($0) } ?? .notRequired
                }
            } catch is CancellationError { return }
            catch {
                guard !Task.isCancelled, presentationPreview?.previewHandle == preview.previewHandle,
                      selectedPresentationCredentialOptions == credentials, selectedPresentationDisclosureOptions == disclosures else { return }
                claimReview = .failed(WalletStatusText.safeFailureMessage(error))
                paymentReview = .blocked(WalletStatusText.safeFailureMessage(error))
            }
        }
    }

    func submitPresentation() {
        guard presentationStatusRefresh == nil else { return }
        resetInputFocus()
        guard presentationReviewEnabled, paymentReview.canConfirm, claimReview.canConfirm else { return }
        guard let review = retainedPresentationReview, presentationCredentialSelectionComplete else { return }
        setLoading(WalletStatusText.presentingCredential, tab: .present, committing: true)
        presentationTask = Task {
            do {
                let result = try await review.submit()
                try Task.checkCancellation()
                resetPresentationToEntry()
                handlePresentationResult(
                    result,
                    successMessage: WalletStatusText.presentationSent
                )
            } catch is CancellationError {
                return
            } catch WalletError.presentationReviewChanged {
                flowIsCommitting = false
                isLoading = false
                preparePresentationReview()
                credentialStatusError = WalletError.presentationReviewChanged.localizedDescription
            } catch WalletError.credentialStatusReviewChanged {
                flowIsCommitting = false
                preparePresentationReview()
                guard !Task.isCancelled else { return }
                do {
                    let snapshot = try await walletClient.credentialStatusSnapshot()
                    try Task.checkCancellation()
                    if let snapshot { installCredentialStatuses(snapshot) } else { credentialStatusReadState = .unavailable }
                } catch is CancellationError { return }
                catch { credentialStatusReadState = .unavailable }
                isLoading = false
                credentialStatusError = credentialStatusAvailable ? WalletError.credentialStatusReviewChanged.localizedDescription
                    : String(localized: "Status changed, but its latest details are unavailable. Try again.")
            } catch {
                guard !Task.isCancelled else { return }
                resetPresentationToEntry()
                presentationCompleted = true
                setError(WalletStatusText.failure(WalletStatusText.presentFailed, error), tab: .present)
            }
        }
    }

    func rejectPresentation(_ previewHandle: PresentationPreviewHandle) {
        guard presentationReviewEnabled, let presentationPreviewResult,
              presentationPreviewResult.previewHandle == previewHandle else { return }
        resetInputFocus()
        let isReportingError: Bool
        if case .invalid = presentationPreviewResult {
            isReportingError = true
        } else {
            isReportingError = false
        }

        setLoading(WalletStatusText.decliningPresentation, tab: .present, committing: true)
        presentationTask = Task {
            do {
                let result = try await walletClient.rejectPresentation(previewHandle: previewHandle)
                try Task.checkCancellation()
                finishRejection()
                handlePresentationResult(
                    result,
                    successMessage: isReportingError
                        ? WalletStatusText.verifierNotified
                        : WalletStatusText.presentationRejected
                )
            } catch is CancellationError {
                return
            } catch {
                guard !Task.isCancelled else { return }
                resetPresentationToEntry()
                presentationCompleted = true
                setError(WalletStatusText.failure(WalletStatusText.rejectFailed, error), tab: .present)
            }
        }
    }

    private func finishRejection() {
        resetPresentationToEntry()
    }

    private func finishSuccessfulPresentation() {
        resetPresentationToEntry()
        presentationCompleted = true
    }

    private func resetPresentationToEntry() {
        presentationPreviewResult = nil
        presentationRequestUrl = ""
        selectedPresentationCredentialOptions = []
        selectedPresentationDisclosureOptions = []
        presentationCompleted = false
        presentationNavigationResetKey += 1
    }

    func cancelPresentationReview() {
        resetInputFocus()
        guard !isLoading, let previewHandle = presentationPreviewResult?.previewHandle else { return }
        presentationReviewTask?.cancel()
        presentationTask?.cancel()
        resetPresentationToEntry()
        setSuccess(WalletStatusText.presentationReviewCancelled, tab: .present)
        Task { try? await walletClient.discardPresentationPreview(previewHandle) }
    }

    func completePresentationContinuation() {
        guard let successMessage = pendingPresentationSuccessMessage else { return }
        clearPendingPresentationContinuation()
        finishSuccessfulPresentation()
        setSuccess(successMessage, tab: .present)
    }

    func failPresentationContinuation(_ reason: String) {
        guard pendingPresentationSuccessMessage != nil else { return }
        clearPendingPresentationContinuation()
        resetPresentationToEntry()
        presentationCompleted = true
        setError(
            WalletStatusText.failure(WalletStatusText.presentationContinuationFailed, reason),
            tab: .present
        )
    }

    private func handlePresentationResult(
        _ result: PresentationResult,
        successMessage: String
    ) {
        clearPendingPresentationContinuation()
        switch result {
        case .httpError(let code, _):
            presentationCompleted = true
            setError("The verifier rejected the response (HTTP \(code)).", tab: .present)
        case .unconfirmed:
            presentationCompleted = true
            setError("The verifier may have received this response. Check with the verifier before trying again.", tab: .present)
        case .openURL(let url, let deadline):
            presentationDeliveryDeadline = deadline
            pendingPresentationSuccessMessage = successMessage
            pendingPresentationContinuationURL = url
            presentationCompleted = false
        case .submitForm(let html, let deadline):
            presentationDeliveryDeadline = deadline
            pendingPresentationSuccessMessage = successMessage
            pendingPresentationFormPostHTML = html
            presentationCompleted = false
        case .acknowledged(_, let redirectURL):
            if let redirectURL {
                guard redirectURL.scheme?.lowercased() == "https" else {
                    presentationCompleted = true
                    setError("Response delivered. This app cannot open the verifier continuation.", tab: .present)
                    return
                }
                pendingPresentationSuccessMessage = successMessage
                pendingPresentationContinuationURL = redirectURL
                presentationCompleted = false
            } else {
                finishSuccessfulPresentation()
                setSuccess(successMessage, tab: .present)
            }
        }
    }

    private func clearPendingPresentationContinuation() {
        presentationDeliveryDeadline = nil
        pendingPresentationContinuationURL = nil
        pendingPresentationFormPostHTML = nil
        pendingPresentationSuccessMessage = nil
    }

    private func cancelIssuanceIfPresent() {
        guard let sessionID = issuanceSession?.id else { return }
        pendingAuthorizationID = nil
        let preserveDeliveries = issuanceSubmitted
        issuanceSession = nil
        authorizationRequestURL = nil
        Task {
            if preserveDeliveries { _ = try? await walletClient.declineSigning(sessionID: sessionID) }
            else { _ = try? await walletClient.cancelIssuance(sessionID: sessionID) }
        }
    }

    private func discardPresentationPreviewIfPresent() {
        guard let previewHandle = presentationPreviewResult?.previewHandle else { return }
        Task { try? await walletClient.discardPresentationPreview(previewHandle) }
    }

    private func reconcileIdentityDocumentRegistrations() {
        // Apple's registration service controls DC API discoverability, not core wallet readiness.
        // Coalesce changes while it is pending, then reconcile the latest published projection.
        identityDocumentRegistrationNeedsUpdate = true
        guard identityDocumentRegistrationTask == nil else { return }
        identityDocumentRegistrationTask = Task {
            defer { identityDocumentRegistrationTask = nil }
            while identityDocumentRegistrationNeedsUpdate {
                identityDocumentRegistrationNeedsUpdate = false
                do {
                    try await identityDocumentRegistrationUpdate()
                } catch {
                    logE2E("Identity document registration failed")
                }
            }
        }
    }

    private static func defaultIdentityDocumentRegistrationUpdate() async throws {
        if #available(iOS 26.0, *) {
            try await DemoIdentityDocumentRegistration.update()
        }
    }

    func retryOpeningWallet() {
        guard !isLoading, !isReady else { return }
        bootstrapIfNeeded()
    }

    private func bootstrapIfNeeded() {
        guard resetState == nil, !isReady else { return }
        bootstrap(signingProtection: selectedSigningProtection)
    }

    static let pinLength = WalletAccessController.pinLength

    private func bootstrap(signingProtection: WalletDemoSigningProtection) {
        setLoading(WalletStatusText.bootstrappingWallet)
        logE2E("Bootstrap started")
        Task {
            do {
                try await loadWallet(signingProtection: signingProtection)
                if isReady {
                    setSuccess(WalletStatusText.walletReady)
                    if let callback = queuedAuthorizationCallback { continueAuthorization(callbackURI: callback) }
                }
                else { isLoading = false; statusMessage = "Set up your wallet" }
                logE2E(isReady ? "Bootstrap: wallet ready" : "Bootstrap: awaiting key setup")
            } catch {
                logE2E("Bootstrap failed")
                setError(WalletStatusText.failure(WalletStatusText.bootstrapFailed, error))
            }
        }
    }

    private func loadWallet(
        signingProtection: WalletDemoSigningProtection,
        requiredAppliedSigningProtection: WalletDemoSigningProtection? = nil
    ) async throws {
        if let service = try await walletClient.signingIdentityManager() {
            let model = identityScreen ?? WalletIdentityScreenModel(service: service, preferredAuthorization: signingProtection.authorizationPolicy,
                providerStore: providerStore) { [weak self] in
                guard let self else { return }
                self.bootstrap(signingProtection: self.selectedSigningProtection)
            }
            identityScreen = model
            await model.refresh()
            guard model.identity != nil else { isReady = false; return }
            try providerStore?.finishSetup()
        }
        logE2E("Opening selected wallet identity")
        let result = try await walletClient.bootstrap(signingProtection: signingProtection)
        logE2E("Bootstrap succeeded")

        let appliedProtection = try WalletDemoSigningProtection(
            appliedPolicy: result.keyUseAuthorizationPolicy
        )
        guard requiredAppliedSigningProtection == nil || appliedProtection == requiredAppliedSigningProtection else {
            throw SigningProtectionMismatch()
        }

        logE2E("Bootstrap: calling wallet.credentialSummaries()")
        let list = try await walletClient.credentialSummaries()
        logE2E("Bootstrap: listCredentials returned \(list.count) credentials")

        did = result.did
        keyID = result.keyID
        publicJWK = result.publicJWK
        credentials = list
        deferredCredentials = try await walletClient.listDeferredIssuance()
        appliedSigningProtection = appliedProtection
        selectedSigningProtection = signingProtectionMode.resolve(appliedProtection)
        signingProtectionStore.save(selectedSigningProtection)
        signingProtectionReprovisionTarget = nil
        reconcileIdentityDocumentRegistrations()
        isReady = true
        showBiometricSigningWarningIfNeeded(
            warningSequence: foregroundSequence > 0 ? foregroundSequence : nil
        )
    }

    private func validateSigningProtection(_ protection: WalletDemoSigningProtection) async -> Bool {
        do {
            let availability = try await walletClient.signingProtectionAvailability(protection)
            if protection.requiresBiometrics {
                biometricSigningAvailability = availability
                if availability == .available {
                    signingProtectionWarning = nil
                }
            }
            guard let message = availability.message else {
                signingProtectionError = nil
                return true
            }
            signingProtectionError = message
            return false
        } catch {
            signingProtectionError = WalletStatusText.failure(
                WalletStatusText.signingProtectionChangeFailed,
                error
            )
            if protection.requiresBiometrics {
                biometricSigningAvailability = .unsupported
            }
            return false
        }
    }

    private func refreshBiometricSigningAvailability(warningSequence: Int? = nil) {
        biometricSigningAvailabilityTask?.cancel()
        biometricSigningAvailabilityTask = Task { [weak self] in
            guard let self else { return }
            let availability: WalletDemoSigningProtectionAvailability
            do {
                availability = try await walletClient.signingProtectionAvailability(
                    appliedSigningProtection.flatMap { $0.requiresBiometrics ? $0 : nil } ?? .biometric
                )
            } catch {
                availability = .unsupported
            }
            guard !Task.isCancelled else { return }
            biometricSigningAvailability = availability
            if availability == .available {
                signingProtectionWarning = nil
            }
            showBiometricSigningWarningIfNeeded(warningSequence: warningSequence)
        }
    }

    private func showBiometricSigningWarningIfNeeded(warningSequence: Int?) {
        guard let warningSequence,
              lastWarnedForegroundSequence != warningSequence,
              auth == .unlocked,
              appliedSigningProtection?.requiresBiometrics == true,
              let availability = biometricSigningAvailability,
              let warning = availability.warningMessage(
                  canChooseNoBiometricSigning: signingProtectionMode.allows(.none)
              ) else { return }
        lastWarnedForegroundSequence = warningSequence
        signingProtectionWarning = warning
    }

    private func cancelActiveWalletOperations() {
        receiveTask?.cancel()
        presentationReviewTask?.cancel()
        presentationTask?.cancel()
        cancelIssuanceIfPresent()
        discardPresentationPreviewIfPresent()
    }

    private func clearWalletState() {
        credentialStatusSummary = nil; credentialStatusBatchError = nil
        credentialStatuses = [:]; credentialStatusStoreIndices = [:]; credentialStatusReadState = .loading
        externalFlow = nil
        selectedTab = .credentials
        did = nil
        keyID = ""
        publicJWK = ""
        credentials = []
        isReady = false
        appliedSigningProtection = nil
        offerUrl = ""
        txCode = ""
        offerPreview = nil
        presentationRequestUrl = ""
        presentationPreviewResult = nil
        selectedPresentationCredentialOptions = []
        selectedPresentationDisclosureOptions = []
        deferredCredentials = []
        lastReceivedCredentialIDs = []
        issuanceReceipt = nil
        receiveCompleted = false
        presentationCompleted = false
        presentationDeliveryDeadline = nil
        pendingPresentationContinuationURL = nil
        pendingPresentationFormPostHTML = nil
        statusExpanded = false
        statusDismissedKey = nil
        signingProtectionWarning = nil
    }

    /// Cross-process access for this demo, or a crash naming what is missing.
    ///
    /// Not optional: this target embeds a document-provider extension, and a wallet that quietly falls
    /// back to process-local storage looks healthy while being invisible to that extension. The
    /// symptom would be a failed presentation on a device, so the misconfiguration - an Info.plist key
    /// the build did not expand - has to stop the app at launch instead.
    private static func crossProcessAccessConfiguration() throws -> WalletCrossProcessAccess {
        guard let keychainAccessGroup = IdentityDocumentSharedConfiguration.keychainAccessGroup,
              !keychainAccessGroup.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw IdentityDocumentSupportFailure.unresolvedKeychainAccessGroup(IdentityDocumentNamespace.keychainAccessGroupInfoKey)
        }
        return WalletCrossProcessAccess(
            appGroupIdentifier: IdentityDocumentSharedConfiguration.appGroupIdentifier,
            keychainAccessGroup: keychainAccessGroup
        )
    }

    private func setLoading(_ message: String, tab: WalletTab? = nil, committing: Bool = false) {
        flowIsCommitting = committing
        isLoading = true
        isError = false
        statusTab = tab
        statusMessage = message
        statusExpanded = false
        statusHideTask?.cancel()

    }

    private func setSuccess(_ message: String, tab: WalletTab? = nil) {
        flowIsCommitting = false
        isLoading = false
        isError = false
        statusTab = tab
        statusMessage = message
        statusExpanded = false
        statusOccurrenceId += 1

        scheduleSuccessAutoHide()
    }

    private static func resolvedReceivedCredentialIDs(
        returnedCredentialIDs: [String],
        previousCredentials: [CredentialSummary],
        refreshedCredentials: [CredentialSummary]
    ) -> [String] {
        if !returnedCredentialIDs.isEmpty {
            return returnedCredentialIDs.reduce(into: []) { if !$0.contains($1) { $0.append($1) } }
        }

        let previousIDs = Set(previousCredentials.map(\.id))
        let newCredentialIDs = refreshedCredentials
            .map(\.id)
            .filter { !previousIDs.contains($0) }
        return newCredentialIDs.isEmpty ? returnedCredentialIDs : newCredentialIDs
    }

    private func setError(_ message: String, tab: WalletTab? = nil, shownInNewReceipt: Bool = false) {
        flowIsCommitting = false
        isLoading = false
        isError = true
        statusTab = tab
        statusMessage = message
        statusExpanded = false
        statusOccurrenceId += 1
        statusHideTask?.cancel()
        if shownInNewReceipt {
            statusDismissedKey = statusBanner(for: tab ?? selectedTab)?.key
            if UIAccessibility.isVoiceOverRunning {
                UIAccessibility.post(notification: .announcement, argument: NSAttributedString(string: message,
                    attributes: [.accessibilitySpeechQueueAnnouncement: true]))
            }
        }
    }

    private func resetFlowStatusForIncomingURL() {
        isLoading = !isReady
        isError = false
        statusTab = nil
        statusMessage = isReady ? WalletStatusText.walletReady : WalletStatusText.startingWallet
        statusExpanded = false

        if isReady && !isLoading {
            scheduleSuccessAutoHide()
        }
    }

    private func resetInputFocus() {
        inputFocusResetKey += 1
    }

    private func statusApplies(to tab: WalletTab) -> Bool {
        statusTab == nil || statusTab == tab
    }

    private func fallbackStatusMessage(for tab: WalletTab) -> String {
        switch tab {
        case .credentials, .receive:
            return ""
        case .present:
            if presentationPreview != nil {
                return WalletStatusText.reviewPresentationRequest
            }
            if presentationError != nil {
                return WalletStatusText.reviewPresentationError
            }
            return ""
        }
    }

    private func statusBanner(for tab: WalletTab) -> WalletStatusBannerModel? {
        let message = statusMessage(for: tab)
        guard !message.isEmpty, message != WalletStatusText.walletReady else { return nil }
        let kind: WalletStatusKind
        if statusIsError(for: tab) {
            kind = .error
        } else if statusIsLoading(for: tab) {
            kind = .busy
        } else if isInfoStatus(message) {
            kind = .info
        } else {
            kind = .success
        }
        return WalletStatusBannerModel(message: message, kind: kind, occurrenceId: statusOccurrenceId)
    }

    private func isInfoStatus(_ message: String) -> Bool {
        message == WalletStatusText.reviewCredentialOffer ||
            message == WalletStatusText.reviewPresentationRequest ||
            message == WalletStatusText.reviewPresentationError
    }

    private func scheduleSuccessAutoHide() {
        statusHideTask?.cancel()
        let tab = statusTab ?? selectedTab
        guard let banner = statusBanner(for: tab), banner.kind == .success else { return }
        let key = banner.key
        statusHideTask = Task {
            try? await Task.sleep(nanoseconds: 4_000_000_000)
            guard !Task.isCancelled else { return }
            if statusBanner(for: tab)?.key == key {
                statusDismissedKey = key
                statusExpanded = false
            }
        }
    }

    private func logE2E(_ message: String) {
        NSLog("[WalletE2E] \(message)")
    }
}

private struct StatusContextKey: Hashable {
    let owner: ObjectIdentifier
    let generation: Int
}

private extension PresentationPreviewResult {
    var previewHandle: PresentationPreviewHandle {
        switch self {
        case .ready(let preview): preview.previewHandle
        case .invalid(let error): error.previewHandle
        }
    }
}

#if DEBUG
extension WalletViewModel {
    static func mockForUITests() -> WalletViewModel {
        WalletViewModel(
            walletID: "mock-wallet",
            walletClient: MockWalletClient()
        )
    }
}
#endif
