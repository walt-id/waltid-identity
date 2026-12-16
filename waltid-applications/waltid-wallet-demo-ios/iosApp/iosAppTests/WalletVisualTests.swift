import CryptoKit
import SnapshotTesting
import CoreImage
import SwiftUI
import WalletDemoBackgroundStatus
import WalletDemoIdentityDocumentSupport
@testable import WalletSDK
@testable import WalletDemoSharingUI
import XCTest
@testable import iosApp

@MainActor
final class WalletVisualTests: XCTestCase {
    private var previousTimeZone: String?
    private var savedAutomaticStatusChecks: Any?
    private var savedSharingPreferences: [(String, Any?)] = []
    override func setUp() {
        super.setUp()
        savedAutomaticStatusChecks = UserDefaults.standard.object(forKey: "wallet.visual-settings.status.automatic")
        previousTimeZone = ProcessInfo.processInfo.environment["TZ"]
        setenv("TZ", "UTC", 1)
        tzset()
        NSTimeZone.resetSystemTimeZone()
        let defaults = UserDefaults(suiteName: IdentityDocumentSharedConfiguration.appGroupIdentifier)!
        savedSharingPreferences = [DemoSharingSettings.proximityTransportProfileKey, DemoSharingSettings.proximityApprovalModeKey]
            .map { ($0, defaults.object(forKey: $0)) }
        savedSharingPreferences.forEach { defaults.removeObject(forKey: $0.0) }
    }
    override func tearDown() {
        UserDefaults.standard.set(savedAutomaticStatusChecks, forKey: "wallet.visual-settings.status.automatic")
        let defaults = UserDefaults(suiteName: IdentityDocumentSharedConfiguration.appGroupIdentifier)!
        savedSharingPreferences.forEach { defaults.set($0.1, forKey: $0.0) }
        if let previousTimeZone { setenv("TZ", previousTimeZone, 1) } else { unsetenv("TZ") }
        tzset()
        NSTimeZone.resetSystemTimeZone()
        super.tearDown()
    }

    func testCredentialStatusHome() async throws {
        let fixtures = try WalletVisualFixtures()
        let credential = try fixtures.credential()
        let model = makeModel()
        model.isReady = true; model.statusMessage = ""; model.credentials = [CredentialSummary(credential)]
        let cards = await CredentialDisplayNormalizer.cards(for: model.credentials)
        let status = try fixtures.credentialStatus("revoked_partial")
        try capture(CredentialsTabView(viewModel: model, selectedDetailsID: .constant(nil), cards: cards,
            onOpenSettings: {}, onScan: {}, onShareNearby: {})
            .environment(\.credentialStatusUI, CredentialStatusUIContext(values: [credential.id: status])), id: "status.home.issue")
    }

    func testCredentialStatusHomeNotice() async throws { try await credentialStatusHomeNotice() }
    func testCredentialStatusHomeNoticeDark() async throws { try await credentialStatusHomeNotice(dark: true) }

