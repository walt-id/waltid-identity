import XCTest
@testable import iosApp
@testable import WalletSDK

final class DemoWalletProviderTests: XCTestCase {
    private let wallet = UUID().uuidString

    private func store(_ service: String = "demo.wallet.provider", name: String = "Example") -> DemoProviderStore {
        DemoProviderStore(walletID: wallet, settings: {
            switch $0 {
            case "WALLET_PROVIDER_DISPLAY_NAME": name
            case "WALLET_PROVIDER_BASE_URL": "https://provider.example"
            case "WALLET_PROVIDER_SERVICE_PATH": service
            default: ""
            }
        })
    }

    override func tearDownWithError() throws {
        try store().setResetting(true)
        try store().finishReset {}
    }

    func testInterruptedSetupRequiresConfirmationAndMovedPresetNeedsRepair() throws {
        let original = store()
        XCTAssertFalse(original.hasRecord)
        XCTAssertTrue(original.needsRepair)
        original.beginSetup()
        XCTAssertThrowsError(try store().connection())
        let selected = DemoProviderChoice.preset(try XCTUnwrap(original.preset).id)
        try original.edit(selected)
        try store().finishSetup()
        XCTAssertEqual(store().choice, selected)
        XCTAssertThrowsError(try store().connection())
        try original.stage(selected, token: "temporary")
        XCTAssertThrowsError(try store().connection())
        try store().finishSetup()
        let connection = try XCTUnwrap(store(name: "Renamed").connection())
        XCTAssertEqual(try connection.bearerToken(), "temporary")
        let moved = store("demo.other.provider")
        XCTAssertTrue(moved.needsRepair)
        XCTAssertThrowsError(try moved.connection())
        try moved.stage(.none, token: "")
        try moved.finishSetup()
        XCTAssertThrowsError(try connection.bearerToken())
        XCTAssertNil(try moved.connection())
        XCTAssertFalse(moved.needsRepair)
    }

    func testMissingSessionCannotTurnIntoAnonymousAccess() throws {
        // Simulate restoring public preferences without the device-only Keychain item.
        let restored = DemoProviderStore(walletID: wallet, saveSession: { _, _ in true })
        let provider = try XCTUnwrap(store().preset)
        try restored.stage(.custom(provider), token: "temporary")
        try restored.finishSetup()
        let connection = try XCTUnwrap(restored.connection())
        XCTAssertThrowsError(try connection.bearerToken()) { XCTAssertEqual($0 as? DemoProviderRepair, .replaceSession) }
        try store().updateSession(provider, token: "")
        XCTAssertNil(try connection.bearerToken())
    }

    func testOnlyUnfinishedSetupCanDiscardAStagedSession() throws {
        let first = store()
        let choice = DemoProviderChoice.preset(try XCTUnwrap(first.preset).id)
        first.beginSetup()
        XCTAssertTrue(first.isSettingUp)
        try first.stage(choice, token: "temporary")
        XCTAssertTrue(store().isSettingUp)
        try store().discardStagedSession()
        XCTAssertEqual(store().choice, choice)
        try store().finishSetup()
        XCTAssertThrowsError(try store().connection())

        try first.stage(choice, token: "confirmed")
        try first.finishSetup()
        XCTAssertFalse(store().isSettingUp)
        try store().discardStagedSession()
        XCTAssertEqual(try store().connection()?.bearerToken(), "confirmed")
    }

    func testCustomSessionChangesOnTheNextReadAndStaysWithItsWallet() throws {
        let first = store()
        let second = DemoProviderStore(walletID: UUID().uuidString)
        defer {
            try? second.setResetting(true)
            try? second.finishReset {}
        }
        let provider = try XCTUnwrap(first.preset)
        for record in [first, second] {
            try record.stage(.custom(provider), token: "")
            try record.finishSetup()
        }
        let connection = try XCTUnwrap(first.connection())
        try first.updateSession(provider, token: "first")
        try second.updateSession(provider, token: "second")
        XCTAssertEqual(try connection.bearerToken(), "first")
        try first.updateSession(provider, token: "replacement")
        XCTAssertEqual(try connection.bearerToken(), "replacement")
        try first.updateSession(provider, token: "")
        XCTAssertNil(try connection.bearerToken())
        try first.setResetting(true)
        try first.finishReset {}
        XCTAssertFalse(first.hasRecord)
        XCTAssertEqual(try second.connection()?.bearerToken(), "second")
    }

    func testPortsOnEntryAndRestoringAnInvalidDestination() throws {
        func provider(_ port: String) -> DemoWalletProvider? {
            DemoWalletProvider(name: "Demo", origin: "https://provider.example" + port, service: "demo.wallet.provider")
        }
        for port in ["", ":1", ":443", ":65535"] { XCTAssertNotNil(provider(port)) }
        for port in [":", ":0", ":65536", ":99999"] { XCTAssertNil(provider(port)) }

        let original = store()
        try original.stage(.custom(XCTUnwrap(provider(":65535"))), token: "temporary")
        try original.finishSetup()
        let key = "wallet-provider-choice.v1:" + wallet
        let saved = try XCTUnwrap(UserDefaults.standard.data(forKey: key))
        let invalid = String(decoding: saved, as: UTF8.self).replacingOccurrences(of: ":65535", with: ":65536")
        UserDefaults.standard.set(Data(invalid.utf8), forKey: key)
        let reopened = store()
        XCTAssertTrue(reopened.needsRepair)
        XCTAssertThrowsError(try reopened.connection())
        try reopened.stage(.custom(XCTUnwrap(provider(":443"))), token: "")
        try reopened.finishSetup()
        XCTAssertFalse(reopened.needsRepair)
        XCTAssertNil(try reopened.connection()?.bearerToken())
    }

    func testInvalidPresetAndUnreadableChoiceNeverSelectADefaultService() throws {
        XCTAssertTrue(store("").invalidPreset)
        XCTAssertTrue(store("bad path").invalidPreset)
        for origin in ["http://provider.example", "https://user@provider.example", "https://provider.example/path",
                       "https://provider.example?query", "https://provider.example#fragment"] {
            XCTAssertNil(DemoWalletProvider(name: "Demo", origin: origin, service: "demo.wallet.provider"))
        }
        UserDefaults.standard.set(Data("unknown".utf8), forKey: "wallet-provider-choice.v1:\(wallet)")
        XCTAssertTrue(store().needsRepair)
        XCTAssertThrowsError(try store().connection()) { XCTAssertEqual($0 as? DemoProviderRepair, .confirmDestination) }
        try store().stage(.none, token: "")
        try store().finishSetup()
        XCTAssertNil(try store().connection())
    }
}