    private func credentialStatusHomeNotice(dark: Bool = false) async throws {
        let fixtures = try WalletVisualFixtures()
        let credential = try fixtures.credential()
        let status = try fixtures.credentialStatus("revoked_current")
        let suspended = try fixtures.credentialStatus("suspended")
        let checkedAt = try XCTUnwrap(ISO8601DateFormatter().date(from: "2026-11-20T12:00:37Z"))
        let notice = PendingCredentialStatusNotice(credentialID: credential.id, version: "revoked-v1",
            kind: .revoked, checkedAt: checkedAt, historical: false)
        let other = Credential(id: "queued-credential", format: "jwt_vc_json",
            credentialDataJSON: #"{"given_name":"Ada"}"#, issuer: credential.issuer, label: "Access card")
        let queued = PendingCredentialStatusNotice(credentialID: other.id, version: "suspended-v1",
            kind: .suspended, checkedAt: checkedAt.addingTimeInterval(23), historical: false)
        let model = makeModel()
        model.credentials = [credential, other].map(CredentialSummary.init)
        model.isReady = true
        model.statusMessage = "Wallet operation completed"
        let cards = await CredentialDisplayNormalizer.cards(for: model.credentials)
        let content = CredentialsTabView(viewModel: model, selectedDetailsID: .constant(nil), cards: cards,
            onOpenSettings: {}, onScan: {}, onShareNearby: {}, statusNotices: [notice, queued])
            .environment(\.credentialStatusUI, CredentialStatusUIContext(values: [credential.id: status, other.id: suspended]))
        try await captureWhenReady(content, id: dark ? "status.home.notice.dark" : "status.home.notice",
            colorScheme: dark ? .dark : .light, isReady: { cards.count == 2 }, failure: "Both credential cards must be rendered")
    }

    func testCredentialStatusMixedArtwork() async throws { try await credentialStatusMixedArtwork() }
    func testCredentialStatusMixedArtworkRtl() async throws { try await credentialStatusMixedArtwork(rtl: true) }
    private func credentialStatusMixedArtwork(rtl: Bool = false) async throws {
        let fixtures = try WalletVisualFixtures()
        let artwork = try WalletVisualArtwork.load(from: fixtures.resourceDirectory)
        WalletVisualArtworkProtocol.install(try artwork.images(from: fixtures.resourceDirectory))
        defer { WalletVisualArtworkProtocol.uninstall() }
        let values = try Dictionary(uniqueKeysWithValues: artwork.cards.map { ($0.id, try fixtures.credentialStatus($0.status)) })
        let content = ScrollView {
            CredentialCardStackView(cards: artwork.cardItems, onOpenDetails: { _ in })
                .frame(maxWidth: credentialCardMaxWidth).frame(maxWidth: .infinity).padding(16)
        }
        .background(Color(.systemGroupedBackground))
        .environment(\.credentialStatusUI, CredentialStatusUIContext(values: values))
        .environment(\.layoutDirection, rtl ? .rightToLeft : .leftToRight)
        try await captureWhenReady(content, id: rtl ? "status.home.mixed_artwork.dark_large_text_rtl" : "status.home.mixed_artwork",
            config: rtl ? .iPhoneSe : .iPhone13, colorScheme: rtl ? .dark : .light,
            sizeCategory: rtl ? .accessibilityMedium : .large,
            layoutDirection: rtl ? .rightToLeft : .leftToRight,
            isReady: { WalletVisualArtworkProtocol.ready }, isImageReady: WalletVisualArtwork.hasRenderedArtworksAndLeftBadge,
            failure: "All three issuer artworks and the front card's physical-left issue badge must render")
    }

    func testCredentialStatusDetailsClear() throws { try credentialStatusDetails(adverse: false) }
    func testCredentialStatusDetailsAdverse() throws { try credentialStatusDetails(adverse: true) }
    private func credentialStatusDetails(adverse: Bool) throws {
        let fixtures = try WalletVisualFixtures()
        let details = try fixtures.credentialDetails()
        let status = try fixtures.credentialStatus(adverse ? "revoked_partial" : "clear")
        let context = CredentialStatusUIContext(values: [details.id: status], check: { _ in })
        try capture(ScrollView { CredentialDetailsView(details: details).padding(20) }
            .environment(\.credentialStatusUI, context), id: adverse ? "status.details.adverse" : "status.details.clear")
    }

    func testCredentialStatusDetailsExpanded() async throws {
        let status = try WalletVisualFixtures().credentialStatus("revoked_partial")
        let content = ScrollView { CredentialStatusSection(credentialID: "identity").padding(16) }
            .background(Color(.systemGroupedBackground))
            .environment(\.credentialStatusUI, CredentialStatusUIContext(values: ["identity": status], check: { _ in }))
            .environment(\.credentialStatusDetailsInitiallyExpanded, true)
        try await captureWhenReady(content, id: "status.details.expanded", isReady: { true },
            failure: "Expanded status details did not settle")
    }

    func testCredentialStatusKinds() throws { try credentialStatusKinds() }
    func testCredentialStatusCompactRtl() throws { try credentialStatusKinds(compactRtl: true) }
    private func credentialStatusKinds(compactRtl: Bool = false) throws {
        let fixtures = try WalletVisualFixtures()
        let names = compactRtl ? ["revoked_partial", "unverified", "unsupported"] :
            ["not_provided", "not_checked", "clear", "stale", "unsupported", "unverified", "suspended"]
        let context = CredentialStatusUIContext(values: try Dictionary(uniqueKeysWithValues: names.map { ($0, try fixtures.credentialStatus($0)) }))
        let content = ScrollView { VStack(alignment: .leading, spacing: 0) {
            ForEach(names, id: \.self) { CredentialStatusSection(credentialID: $0, compact: true) }
        }.padding(16) }.frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(Color(uiColor: .systemGroupedBackground))
            .environment(\.credentialStatusUI, context)
            .environment(\.layoutDirection, compactRtl ? .rightToLeft : .leftToRight)
        try capture(content, id: compactRtl ? "status.compact.dark_large_text_rtl" : "status.states",
            config: compactRtl ? .iPhoneSe : .iPhone13, colorScheme: compactRtl ? .dark : .light,
            sizeCategory: compactRtl ? .accessibilityMedium : .large,
            layoutDirection: compactRtl ? .rightToLeft : .leftToRight)
    }

    func testCredentialStatusSharing() async throws { try await credentialStatusSharing(payment: false) }
    func testCredentialStatusPayment() async throws { try await credentialStatusSharing(payment: true) }
    private func credentialStatusSharing(payment: Bool) async throws {
        let fixtures = try WalletVisualFixtures()
        let review = try fixtures.sharingReview(payment: payment)
        let status = try fixtures.credentialStatus("revoked_partial")
        let quiet = try fixtures.credentialStatus("not_provided")
        let affected = review.credentialOptions.first?.credential.id
        let context = CredentialStatusUIContext(values: Dictionary(uniqueKeysWithValues: review.credentialOptions.map {
            ($0.credential.id, $0.credential.id == affected ? status : quiet)
        }),
            storeIndices: Dictionary(uniqueKeysWithValues: review.credentialOptions.map { ($0.credential.id, 0) }))
        let screen = SharingReviewScreen(title: payment ? "Payment" : "Share documents", requestIdentity: "visual-status-review", review: review,
            selection: SharingSelection(credentials: review.defaultCredentialSelection()), selectionComplete: true,
            paymentReview: payment ? .ready(try fixtures.payment(recurring: false)) : .notRequired,
            onToggleCredential: { _ in }, onToggleDisclosure: { _ in }, onSubmit: { _ in }, onCancel: {})
            .environment(\.credentialStatusUI, context)
        try await captureReview(screen, id: payment ? "status.payment.review" : "status.sharing.review",
            expected: Set(review.credentialOptions.map { $0.selection.id }), scrollToBottom: payment)
    }

    func testCredentialStatusSettingsPartial() async throws { try await credentialStatusSettings(checking: false) }
    func testCredentialStatusSettingsChecking() async throws { try await credentialStatusSettings(checking: true) }
    func testCredentialStatusSettingsHelp() async throws { try await credentialStatusSettings(checking: false, helpExpanded: true) }
    func testCredentialStatusBackgroundOff() async throws { try await credentialStatusBackgroundSettings(paused: false) }
    func testCredentialStatusBackgroundPaused() async throws { try await credentialStatusBackgroundSettings(paused: true) }

    private func credentialStatusBackgroundSettings(paused: Bool) async throws {
        let enrollment = CredentialStatusMaintenanceEnrollment(preference: paused ? .paused : .off, binding: nil)
        let client = MockWalletClient(reconcileStatus: { _, _ in enrollment })
        let model = makeModel(walletClient: client, backgroundStatusScheduler: .shared)
        model.automaticCredentialStatusChecks = true
        model.auth = .unlocked
        model.isReady = true
        model.handleApplicationBecameActive()
        defer { model.handleApplicationEnteredBackground() }
        let screen = NavigationView { CredentialStatusSettingsView(viewModel: model) }.navigationViewStyle(.stack)
        try await captureWhenReady(screen, id: paused ? "status.settings.background_paused" : "status.settings.background_off",
            isReady: { model.backgroundStatusChecks != nil },
            failure: "The wallet must recover the saved background enrollment before capture")
        XCTAssertEqual(model.automaticCredentialStatusChecks, !paused)
        XCTAssertEqual(model.backgroundStatusChecks, paused)
    }

    private func credentialStatusSettings(checking: Bool, helpExpanded: Bool = false) async throws {
        let model = makeModel(walletClient: MockWalletClient(operationDelayMilliseconds: 30_000))
        model.automaticCredentialStatusChecks = false
        model.auth = .unlocked; model.isReady = true
        if checking {
            model.checkCredentialStatuses()
            XCTAssertTrue(model.checkingCredentialStatuses)
        } else { model.credentialStatusSummary = CredentialStatusRefreshSummary(completed: 2, unchanged: 1, deferred: 1, checkErrors: 1) }
        defer { model.handleApplicationEnteredBackground() }
        await model.readerTrustSettings.awaitPendingOperations()
        try capture(NavigationView { CredentialStatusSettingsView(viewModel: model, helpInitiallyExpanded: helpExpanded) }.navigationViewStyle(.stack),
            id: helpExpanded ? "status.settings.help" : checking ? "status.settings.checking" : "status.settings.partial")
    }

    func testWalletOpening() async throws { try await walletOpening(failure: false) }
    func testWalletOpeningFailure() async throws { try await walletOpening(failure: true) }
    private func walletOpening(failure: Bool) async throws {
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        model.auth = .unlocked
        model.isReady = false
        model.isLoading = !failure
        model.statusMessage = "Local storage could not be read. Try again."
        try capture(HomeView(viewModel: model), id: failure ? "wallet.opening.failure" : "wallet.opening.loading")
    }
    func testPinStorageUnavailable() async throws {
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        model.auth = .storageUnavailable("Secure PIN storage could not be read")
        try capture(ContentView(viewModel: model), id: "access.storage.unavailable")
    }

    func testControls() throws { try capture(WalletControlsPreview(), id: "components.controls.default") }
    func testControlsRtl() throws {
        try capture(WalletControlsPreview().environment(\.layoutDirection, .rightToLeft), id: "components.controls.rtl", layoutDirection: .rightToLeft)
    }

    func testDateValues() throws { try dateValues() }
    func testDateValuesCompactRtl() throws { try dateValues(rtl: true) }

    private func dateValues(rtl: Bool = false) throws {
        let first = try XCTUnwrap(WalletInstant.parseTimestamp("2026-10-25T00:30:00Z"))
        let second = try XCTUnwrap(WalletInstant.parseTimestamp("2026-10-25T01:30:00Z"))
        let content = VStack(alignment: .leading, spacing: 20) {
            ClaimValueRow(item: ClaimItem(path: .topLevel("iat"), label: "Issued at", value: .instant(first), rawValue: nil))
            ClaimValueRow(item: ClaimItem(path: .topLevel("exp"), label: "Expires", value: .instant(second), rawValue: nil))
            ClaimValueRow(item: ClaimItem(path: .topLevel("birth_date"), label: "Birth date", value: .text("1990-05-21"), rawValue: nil))
        }
        .padding(16).frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .environment(\.locale, Locale(identifier: rtl ? "ar@hours=h23" : "en_GB@hours=h23"))
        .environment(\.timeZone, try XCTUnwrap(TimeZone(identifier: "Europe/Budapest")))
        .environment(\.layoutDirection, rtl ? .rightToLeft : .leftToRight)
        try capture(content, id: rtl ? "components.dates.compact_large_text_rtl" : "components.dates",
                    config: rtl ? .iPhoneSe : .iPhone13, sizeCategory: rtl ? .accessibilityMedium : .large,
                    layoutDirection: rtl ? .rightToLeft : .leftToRight)
    }

    func testExternalReceiving() async throws { try await externalReceiving(unavailable: false) }
    func testExternalUnavailableCallback() async throws { try await externalReceiving(unavailable: true) }

    private func externalReceiving(unavailable: Bool) async throws {
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        model.isReady = true
        model.statusMessage = ""
        model.externalFlow = unavailable ? .unavailableCallback(URL(string: "openid://callback")!)
            : .active(URL(string: "openid-credential-offer://fixture")!, .offer)
        model.selectedTab = .receive
        if !unavailable {
            let fixtures = try WalletVisualFixtures()
            model.offerPreview = try fixtures.offer()
            model.issuanceCopyCounts = try fixtures.copies()
        }
        // The real native sheet/window is covered by the URL-launch UI journey; this pins its content.
        try capture(ReceiveView(viewModel: model, onBack: {}),
            id: unavailable ? "external.callback.unavailable" : "external.receiving.review", config: .iPhoneSe)
    }

    private var providerStore: DemoProviderStore {
        DemoProviderStore(walletID: "visual-provider", settings: { key in
            ["WALLET_PROVIDER_DISPLAY_NAME": "Demo Wallet Provider",
             "WALLET_PROVIDER_BASE_URL": "https://provider.example",
             "WALLET_PROVIDER_SERVICE_PATH": "org.demo.wallet-provider"][key] ?? ""
        })
    }

    func testWalletProviderSetup() throws {
        let store = providerStore
        let preset = try XCTUnwrap(store.preset)
        let draft = ProviderDraft(choice: .preset(preset.id))
        try keySetup(.summary, draft: draft, id: "onboarding.wallet_provider.summary")
        try capture(NavigationView {
            WalletProviderPicker(store: store, initial: draft) { _ in }
        }.navigationViewStyle(.stack), id: "onboarding.wallet_provider")
        let custom = try XCTUnwrap(DemoWalletProvider(name: "Example Provider", origin: "https://custom.example", service: preset.service))
        try capture(NavigationView {
            CustomWalletProviderForm(initial: custom) { _ in }
        }.navigationViewStyle(.stack), id: "onboarding.wallet_provider.custom")
    }

    func testWalletProviderSettings() throws {
        let provider = try XCTUnwrap(providerStore.preset)
        try capture(NavigationView {
            Form { WalletProviderSessionSettings(provider: provider) { _ in } }
                .navigationTitle("Wallet Provider")
                .navigationBarTitleDisplayMode(.inline)
        }.navigationViewStyle(.stack), id: "settings.provider.default")
    }

    func testKeySummary() throws { try keySetup(.summary) }
    func testKeyRecovery() throws { try keySetup(.recovery) }
    func testKeyStorage() throws { try keySetup(.storage) }
    func testKeyApproval() throws { try keySetup(.approval) }

    func testKeyApprovalUnavailable() throws {
        let options = try WalletVisualFixtures().keySetupOptions()
        let requested = try XCTUnwrap(options.first).approval
        let plain = options.filter { $0.approval.id != requested.id }
        let selected = try XCTUnwrap(plain.first)
        try capture(NavigationView {
            List {
                SigningKeySetupContent(options: plain, selected: selected, step: .summary,
                    requestedApproval: requested, onSelect: { _ in }, onEdit: { _ in },
                    providerRow: WalletProviderRow(store: providerStore, draft: .init(), edit: {}), importRow: WalletImportRow(onImport: {}))
            }.navigationTitle("Set up your wallet").navigationBarTitleDisplayMode(.inline)
                .safeAreaInset(edge: .bottom) {
                    WalletFooter {
                        BiometricRecoverySection(availability: .unavailable, kind: .faceID, showSettingsAction: false)
                        WalletActions(primary: WalletAction("Create signing key", enabled: false, perform: {}),
                            secondary: WalletAction("Open Settings", perform: {}))
                    }
                }
        }.navigationViewStyle(.stack), id: "onboarding.key.approval_unavailable")
    }

    private func keySetup(_ step: WalletIdentityScreenModel.Step, draft: ProviderDraft = .init(), id: String? = nil) throws {
        let options = try WalletVisualFixtures().keySetupOptions()
        let selected = try XCTUnwrap(options.first)
        try capture(NavigationView {
            List {
                SigningKeySetupContent(options: options, selected: selected, step: step, onSelect: { _ in }, onEdit: { _ in },
                    providerRow: WalletProviderRow(store: providerStore, draft: draft, edit: {}), importRow: WalletImportRow(onImport: {}))
            }
                .navigationTitle(step == .summary ? "Set up your wallet" : step.title).navigationBarTitleDisplayMode(.inline)
                .safeAreaInset(edge: .bottom) {
                    WalletFooter {
                        WalletActions(primary: WalletAction(step == .summary ? "Create signing key" : "Done", perform: {}),
                            secondary: step == .summary ? nil : WalletAction("Back", perform: {}))
                    }
                }
        }.navigationViewStyle(.stack), id: id ?? "onboarding.key.\(step)")
    }

    func testPinSetup() async throws { try await pin("setup") }
    func testPinMismatch() async throws { try await pin("mismatch") }
    func testPinConfirmation() async throws { try await pin("confirmation") }
    func testPinBiometricPrompt() async throws { try await pin("biometric_prompt") }
    func testPinUnlock() async throws { try await pin("unlock") }
    func testPinRtl() async throws { try await pin("rtl") }
    func testPinCompact() async throws { try await pin("compact_dark_large_text") }
    func testBiometricCancelled() async throws { try await biometricSetup(unavailable: false) }
    func testBiometricUnavailable() async throws { try await biometricSetup(unavailable: true) }

    private func biometricSetup(unavailable: Bool) async throws {
        let model = makeModel(biometricAuthenticator: FakeDemoBiometricAuthenticator(isAvailable: !unavailable))
        await model.readerTrustSettings.awaitPendingOperations()
        model.auth = .biometricSetup(unavailable ? .unavailable : .cancelled)
        try capture(BiometricSetupView(viewModel: model),
            id: "onboarding.biometric.\(unavailable ? "unavailable" : "cancelled")")
    }

    private func pin(_ state: String) async throws {
        let gate = DemoBiometricTestGate()
        let biometric = FakeDemoBiometricAuthenticator(isAvailable: state != "setup", gate: gate)
        let model = makeModel(biometricAuthenticator: biometric)
        await model.readerTrustSettings.awaitPendingOperations()
        if state == "unlock" { model.auth = .login; model.pin = "12" }
        else if state != "setup" {
            model.updatePin("1234")
            model.submitPin()
            if state == "mismatch" { model.updatePinConfirmation("4321") }
            if state == "compact_dark_large_text" { model.updatePinConfirmation("123") }
            if state == "biometric_prompt" {
                model.updatePinConfirmation("1234")
                let deadline = DispatchTime.now().uptimeNanoseconds + 20_000_000_000
                while biometric.authenticateCalls == 0 && DispatchTime.now().uptimeNanoseconds < deadline {
                    try await Task.sleep(nanoseconds: 10_000_000)
                }
                XCTAssertEqual(biometric.authenticateCalls, 1)
                XCTAssertTrue(model.isAuthenticating)
            }
        }
        if state == "mismatch" { XCTAssertEqual(model.pinError, "PIN confirmation does not match") }
        let compact = state == "compact_dark_large_text"
        if state == "biometric_prompt" {
            XCTAssertEqual(model.auth, .biometricSetup(nil))
            try capture(BiometricSetupView(viewModel: model), id: "onboarding.pin.\(state)")
        } else {
            try capture(PinView(viewModel: model)
                .environment(\.layoutDirection, state == "rtl" ? .rightToLeft : .leftToRight), id: "onboarding.pin.\(state)",
                config: compact ? .iPhoneSe : .iPhone13,
                colorScheme: compact ? .dark : .light, sizeCategory: compact ? .accessibilityMedium : .large,
                layoutDirection: state == "rtl" ? .rightToLeft : .leftToRight)
        }
        await gate.complete(.failed)
    }

    func testAccessRejected() async throws { try await walletAccess("rejected") }
    func testAccessBiometricFallback() async throws { try await walletAccess("biometric_fallback") }
    func testAccessBiometricUnavailable() async throws { try await walletAccess("biometric_unavailable") }
    func testAccessBiometricLockout() async throws { try await walletAccess("biometric_lockout") }
    func testAccessSettings() async throws { try await walletAccess("default") }
    func testAccessCurrentPin() async throws { try await walletAccess("current_pin") }
    func testAccessNewPin() async throws { try await walletAccess("new_pin") }
    func testAccessConfirmation() async throws { try await walletAccess("confirmation") }
    func testAccessSaveFailure() async throws { try await walletAccess("save_failure") }
    func testAccessPinChanged() async throws { try await walletAccess("pin_changed") }

    private func walletAccess(_ state: String) async throws {
        let store = VisualAccessPinStore()
        store.isBiometricUnlockEnabled = state.hasPrefix("biometric")
        let biometrics = FakeDemoBiometricAuthenticator(isAvailable: state.hasPrefix("biometric") && state != "biometric_unavailable",
            result: state == "biometric_lockout" ? .lockedOut : .failed)
        if state == "biometric_unavailable" { biometrics.kind = .faceID }
        if state == "biometric_lockout" { biometrics.isAvailable = false; biometrics.unavailableReason = .lockedOut }
        let model = makeModel(biometricAuthenticator: biometrics, pinStore: store)
        await model.readerTrustSettings.awaitPendingOperations()
        let unlocking = ["rejected", "biometric_fallback", "biometric_lockout", "biometric_unavailable"].contains(state)
        if unlocking {
            if state == "rejected" { model.updatePin("0000") }
            else { model.unlockWithBiometrics() }
            await settleAccess(model)
            try capture(PinView(viewModel: model), id: "access.unlock.\(state)")
        } else {
            model.auth = .unlocked
            if state != "default" {
                model.startPinChange()
                if state != "current_pin" {
                    model.updatePin("1234")
                    await settleAccess(model)
                    if state != "new_pin" {
                        model.updatePin("5678")
                        if ["save_failure", "pin_changed"].contains(state) {
                            store.failSaving = state == "save_failure"
                            model.updatePinConfirmation("5678")
                            await settleAccess(model)
                        }
                    }
                }
            }
            try capture(NavigationView { WalletAccessSettingsView(viewModel: model) }.navigationViewStyle(.stack),
                id: "settings.access.\(state)")
        }
    }

    private func settleAccess(_ model: WalletViewModel) async {
        let deadline = DispatchTime.now().uptimeNanoseconds + 5_000_000_000
        while model.isAuthenticating && DispatchTime.now().uptimeNanoseconds < deadline { await Task.yield() }
        XCTAssertFalse(model.isAuthenticating, "Fixture access operation did not finish")
    }

    func testHomeEmpty() async throws { try await home(empty: true) }
    func testHomeCredential() async throws { try await home(empty: false) }

    func testScanEmpty() throws {
        try capture(WalletScanView(onBack: {}, onOpen: { _, _ in }), id: "wallet.scan.empty")
    }

    func testScanFido() throws {
        try capture(WalletScanView(input: "FIDO:/0123456789", onBack: {}, onOpen: { _, _ in }), id: "wallet.scan.fido")
    }

    func testScanWebLink() throws {
        try capture(WalletScanView(input: "https://example.test/request", onBack: {}, onOpen: { _, _ in }), id: "wallet.scan.link")
    }

    private func home(empty: Bool) async throws {
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        model.isReady = true
        model.statusMessage = ""
        model.credentials = empty ? [] : [CredentialSummary(try WalletVisualFixtures().credential())]
        let cards = await CredentialDisplayNormalizer.cards(for: model.credentials)
        XCTAssertEqual(cards.count, model.credentials.count)
        try capture(CredentialsTabView(viewModel: model, selectedDetailsID: .constant(nil), cards: cards,
            onOpenSettings: {}, onOpenHistory: {}, onScan: {}, onShareNearby: {}),
            id: empty ? "wallet.home.empty" : "wallet.home.credential")
    }

    private struct HistorySample: View {
        let rows: [WalletHistorySummary]
        @AccessibilityFocusState private var focused: String?

        var body: some View {
            NavigationView {
                HistoryList(rows: rows, focused: $focused, filters: [], filter: .constant(nil),
                            message: nil, loading: false, close: {}, clear: {}, reload: {}, loadMore: nil, open: { _ in })
            }.navigationViewStyle(.stack)
        }
    }

    func testHistoryList() throws {
        let rows = try WalletVisualFixtures().history().prefix(6)
        try capture(HistorySample(rows: Array(rows)), id: "history.list")
    }

    func testHistoryActivity() throws {
        let rows = try WalletVisualFixtures().history().dropFirst(6)
        try capture(HistorySample(rows: Array(rows)), id: "history.activity")
    }

    func testHistorySharing() throws { try historyReview(issuance: false) }
    func testHistoryIssuance() throws { try historyReview(issuance: true) }

    private func historyReview(issuance: Bool) throws {
        typealias Row = WalletHistoryDetail.Row
        let identity = WalletHistoryDetail.Identity(
            role: issuance ? "Issuer" : "Relying party", name: issuance ? "city.example" : "Cedar Bank",
            assurance: issuance ? "Signed issuer metadata" : "Verified at the time",
            rows: [Row(label: "Registered identifier", value: "CB-01")])
        let sections: [WalletHistoryDetail.Group] = issuance ? [
            .init(kind: .credentials, title: "Credentials", rows: [Row(label: "Identity card", value: "Saved × 1"),
                Row(label: "Staff badge", value: "Pending × 1")]),
            .init(kind: .metadata, title: "Copies", rows: [Row(label: "Requested copies", value: "2"),
                Row(label: "Saved copies", value: "1")])
        ] : [.init(kind: .claims, title: "Identity card", rows: [Row(label: "Age over 18", value: "Shared"),
            Row(label: "Birth date", value: "Not shared")])]
        let detail = WalletHistoryDetail.Content(title: issuance ? "Issuance details" : "Sharing details",
            outcome: issuance ? "Issuance pending" : "Completed", source: "This wallet",
            time: "2026-11-20T12:00:00Z", identity: identity, sections: sections, reportable: !issuance)
        try capture(NavigationView {
            WalletReviewScaffold(showsActions: false) { HistoryReviewContent(detail: detail) } actions: { EmptyView() }
                .navigationTitle(detail.title).navigationBarTitleDisplayMode(.inline)
        }.navigationViewStyle(.stack), id: issuance ? "history.issuance" : "history.sharing")
    }

    func testSettingsMigration() throws {
        try capture(NavigationView {
            Form { Section { WalletMigrationMenu(onboarding: false, onExport: {}, onImport: {}) } }
                .navigationTitle("Import and export").navigationBarTitleDisplayMode(.inline)
        }.navigationViewStyle(.stack), id: "settings.migration.default")
    }

    func testSettingsRoot() async throws {
        let defaults = try XCTUnwrap(UserDefaults(suiteName: IdentityDocumentSharedConfiguration.appGroupIdentifier))
        let keys = [DemoSharingSettings.proximityTransportProfileKey,
                    DemoSharingSettings.proximityApprovalModeKey]
        let saved = keys.map { ($0, defaults.object(forKey: $0)) }
        defer { for (key, value) in saved { defaults.set(value, forKey: key) } }
        keys.forEach { defaults.removeObject(forKey: $0) }
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        XCTAssertEqual(model.proximityTransportProfile, .defaultProfile)
        try capture(WalletNavigationContainer { SettingsView(viewModel: model) }, id: "settings.root.default")
    }

    func testSettingsReader() async throws { try await readerSettings(required: false) }
    func testSettingsReaderRequired() async throws { try await readerSettings(required: true) }
    private func readerSettings(required: Bool) async throws {
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        model.readerTrustSettings.setReaderPolicy(required ? .requireTrusted : .allowAnonymousOrUntrusted)
        await model.readerTrustSettings.awaitPendingOperations()
        try capture(NavigationView { ReaderTrustSettingsView(controller: model.readerTrustSettings) }.navigationViewStyle(.stack),
            id: required ? "settings.reader_required.default" : "settings.reader.default")
    }
    func testReaderTrustImport() throws {
        let content = ReaderTrustImportReviewView(preview: try WalletVisualFixtures().readerTrustImport(), confirm: {}, cancel: {})
            .environment(\.locale, Locale(identifier: "en_US"))
            .environment(\.timeZone, TimeZone(identifier: "UTC")!)
        try capture(WalletVisualHostingController(rootView: content), id: "settings.reader.import_review")
    }

    func testSettingsNearby() async throws {
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        try capture(WalletNavigationContainer { NearbySettingsView(viewModel: model) }, id: "settings.nearby.default")
    }

    func testSettingsConnection() async throws {
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        try capture(NavigationView { ConnectionSettingsView(viewModel: model) }.navigationViewStyle(.stack), id: "settings.connection.default")
    }

    func testSettingsTechnical() async throws {
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        try capture(NavigationView { TechnicalDetailsView(viewModel: model) }.navigationViewStyle(.stack), id: "settings.technical.unavailable")
    }

    func testCredentialDetails() throws {
        let details = try WalletVisualFixtures().credentialDetails()
        XCTAssertEqual(details.id, "visual-resident-card")
        XCTAssertFalse(details.groups.isEmpty)
        try capture(ScrollView { CredentialDetailsView(details: details).padding(20) }, id: "credential.details.identity")
    }

    func testLocalizedCredentialDetails() throws {
        let details = try WalletVisualFixtures().localizedCredentialDetails()
        let roots = details.groups.flatMap(\.items)
        XCTAssertEqual(roots.map { $0.path.id }, ["family_name", "given_name", #"["ns.with.dots"]"#, "address", "extra"])
        XCTAssertEqual(roots.prefix(2).map(\.label), ["Familienname", "Vorname"])
        for (path, label, value) in [
            (#"["ns.with.dots"]"#, "Name im Namensraum", "Independent"),
            ("address", "Straße", "1 Example Way"),
        ] {
            let parent = try XCTUnwrap(roots.first { $0.path.id == path })
            guard case .object(let children) = parent.value else {
                return XCTFail("Expected retained parent group at \(path)")
            }
            XCTAssertEqual(children.map(\.label), [label])
            XCTAssertEqual(children.map(\.value), [.text(value)])
            XCTAssertTrue(children.allSatisfy { $0.labelSource == .issuerMetadata })
        }
        try capture(ScrollView { CredentialDetailsView(details: details).padding(20) }, id: "credential.details.localized_metadata")
    }

    func testBatchOffer() async throws {
        try await batchOffer(noneSelected: false)
    }

    func testSingleOffer() async throws {
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        let offer = try WalletVisualFixtures().offer()
        let credential = try XCTUnwrap(offer.credentials.first)
        model.isReady = true
        model.statusMessage = ""
        model.offerPreview = IssuanceOfferPreview(grant: offer.grant, issuer: offer.issuer,
            credentials: [credential], transactionCode: offer.transactionCode, batchSize: nil)
        model.issuanceCopyCounts = [credential.configurationID: 1]
        XCTAssertTrue(model.acceptOfferEnabled)
        try capture(ReceiveView(viewModel: model), id: "batch.offer.single_full_art")
    }

    func testOfferDefinitions() throws {
        let offer = try WalletVisualFixtures().offer()
        let credential = try XCTUnwrap(offer.credentials.first)
        let definitions = StoredCredentialMetadataParser.claims(from: credential.metadataJSON)
        XCTAssertEqual(definitions.map(\.name), ["Given name", "Family name", "Contact email"])
        XCTAssertEqual(definitions.filter { $0.mandatory == true }.count, 2)
        XCTAssertEqual(definitions.filter { $0.mandatory != true }.map(\.name), ["Contact email"])
        try capture(ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                OfferedCredentialDetails(credential: credential, issuerName: offer.issuer.display.name!, issuerIdentifier: offer.issuer.identifier)
            }.padding(20)
        }, id: "batch.offer.definitions")
    }

    func testBatchOfferWithNothingSelected() async throws {
        try await batchOffer(noneSelected: true)
    }

    func testCompactBatchOffer() async throws {
        let fixtures = try WalletVisualFixtures()
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        model.isReady = true
        model.statusMessage = ""
        model.offerPreview = try fixtures.offer()
        model.issuanceCopyCounts = try fixtures.copies()
        XCTAssertTrue(model.acceptOfferEnabled)
        try capture(ReceiveView(viewModel: model), id: "batch.offer.compact_dark_large_text",
                    config: .iPhoneSe, colorScheme: .dark, sizeCategory: .accessibilityMedium)
    }

    func testRemoteSharingReview() async throws { try await remoteSharingReview() }
    func testVerifierWarningCollapsed() async throws { try await remoteSharingReview(warning: true) }
    func testVerifierWarningExpanded() async throws { try await remoteSharingReview(warning: true, expanded: true) }
    func testRetentionAndSignInIdentifier() async throws { try await remoteSharingReview(retentionAndSignIn: true) }

    private func remoteSharingReview(warning: Bool = false, expanded: Bool = false, retentionAndSignIn: Bool = false) async throws {
        let status = try WalletVisualFixtures().credentialStatus("not_provided")
        let snapshot = CredentialStatusSnapshot(evaluatedAt: Date(timeIntervalSince1970: 0), credentials: [
            CredentialStatusRecord(credentialID: retentionAndSignIn ? "photo-id-1" : "cred-1", storeIndex: 0, value: status),
        ], refreshingCredentialIDs: [])
        let model = makeModel(walletClient: MockWalletClient(paymentTransaction: .none,
            idTokenSubject: retentionAndSignIn ? .did(subject: "did:example:holder", keyID: "did:example:holder#signing") : nil,
            mdocMetadata: retentionAndSignIn, credentialStatusSnapshot: snapshot))
        model.auth = .unlocked
        model.isReady = true
        model.handleApplicationBecameActive()
        defer { model.handleApplicationEnteredBackground() }
        model.handleDeepLink(try XCTUnwrap(URL(string: warning ? "openid4vp://mock-different-destination" : "openid4vp://mock-signed")))
        model.prepareExternalFlow()
        var rendered = [PresentationCredentialOption]()
        let screen = PresentView(viewModel: model, onBack: { _ = model.closeExternalFlow() })
            .environment(\.reviewVerifierInitiallyExpanded, expanded)
            .onPreferenceChange(SharingReviewReadinessKey.self) { rendered = $0 }
        let id = warning ? "sharing.verifier.warning." + (expanded ? "open" : "closed")
            : retentionAndSignIn ? "sharing.information.retention_sign_in" : "sharing.remote.review"
        try await captureWhenReady(screen, id: id, isReady: {
            model.credentialStatusAvailable && model.claimReview.canConfirm &&
                !rendered.isEmpty && rendered == model.presentationSharingReview?.credentialOptions
        }, failure: "The remote request did not reach a review with the selected credential")
        XCTAssertEqual(model.presentationSharingReview?.request.requestEvidence,
            .init(authentication: warning ? .unauthenticated : .signatureVerified, metadataSource: .requester))
    }

    func testProviderSharingReview() async throws { try await providerSharingReview() }
    func testSharingInformationDates() async throws { try await sharingInformation(dates: true) }
    func testSharingInformationSelected() async throws { try await sharingInformation() }
    func testSharingInformationAlternative() async throws { try await sharingInformation(alternative: true) }
    func testSharingInformationMultiple() async throws { try await sharingInformation(multiple: true) }

    private func sharingInformation(alternative: Bool = false, multiple: Bool = false, dates: Bool = false) async throws {
        let fixtures = try WalletVisualFixtures()
        let review = try dates ? fixtures.dateReview() : fixtures.informationReview(multiple: multiple)
        var credentials = review.defaultCredentialSelection()
        if alternative { credentials = [review.credentialOptions[1].selection] }
        let selection = SharingSelection(credentials: credentials)
        XCTAssertTrue(review.hasCompleteCredentialSelection(credentials))
        let details = await CredentialDisplayNormalizer.sharingDetails(for: review.credentialOptions, includeDisclosures: true)
        let groups = review.informationToShare(selection: selection, details: details)
        XCTAssertEqual(groups.count, multiple ? 2 : 1)
        if alternative { XCTAssertTrue(groups[0].fields.contains { $0.alwaysIncluded }) }
        if dates {
            XCTAssertEqual(groups[0].fields.map { $0.item.value }, [.instant(WalletInstant(epochSeconds: 1793318400, nanoseconds: 0)), .instant(WalletInstant(epochSeconds: 1801094400, nanoseconds: 0))])
            XCTAssertTrue(groups[0].fields.allSatisfy { $0.alwaysIncluded })
        }
        let screen = SharingReviewScreen(title: "Share credentials", requestIdentity: "visual-review", review: review, selection: selection,
            selectionComplete: true, onToggleCredential: { _ in }, onToggleDisclosure: { _ in }, onSubmit: { _ in }, onCancel: {})
        try await captureReview(screen, id: "sharing.information." + (dates ? "dates" : multiple ? "multiple" : alternative ? "alternative" : "selected"),
            expected: Set(review.credentialOptions.map { $0.selection.id }), scrollToBottom: multiple)
    }

    func testCompactProviderSharingReview() async throws { try await providerSharingReview(compact: true) }
    func testCompactProviderSharingReviewLastRow() async throws {
        try await providerSharingReview(compact: true, scrollToBottom: true)
    }

    private func providerSharingReview(compact: Bool = false, scrollToBottom: Bool = false) async throws {
        let review = try WalletVisualFixtures().sharingReview()
        let selection = SharingSelection(credentials: review.defaultCredentialSelection())
        XCTAssertTrue(review.hasCompleteCredentialSelection(selection.credentials))
        let screen = SharingReviewScreen(title: "Share documents", requestIdentity: "visual-review", review: review, selection: selection,
            selectionComplete: true, onToggleCredential: { _ in }, onToggleDisclosure: { _ in }, onSubmit: { _ in }, onCancel: {})
        let id = (compact ? "sharing.provider.compact_dark_large_text" : "sharing.provider.review")
            + (scrollToBottom ? ".last" : "")
        try await captureReview(screen, id: id,
            config: compact ? .iPhoneSe : .iPhone13, colorScheme: compact ? .dark : .light,
            sizeCategory: compact ? .accessibilityMedium : .large,
            expected: Set(review.credentialOptions.map { $0.selection.id }), scrollToBottom: scrollToBottom)
    }

    func testProviderPreparing() throws { try providerStatus(failure: nil) }
    func testProviderFailure() throws { try providerStatus(failure: "The request could not be verified.") }

    private func providerStatus(failure: String?) throws {
        try capture(SharingReviewScreen(title: "Share documents", requestIdentity: "visual-review", review: nil, selection: SharingSelection(),
            selectionComplete: false, failure: failure,
            onToggleCredential: { _ in }, onToggleDisclosure: { _ in }, onSubmit: { _ in }, onCancel: {}),
            id: failure == nil ? "sharing.provider.preparing" : "sharing.provider.failure")
    }

    func testMixedPaymentReview() async throws {
        let fixtures = try WalletVisualFixtures()
        let review = try fixtures.sharingReview(payment: true)
        let selection = SharingSelection(credentials: review.defaultCredentialSelection())
        XCTAssertEqual(selection.credentials.count, 2)
        XCTAssertTrue(review.hasCompleteCredentialSelection(selection.credentials))
        try await captureReview(SharingReviewScreen(title: "Payment", requestIdentity: "visual-review", review: review, selection: selection,
            selectionComplete: true, paymentReview: .ready(try fixtures.payment()),
            onToggleCredential: { _ in }, onToggleDisclosure: { _ in }, onSubmit: { _ in }, onCancel: {}),
            id: "payment.mixed_credentials.main", expected: Set(review.credentialOptions.map { $0.selection.id }))
    }

    func testPaymentLoading() async throws { try await paymentStatus(.loading, id: "payment.loading") }
    func testPaymentBlocked() async throws {
        try await paymentStatus(.blocked("Required issuer payment labels are missing."), id: "payment.blocked")
    }
    private func paymentStatus(_ state: PaymentReviewState, id: String) async throws {
        let review = try WalletVisualFixtures().sharingReview(payment: true)
        try await captureReview(SharingReviewScreen(title: "Payment", requestIdentity: "visual-review", review: review,
            selection: SharingSelection(credentials: review.defaultCredentialSelection()),
            selectionComplete: true, paymentReview: state,
            onToggleCredential: { _ in }, onToggleDisclosure: { _ in }, onSubmit: { _ in }, onCancel: {}),
            id: id, expected: Set(review.credentialOptions.map { $0.selection.id }))
        XCTAssertFalse(state.canConfirm)
    }

    func testPaymentLocalizedCompact() async throws {
        let state = PaymentReviewState.ready(try WalletVisualFixtures().payment(localized: true))
        let submission = ReviewSubmissionGate<ReviewSubmissionBinding<String>>()
        try await captureWhenReady(WalletReviewScaffold {
            PaymentConsentView(state: state)
        } actions: {
            ReviewActions(gate: submission, selectionComplete: true, isLoading: false, reviewKey: "visual-payment", credentialStatuses: [], onSubmit: { _ in }, onReject: nil,
                onCancel: {}, paymentReview: state)
        }, id: "payment.localized.compact_large_text", config: .iPhoneSe, sizeCategory: .accessibilityMedium,
            isReady: { state.canConfirm }, failure: "Payment review did not become available", scrollToBottom: true)
    }

    func testPaymentLogoPolicyHidesUnavailableImages() async {
        XCTAssertNotNil(paymentWebsite("https://shop.example/payments?q=1"))
        for source in ["http://shop.example", "https://user:password@shop.example", "javascript:alert(1)", "https://shop.example/with space"] {
            XCTAssertNil(paymentWebsite(source))
        }
        for source in ["https://shop.example/logo.png", "data:image/png;base64,AA==", "data:image/svg+xml;base64,PHN2Zz4=",
                       "data:image/png;base64," + String(repeating: "A", count: 700_000)] {
            let image = await loadPaymentLogo(source)
            XCTAssertNil(image)
        }
        let embedded = await loadPaymentLogo("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAABAAAAAQCAIAAACQkWg2AAAAFUlEQVR4nGNgKPhAGhrVMKph+GoAADKWYBBGgv6DAAAAAElFTkSuQmCC")
        XCTAssertEqual(embedded?.size.width, 16)
        XCTAssertEqual(embedded?.size.height, 16)
    }

    func testScheduledAndRecurringTermsSurviveTheNativeDisplayBoundary() throws {
        let fixtures = try WalletVisualFixtures()
        for recurring in [false, true] {
            let state = PaymentReviewState.ready(try fixtures.payment(recurring: recurring))
            let display = try XCTUnwrap(state.displays(transactions: []).first)
            XCTAssertTrue(state.canConfirm)
            XCTAssertEqual(display.fields.count, recurring ? 25 : 15)
            XCTAssertEqual(display.fields.first { $0.item.label == "Payee" }?.item.rawValue, "Super Store")
            if recurring {
                XCTAssertEqual(display.fields.first { $0.item.label == "Payment frequency" }?.item.rawValue, "Monthly")
                XCTAssertEqual(display.fields.first { $0.item.label == "Maximum payment amount" }?.item.rawValue, "9007199254740993.01")
                XCTAssertEqual(display.fields.first { $0.item.label == "Annual percentage rate" }?.item.rawValue, "0.1234567890123456789")
            } else {
                XCTAssertEqual(display.fields.first { $0.item.label == "Execution date and time" }?.item.rawValue, "2099-01-01T12:00:00Z")
            }
        }
    }

    func testScheduledPaymentMain() async throws { try await paymentTerms(recurring: false) }
    func testScheduledPaymentDetails() async throws { try await paymentTerms(recurring: false, details: true) }
    func testRecurringPaymentMain() async throws { try await paymentTerms(recurring: true) }
    func testRecurringPaymentDetails() async throws { try await paymentTerms(recurring: true, details: true) }
    func testRecurringPaymentCompactLargeText() async throws { try await paymentTerms(recurring: true, compact: true) }

    private func paymentTerms(recurring: Bool, details: Bool = false, compact: Bool = false) async throws {
        let fixtures = try WalletVisualFixtures()
        let consent = try fixtures.payment(recurring: recurring)
        let state = PaymentReviewState.ready(consent)
        let review = try fixtures.sharingReview(payment: true)
        let expected = Set(review.credentialOptions.map { $0.selection.id })
        let id = "payment.\(recurring ? "recurring" : "scheduled")."
            + (compact ? "compact_large_text" : details ? "details" : "main")
        let sizeCategory: ContentSizeCategory = compact ? .accessibilityMedium : .large
        var logoReady = false
        var rendered: Set<String> = []
        var positioned = !details && !compact
        let content = ScrollViewReader { proxy in
            SharingReviewScreen(title: "Payment", requestIdentity: "visual-review", review: review,
                selection: SharingSelection(credentials: review.defaultCredentialSelection()),
                selectionComplete: true, paymentReview: state,
                onToggleCredential: { _ in }, onToggleDisclosure: { _ in }, onSubmit: { _ in }, onCancel: {})
                .environment(\.paymentDetailsInitiallyExpanded, details)
                .onPreferenceChange(SharingReviewReadinessKey.self) {
                    rendered = Set($0.map { $0.selection.id })
                    if logoReady && expected.isSubset(of: rendered) && !positioned {
                        proxy.scrollTo(details ? "payment-details" : "payment-terms", anchor: .top)
                        positioned = true
                    }
                }
                .onPreferenceChange(CredentialImageReadinessKey.self) {
                    logoReady = $0.contains("payment-payee-logo")
                    if logoReady && expected.isSubset(of: rendered) && !positioned {
                        proxy.scrollTo(details ? "payment-details" : "payment-terms", anchor: .top)
                        positioned = true
                    }
                }
        }.environment(\.locale, Locale(identifier: "en_US"))
            .environment(\.timeZone, TimeZone(secondsFromGMT: 0)!)
            .environment(\.colorScheme, .light).environment(\.sizeCategory, sizeCategory)
            .environment(\.walletDemoBranding, .default).tint(WalletDemoBranding.default.primary)
        try await captureWhenReady(content, id: id, config: compact ? .iPhoneSe : .iPhone13,
            sizeCategory: sizeCategory,
            isReady: { state.canConfirm && logoReady && expected.isSubset(of: rendered) && positioned },
            failure: "Full payment review did not become available")
    }

    func testPaymentConsent() throws {
        let consent = try WalletVisualFixtures().payment()
        XCTAssertEqual(consent.fields.count, 6)
        XCTAssertEqual(consent.fields.first(where: { $0.path == ["amount"] })?.value, "11.56")
        try capture(ScrollView { PaymentConsentView(state: .ready(consent)).padding(20) }, id: "payment.consent.main")
    }

    func testCredentialImages() async throws {
        let items = try WalletVisualFixtures().credentialImages()
        for item in items {
            guard case .image(_, let data, _, _) = item.value else { return XCTFail("Expected a resolved image") }
            XCTAssertNotNil(UIImage(data: data))
        }
        var readyImages: Set<String> = []
        let content = ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                ForEach(items) { item in
                    ClaimValueRow(item: item)
                }
            }.padding(20)
        }.onPreferenceChange(CredentialImageReadinessKey.self) { readyImages = $0 }
            .environment(\.locale, Locale(identifier: "en_US"))
            .environment(\.colorScheme, .light)
            .environment(\.sizeCategory, .large)
        try await captureWhenReady(content, id: "credential.media.loaded", isReady: {
            items.allSatisfy { readyImages.contains($0.path.id) }
        }, failure: "Image rows did not render their thumbnails", readinessDescription: {
            "Expected \(items.map { $0.path.id }.sorted()), rendered \(readyImages.sorted())"
        })
    }

    func testPartialBatchResult() async throws { try await batchResult() }
    func testLocalSaveResult() async throws { try await batchResult(status: .awaitingLocalSave, id: "local_save_pending") }
    func testRemoteUncertainResult() async throws { try await batchResult(status: .remoteOutcomeUncertain, id: "remote_uncertain") }
    func testStorageUncertainResult() async throws { try await batchResult(status: .storageOutcomeUncertain, id: "storage_uncertain") }
    func testPartialFailureResult() async throws { try await batchResult(id: "partial_failure", failure: true) }
    func testMissingSavedDetails() async throws { try await batchResult(id: "missing_details", missingDetails: true) }

    private func batchResult(status: IssuanceContinuationStatus = .awaitingIssuer, id: String = "saved_and_deferred",
                             failure: Bool = false, missingDetails: Bool = false) async throws {
        let fixtures = try WalletVisualFixtures()
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        model.isReady = true
        model.selectedTab = .receive
        model.statusMessage = try fixtures.partialResultStatus()
        if missingDetails { model.statusMessage = "Received 2 credential(s)" }
        model.credentials = [CredentialSummary(try fixtures.credential())]
        model.lastReceivedCredentialIDs = model.credentials.map(\.id)
        if missingDetails { model.lastReceivedCredentialIDs.append("missing-credential") }
        let pending = try fixtures.deferredCredential()
        model.deferredCredentials = failure || missingDetails ? [] : [DeferredCredential(id: pending.id,
            credentialConfigurationID: pending.credentialConfigurationID, intervalSeconds: pending.intervalSeconds,
            status: status, displayMetadataJSON: pending.displayMetadataJSON)]
        let problem: IssuanceFailure? = failure ? .init(code: .issuerResponse, message: "The issuer could not finish this request.",
            targetFailure: .init(target: .init(configurationID: "failed"), stage: .request,
                notAttempted: [.init(configurationID: "unattempted-1"), .init(configurationID: "unattempted-2")])) : nil
        model.issuanceReceipt = IssuanceResultSummary(issuer: try fixtures.offer().issuer, pendingIDs: Set(model.deferredCredentials.map(\.id)), problem: problem)
        if let problem {
            model.statusMessage = problem.message
            model.isError = true
            model.dismissStatus()
        }
        XCTAssertEqual(model.credentials.count, 1)
        XCTAssertEqual(model.deferredCredentials.count, failure || missingDetails ? 0 : 1)
        if missingDetails {
            XCTAssertTrue(model.receivedDetailsUnavailable)
            XCTAssertFalse(model.issuanceReceiptComplete)
        }
        try capture(ReceiveView(viewModel: model), id: "batch.result.\(id)")
    }

    func testNearbyPermission() async throws { try await nearbyState("permission") }
    func testNearbyReview() async throws { try await nearbyState("review") }
    func testNearbyReviewDisclosures() async throws { try await nearbyState("review", showDisclosures: true) }
    func testNearbyExpired() async throws { try await nearbyState("expired") }
    func testNearbyReceipt() async throws { try await nearbyState("receipt") }

    func testReaderMixedCollapsed() async throws { try await nearbyState("reader.mixed.closed") }
    func testReaderMixedExpanded() async throws { try await nearbyState("reader.mixed.open") }
    func testReaderUnsignedCollapsed() async throws { try await nearbyState("reader.unsigned.closed") }
    func testReaderUnsignedExpanded() async throws { try await nearbyState("reader.unsigned.open") }
    func testReaderUntrustedCollapsed() async throws { try await nearbyState("reader.untrusted.closed") }
    func testDeliveryPrevious() async throws { try await nearbyState("delivery.previous") }
    func testDeliveryUncertain() async throws { try await nearbyState("delivery.uncertain") }
    func testDeliveryBoth() async throws { try await nearbyState("delivery.both") }

    private func nearbyState(_ kind: String, showDisclosures: Bool = false) async throws {
        let model = try await makeWalletVisualProximityState(kind)
        defer { model.proximityPresentation.dismiss() }
        let details = CredentialDisplayNormalizer.details(for: try WalletVisualFixtures().nearbyCredential())
        let screen = NavigationView {
            ProximityPresentationView(viewModel: model.proximityPresentation, approvalMode: .constant(.askEachTime),
                headerOwnsClose: true, credentialSummaries: model.credentials,
                credentialDetailsByID: [details.id: details])
                .navigationTitle("Share nearby").navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .navigationBarTrailing) {
                        Button(action: model.proximityPresentation.requestClose) {
                            Image(systemName: "xmark").frame(minWidth: 44, minHeight: 44)
                        }.accessibilityLabel("Close nearby sharing")
                    }
                }
        }.navigationViewStyle(.stack)
            .environment(\.reviewVerifierInitiallyExpanded, kind.hasSuffix(".open"))
            // Pin the receipt's hour cycle independently of the machine's 12/24-hour preference.
            .environment(\.locale, Locale(identifier: "en_US@hours=h23"))
            .environment(\.timeZone, TimeZone(secondsFromGMT: 0)!)
        if kind == "review" {
            XCTAssertTrue(model.proximityPresentation.canApprove)
            XCTAssertEqual(details.groups.flatMap(\.items).first?.label, "Given name")
        } else if kind == "expired" || kind == "receipt" { XCTAssertTrue(model.proximityPresentation.isTerminal) }
        if showDisclosures {
            let content = screen.environment(\.walletDemoBranding, .default).tint(WalletDemoBranding.default.primary)
                .environment(\.locale, Locale(identifier: "en_US")).environment(\.sizeCategory, .accessibilityMedium)
            // Keep the selected fields and retention summary in the small viewport.
            try await captureWhenReady(
                content, id: "nearby.review.disclosures", config: .iPhoneSe, sizeCategory: .accessibilityMedium,
                isReady: { true }, failure: "Review not ready", scrollToBottom: true, scrollFraction: 0.52
            )
        } else {
            let id = kind.hasPrefix("reader.") || kind.hasPrefix("delivery.") ? kind : "nearby.\(kind)"
            try capture(screen, id: id, config: kind == "review" ? .iPhoneSe : .iPhone13,
                sizeCategory: kind == "review" ? .accessibilityMedium : .large)
        }
    }

    func testNearbyReady() async throws {
        let model = try await makeWalletVisualProximityModel(qrPayload: WalletVisualFixtures().nearbyQrPayload())
        defer { model.proximityPresentation.dismiss() }
        XCTAssertNotNil(model.proximityPresentation.qrPayload)
        let detector = try XCTUnwrap(CIDetector(ofType: CIDetectorTypeQRCode, context: nil,
            options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]))
        let screen = PresentView(viewModel: model)
            .environment(\.walletDemoBranding, .default).tint(WalletDemoBranding.default.primary)
            .environment(\.locale, Locale(identifier: "en_US")).environment(\.sizeCategory, .large)
        try await captureWhenReady(screen, id: "nearby.ready.qr", isReady: { model.proximityPresentation.qrPayload != nil },
            isImageReady: { image in
                guard let pixels = CIImage(image: image) else { return false }
                return detector.features(in: pixels).contains {
                    ($0 as? CIQRCodeFeature)?.messageString == model.proximityPresentation.qrPayload
                }
            }, failure: "The engagement QR must actually render and decode before capture")
        model.proximityPresentation.showEngagement(.nfc)
        XCTAssertEqual(model.proximityPresentation.displayedEngagement, .nfc)
        try capture(screen.environment(\.scenePhase, .inactive), id: "nearby.ready.nfc")
    }

    private func batchOffer(noneSelected: Bool) async throws {
        let fixtures = try WalletVisualFixtures()
        let model = makeModel()
        await model.readerTrustSettings.awaitPendingOperations()
        model.isReady = true
        model.statusMessage = ""
        model.offerPreview = try fixtures.offer()
        model.issuanceCopyCounts = try fixtures.copies().mapValues { noneSelected ? 0 : $0 }
        XCTAssertEqual(model.acceptOfferEnabled, !noneSelected)
        try capture(ReceiveView(viewModel: model),
                    id: noneSelected ? "batch.offer.none_selected" : "batch.offer.two_targets_three_copies")
    }

    private func makeModel(biometricAuthenticator: (any DemoBiometricAuthenticator)? = nil, pinStore: (any DemoPinStore)? = nil,
                           walletClient: any WalletClient = MockWalletClient(),
                           backgroundStatusScheduler: WalletDemoBackgroundStatusScheduler? = nil) -> WalletViewModel {
        WalletViewModel(
            walletID: "visual-settings",
            signingProtectionStore: InMemoryWalletDemoSigningProtectionStore(),
            walletClient: walletClient,
            backgroundStatusScheduler: backgroundStatusScheduler,
            readerTrustSettingsPersistence: InMemoryDemoReaderTrustSettingsPersistence(),
            identityDocumentRegistrationUpdate: {},
            pinStore: pinStore ?? InMemoryDemoPinStore(),
            biometricAuthenticator: biometricAuthenticator ?? FakeDemoBiometricAuthenticator(isAvailable: false)
        )
    }

    private func captureReview<Content: View>(_ view: Content, id: String, config: ViewImageConfig = .iPhone13,
                                              colorScheme: ColorScheme = .light, sizeCategory: ContentSizeCategory = .large,
                                              expected: Set<String>, scrollToBottom: Bool = false) async throws {
        var ready: Set<String> = []
        let content = view.environment(\.locale, Locale(identifier: "en_US"))
            .environment(\.timeZone, TimeZone(identifier: "UTC")!)
            .environment(\.colorScheme, colorScheme).environment(\.sizeCategory, sizeCategory)
            .environment(\.walletDemoBranding, .default).tint(WalletDemoBranding.default.primary)
            .onPreferenceChange(SharingReviewReadinessKey.self) { ready = Set($0.map(\.selection.id)) }
        try await captureWhenReady(content, id: id, config: config, colorScheme: colorScheme, sizeCategory: sizeCategory,
            isReady: { expected.isSubset(of: ready) }, failure: "Requested credential rows did not finish loading",
            readinessDescription: { "Expected \(expected.sorted()), rendered \(ready.sorted())" }, scrollToBottom: scrollToBottom)
    }

    private func captureWhenReady<Content: View>(_ content: Content, id: String, config: ViewImageConfig = .iPhone13,
                                                 colorScheme: ColorScheme = .light, sizeCategory: ContentSizeCategory = .large,
                                                 layoutDirection: LayoutDirection = .leftToRight,
                                                 isReady: () -> Bool, isImageReady: ((UIImage) -> Bool)? = nil,
                                                 failure: String, readinessDescription: () -> String = { "" },
                                                 scrollToBottom: Bool = false, scrollFraction: CGFloat = 1) async throws {
        // A hosted viewport change must not snapshot an intermediate native toolbar position.
        // Limit the UIKit override to this settled-state capture and restore the caller's setting.
        let animationsEnabled = UIView.areAnimationsEnabled
        UIView.setAnimationsEnabled(false)
        defer { UIView.setAnimationsEnabled(animationsEnabled) }
        let size = try XCTUnwrap(config.size)
        let host = WalletVisualHostingController(rootView: content.environment(\.sizeCategory, sizeCategory).environment(\.colorScheme, colorScheme)
            .environment(\.layoutDirection, layoutDirection).environment(\.locale, Locale(identifier: "en_US"))
            .environment(\.timeZone, TimeZone(identifier: "UTC")!)
            .environment(\.walletDemoBranding, .default).tint(WalletDemoBranding.default.primary)
            .environment(\.credentialStatusUI, try WalletVisualFixtures().noReferenceStatusContext()))
        host.scrollToBottom = scrollToBottom
        host.scrollFraction = scrollFraction
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let originalKeyWindow = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        window.overrideUserInterfaceStyle = colorScheme == .dark ? .dark : .light
        window.frame = CGRect(origin: .zero, size: size)
        window.rootViewController = host
        window.makeKeyAndVisible()
        defer { window.isHidden = true; window.rootViewController = nil; originalKeyWindow?.makeKey() }
        // Mount and lay out before waiting for SwiftUI tasks/preferences. Cold hosted simulators
        // can take longer than five seconds to schedule that first update. Readiness, not elapsed
        // time, still gates every capture; the deadline only bounds a genuine failure.
        window.layoutIfNeeded()
        host.view.layoutIfNeeded()
        let started = ProcessInfo.processInfo.systemUptime
        var readiness: [[String: Any]] = []
        var lastImage: UIImage?
        var frameGate = WalletVisualFrameGate()
        func renderAndCheckReadiness() -> Bool {
            host.view.layoutIfNeeded()
            let before = isReady()
            var rendered = false
            let image = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
                rendered = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
            }
            lastImage = image
            // Drawing commits pending SwiftUI preferences. Readiness must describe this rendered
            // frame, rather than a cached preference followed by a different diagnostic frame.
            let after = isReady()
            let contentReady = rendered && after && (isImageReady?(image) ?? true)
            let ready = frameGate.accept(image, contentReady: contentReady)
            let observation: [String: Any] = ["beforeRender": before, "afterRender": after,
                "rendered": rendered, "contentReady": contentReady, "ready": ready, "description": readinessDescription(),
                "elapsedMs": Int((ProcessInfo.processInfo.systemUptime - started) * 1000)]
            if readiness.last?["ready"] as? Bool != ready || before != after || readiness.isEmpty {
                readiness.append(observation)
            }
            return ready
        }
        let deadline = started + 30
        var ready = renderAndCheckReadiness()
        while !ready && ProcessInfo.processInfo.systemUptime < deadline {
            try await Task.sleep(nanoseconds: 10_000_000)
            ready = renderAndCheckReadiness()
        }
        let environment = ProcessInfo.processInfo.environment
        let diagnostic: [String: Any] = ["schemaVersion": 1, "id": id,
            "runId": environment["WALLET_VISUAL_RUN_ID"] ?? "",
            "sha": environment["WALLET_VISUAL_SHA"] ?? "",
            "fingerprint": environment["WALLET_VISUAL_FINGERPRINT"] ?? "",
            "ready": ready, "observations": readiness]
        let metadata = XCTAttachment(data: try JSONSerialization.data(withJSONObject: diagnostic, options: [.sortedKeys]),
            uniformTypeIdentifier: "public.json")
        metadata.name = "wallet-visual-readiness-\(id.replacingOccurrences(of: ".", with: "-")).json"
        metadata.lifetime = .keepAlways
        add(metadata)
        guard ready else {
            if let lastImage {
                let attachment = XCTAttachment(image: lastImage)
                attachment.name = "readiness-\(id)"
                attachment.lifetime = .keepAlways
                add(attachment)
            }
            return XCTFail("\(failure). \(readinessDescription())")
        }
        // Readiness must describe the requested scrolled frame, including its scroll-edge materials.
        if scrollToBottom {
            XCTAssertTrue(host.didScroll, "The compact fixture must overflow and scroll to its requested offset")
        }
        // Compare exactly the settled frame that passed readiness. Snapshotting the controller
        // again relays it out and can restart native scroll-edge/glass transitions.
        try capture(XCTUnwrap(lastImage), as: .image(precision: 1), id: id,
            colorScheme: colorScheme, sizeCategory: sizeCategory, layoutDirection: layoutDirection)
    }

    private func capture<Content: View>(_ view: Content, id: String, config: ViewImageConfig = .iPhone13,
                                      colorScheme: ColorScheme = .light, sizeCategory: ContentSizeCategory = .large,
                                      layoutDirection: LayoutDirection = .leftToRight,
                                      file: StaticString = #filePath, line: UInt = #line) throws {
        let content = view.environment(\.locale, Locale(identifier: "en_US"))
            .environment(\.timeZone, TimeZone(identifier: "UTC")!)
        .environment(\.credentialStatusUI, try WalletVisualFixtures().noReferenceStatusContext())
        .environment(\.colorScheme, colorScheme)
        .environment(\.sizeCategory, sizeCategory)
        .environment(\.walletDemoBranding, .default).tint(WalletDemoBranding.default.primary)
        .background(Color(.systemGroupedBackground))

        try capture(WalletVisualHostingController(rootView: content), id: id, config: config, colorScheme: colorScheme, sizeCategory: sizeCategory, layoutDirection: layoutDirection, file: file, line: line)
    }

    private func capture(_ controller: UIViewController, id: String, config: ViewImageConfig = .iPhone13,
                         colorScheme: ColorScheme = .light, sizeCategory: ContentSizeCategory = .large,
                         layoutDirection: LayoutDirection = .leftToRight,
                         file: StaticString = #filePath, line: UInt = #line) throws {
        try capture(controller, as: .image(on: config, drawHierarchyInKeyWindow: true, precision: 1),
            id: id, colorScheme: colorScheme, sizeCategory: sizeCategory, layoutDirection: layoutDirection,
            file: file, line: line)
    }

    private func capture<Value>(_ value: Value, as strategy: Snapshotting<Value, UIImage>, id: String,
                                colorScheme: ColorScheme = .light, sizeCategory: ContentSizeCategory = .large,
                                layoutDirection: LayoutDirection = .leftToRight,
                                file: StaticString = #filePath, line: UInt = #line) throws {
        let environment = ProcessInfo.processInfo.environment
        let record = environment["WALLET_VISUAL_RECORD"] == "1"
        let isCI = ["CI", "GITHUB_ACTIONS", "GITLAB_CI", "BUILD_BUILDID", "JENKINS_URL", "TEAMCITY_VERSION"]
            .contains { environment[$0] != nil }
        XCTAssertFalse(record && isCI, "CI must only verify reviewed baselines", file: file, line: line)
        guard !(record && isCI) else { return }
        var strategy = strategy
        let diffing = strategy.diffing
        let snapshotName = "native-ios"
        let baseline = URL(fileURLWithPath: "\(file)").deletingLastPathComponent()
            .appendingPathComponent("__Snapshots__/WalletVisualTests")
            .appendingPathComponent("\(id.replacingOccurrences(of: ".", with: "-")).\(snapshotName).png")
        let baselineData = try? Data(contentsOf: baseline)
        var actualData: Data?
        var actualSize: CGSize?
        var actualScale: CGFloat?
        let snapshot = strategy.snapshot
        strategy.snapshot = { value in
            snapshot(value).map { image in
                actualData = diffing.toData(image)
                actualSize = image.size
                actualScale = image.scale
                return image
            }
        }
        var compared = false
        // Compare the same PNG representation on both sides. Core Image's perceptual path is
        // inconsistent on the pinned simulator. Bound measured edge noise in each sRGB channel;
        // unlike a percentage tolerance this never ignores a small missing label or icon.
        strategy.diffing.diffV2 = { reference, actual in
            compared = true
            let decoded = diffing.fromData(diffing.toData(actual))
            if matchesWithinRasterNoise(reference, decoded) { return nil }
            return diffing.diffV2(reference, decoded)
        }
        let failure = verifySnapshot(of: value, as: strategy,
            named: snapshotName, record: record ? .all : .never,
            file: file, testName: id, line: line)
        if let actualData {
            let attachment = XCTAttachment(data: actualData, uniformTypeIdentifier: "public.png")
            attachment.name = "wallet-visual-actual-\(id.replacingOccurrences(of: ".", with: "-")).png"
            attachment.lifetime = .keepAlways
            add(attachment)
        }
        let receipt: [String: Any] = [
            "schemaVersion": 1, "id": id, "renderer": "swiftui", "kind": "deterministic",
            "test": name, "runId": environment["WALLET_VISUAL_RUN_ID"] ?? "",
            "sha": environment["WALLET_VISUAL_SHA"] ?? "",
            "fingerprint": environment["WALLET_VISUAL_FINGERPRINT"] ?? "",
            "mode": record ? "record" : "verify", "compared": compared,
            "result": record ? "recorded" : (failure == nil && compared ? "passed" : "failed"),
            "baselineDigest": baselineData.map(visualDigest) ?? "",
            "actualDigest": actualData.map(visualDigest) ?? "",
            "viewport": [actualSize?.width ?? 0, actualSize?.height ?? 0],
            "scale": actualScale ?? 0, "locale": "en-US", "theme": colorScheme == .dark ? "dark" : "light",
            "textSize": sizeCategory == .large ? "large" : sizeCategory == .accessibilityMedium ? "accessibilityMedium" : String(describing: sizeCategory),
            "timezone": TimeZone.current.identifier, "runtime": UIDevice.current.systemVersion,
            "layoutDirection": layoutDirection == .rightToLeft ? "rtl" : "ltr",
            "reducedMotion": UIAccessibility.isReduceMotionEnabled,
            "diagnostic": failure ?? ""
        ]
        let attachment = XCTAttachment(data: try JSONSerialization.data(withJSONObject: receipt, options: [.sortedKeys]),
            uniformTypeIdentifier: "public.json")
        attachment.name = "wallet-visual-receipt-\(id.replacingOccurrences(of: ".", with: "-")).json"
        attachment.lifetime = .keepAlways
        add(attachment)
        if let failure { XCTFail(failure, file: file, line: line) }
    }

}

private func visualDigest(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
}

/// Applies a test interaction after SnapshotTesting lays out the actual snapshot viewport.
@MainActor
private final class WalletVisualHostingController<Content: View>: UIHostingController<Content> {
    var scrollToBottom = false
    var scrollFraction: CGFloat = 1
    private(set) var didScroll = false

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        // Core Animation spinners run outside SwiftUI transactions. Freeze their layer clocks at
        // one frame only in the snapshot host; production loading indicators keep animating.
        freezeSpinners(view)
        // Initial mounting and nonanimated scrolling can animate native toolbar materials.
        // Static fixtures must capture their final frame; production motion is unchanged.
        defer { finishAnimations(view.layer) }
        guard scrollToBottom, let scroll = findScrollView(view) else { return }
        let bottom = scroll.contentSize.height - scroll.bounds.height + scroll.adjustedContentInset.bottom
        guard bottom > -scroll.adjustedContentInset.top else { return }
        let top = -scroll.adjustedContentInset.top
        let target = top + (bottom - top) * scrollFraction
        if scroll.contentOffset.y != target {
            scroll.setContentOffset(CGPoint(x: 0, y: target), animated: false)
        }
        didScroll = true
    }

    private func finishAnimations(_ layer: CALayer) {
        for key in layer.animationKeys() ?? [] {
            guard let animation = layer.animation(forKey: key)?.copy() as? CAAnimation,
                  animation.duration > 0,
                  animation.repeatCount == 0, animation.repeatDuration == 0, !animation.autoreverses else { continue }
            // Keep the animation's final presentation value: removing it can erase native glass.
            animation.speed = 0
            // The exact duration boundary wraps a paused animation to its initial frame.
            animation.timeOffset = animation.duration.nextDown
            animation.fillMode = .forwards
            animation.isRemovedOnCompletion = false
            layer.add(animation, forKey: key)
        }
        layer.sublayers?.forEach(finishAnimations)
    }

    private func freezeSpinners(_ view: UIView) {
        if view is UIActivityIndicatorView {
            view.layer.speed = 0
            view.layer.timeOffset = 0
        }
        view.subviews.forEach(freezeSpinners)
    }

    private func findScrollView(_ view: UIView) -> UIScrollView? {
        if let scroll = view as? UIScrollView { return scroll }
        return view.subviews.lazy.compactMap { self.findScrollView($0) }.first
    }
}

/// Every channel must stay within the measured iOS 27 SF Symbol edge noise (11/255); dimensions must match.
private func matchesWithinRasterNoise(_ reference: UIImage, _ actual: UIImage, maximumChannelDifference: Int = 11) -> Bool {
    guard let lhs = reference.cgImage, let rhs = actual.cgImage,
          lhs.width == rhs.width, lhs.height == rhs.height,
          let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) else { return false }
    let byteCount = lhs.width * lhs.height * 4
    func pixels(_ image: CGImage) -> [UInt8]? {
        var bytes = [UInt8](repeating: 0, count: byteCount)
        let drawn = bytes.withUnsafeMutableBytes { buffer -> Bool in
            guard let context = CGContext(data: buffer.baseAddress, width: image.width, height: image.height,
                bitsPerComponent: 8, bytesPerRow: image.width * 4, space: colorSpace,
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return false }
            context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
            return true
        }
        return drawn ? bytes : nil
    }
    guard let a = pixels(lhs), let b = pixels(rhs) else { return false }
    var index = 0
    while index < byteCount {
        if abs(Int(a[index]) - Int(b[index])) > maximumChannelDifference { return false }
        index += 1
    }
    return true
}

/// Content readiness alone does not establish that native materials have finished drawing.
private struct WalletVisualFrameGate {
    private var previous: UIImage?

    mutating func accept(_ image: UIImage, contentReady: Bool) -> Bool {
        defer { previous = contentReady ? image : nil }
        // Keep the same-run settling bound stricter than cross-run reference comparison.
        return contentReady && previous.map { matchesWithinRasterNoise($0, image, maximumChannelDifference: 6) } == true
    }
}

@MainActor
final class WalletVisualHostingTests: XCTestCase {
    func testMountAndScrollSettleTheSiblingToolbarBackdrop() throws {
        let scroll = UIScrollView(frame: CGRect(x: 0, y: 0, width: 100, height: 100))
        scroll.contentSize = CGSize(width: 100, height: 200)
        let backdrop = UIView(frame: CGRect(x: 150, y: 150, width: 20, height: 20))
        backdrop.backgroundColor = .black
        let content = UIView()
        content.backgroundColor = .white
        content.addSubview(scroll)
        content.addSubview(backdrop)
        let host = WalletVisualHostingController(rootView: VisualUIKitFixture(view: content).ignoresSafeArea())
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let originalKeyWindow = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 200, height: 200)
        window.rootViewController = host
        window.makeKeyAndVisible()
        defer { window.isHidden = true; window.rootViewController = nil; originalKeyWindow?.makeKey() }
        window.layoutIfNeeded()

        let fade = CABasicAnimation(keyPath: "opacity")
        fade.fromValue = 0
        fade.toValue = 1
        fade.duration = 60
        let finalFrame = UIGraphicsImageRenderer(size: CGSize(width: 1, height: 1)).image { context in
            UIColor.black.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 1, height: 1))
        }
        for scrollToBottom in [false, true] {
            backdrop.layer.add(fade, forKey: "toolbarBackdrop")
            host.scrollToBottom = scrollToBottom
            host.view.setNeedsLayout()
            host.view.layoutIfNeeded()
            let rendered = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
                XCTAssertTrue(window.drawHierarchy(in: window.bounds, afterScreenUpdates: true))
            }
            XCTAssertEqual(scroll.contentOffset.y, scrollToBottom ? 100 : -scroll.adjustedContentInset.top)
            let point = backdrop.convert(CGPoint(x: 10, y: 10), to: window)
            let pixel = try XCTUnwrap(rendered.cgImage?.cropping(to: CGRect(
                x: point.x * rendered.scale, y: point.y * rendered.scale, width: rendered.scale, height: rendered.scale)))
            XCTAssertTrue(matchesWithinRasterNoise(finalFrame, UIImage(cgImage: pixel)),
                "A toolbar outside the scroll view must settle on mount and after scrolling")
        }
    }
}

private struct VisualUIKitFixture: UIViewRepresentable {
    let view: UIView
    func makeUIView(context: Context) -> UIView { view }
    func updateUIView(_ uiView: UIView, context: Context) {}
}

@MainActor
final class WalletVisualComparatorTests: XCTestCase {
    func testFrameGateRequiresConsecutiveReadyFrames() throws {
        var gate = WalletVisualFrameGate()
        let settled = try image([100])
        XCTAssertFalse(gate.accept(settled, contentReady: true))
        XCTAssertTrue(gate.accept(settled, contentReady: true))
        XCTAssertFalse(gate.accept(settled, contentReady: false))
        XCTAssertFalse(gate.accept(settled, contentReady: true), "Lost readiness must discard the earlier frame")
        XCTAssertTrue(gate.accept(settled, contentReady: true))
    }

    func testFrameGateRejectsChangingMaterials() throws {
        var gate = WalletVisualFrameGate()
        XCTAssertFalse(gate.accept(try image([100]), contentReady: true))
        XCTAssertFalse(gate.accept(try image([107]), contentReady: true))
        XCTAssertTrue(gate.accept(try image([107]), contentReady: true))
    }

    func testChannelNoiseHasAnExactBound() throws {
        let reference = try image([100])
        XCTAssertTrue(matchesWithinRasterNoise(reference, try image([100])))
        XCTAssertTrue(matchesWithinRasterNoise(reference, try image([111])))
        XCTAssertFalse(matchesWithinRasterNoise(reference, try image([112])))
    }

    func testOneMissingDetailCannotHideInMatchingPixels() throws {
        let reference = Array(repeating: UInt8(100), count: 64)
        var actual = reference
        actual[63] = 200
        XCTAssertFalse(matchesWithinRasterNoise(try image(reference), try image(actual)))
    }

    func testDifferentDimensionsFail() throws {
        XCTAssertFalse(matchesWithinRasterNoise(try image([100]), try image([100, 100])))
    }

    private func image(_ levels: [UInt8]) throws -> UIImage {
        let pixels = levels.flatMap { level -> [UInt8] in [level, level, level, 255] }
        let provider = try XCTUnwrap(CGDataProvider(data: Data(pixels) as CFData))
        let colorSpace = try XCTUnwrap(CGColorSpace(name: CGColorSpace.sRGB))
        let cgImage = try XCTUnwrap(CGImage(width: levels.count, height: 1, bitsPerComponent: 8,
            bitsPerPixel: 32, bytesPerRow: levels.count * 4, space: colorSpace,
            bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue),
            provider: provider, decode: nil, shouldInterpolate: false, intent: .defaultIntent))
        return UIImage(cgImage: cgImage)
    }
}

private final class VisualAccessPinStore: DemoPinStore {
    private var pin = "1234"
    var failSaving = false
    var hasPin: Bool { true }
    var isBiometricUnlockEnabled = false
    var isBiometricSetupPending = false
    func verifyPin(_ value: String) async -> Bool { value == pin }
    func setPin(_ value: String) async throws {
        if failSaving { throw DemoPinRecordError.derivationFailed }
        pin = value
    }
    func clear() { pin = "" }
}
