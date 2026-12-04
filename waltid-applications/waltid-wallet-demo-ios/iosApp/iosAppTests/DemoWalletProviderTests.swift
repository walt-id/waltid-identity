import XCTest
@testable import iosApp
@testable import WalletSDK

final class DemoWalletProviderTests: XCTestCase {
    private let wallet = UUID().uuidString

    private func store(_ service: String = "demo.wallet.provider", name: String = "Example") -> DemoProviderStore {
        DemoProviderStore(walletID: wallet) {
            switch $0 {
            case "WALLET_PROVIDER_DISPLAY_NAME": name
            case "WALLET_PROVIDER_BASE_URL": "https://provider.example"
            case "WALLET_PROVIDER_SERVICE_PATH": service
            default: ""
            }
        }
    }

    override func tearDownWithError() throws {
        try store().clear()
    }

    func testInterruptedSetupRequiresConfirmationAndMovedPresetNeedsRepair() throws {
        let original = store()
        XCTAssertFalse(original.hasRecord)
        XCTAssertFalse(original.needsRepair)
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
        XCTAssertNil(try connection.bearerToken())
        XCTAssertNil(try moved.connection())
        XCTAssertFalse(moved.needsRepair)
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
        defer { try? second.clear() }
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
        try first.clear()
        XCTAssertFalse(first.hasRecord)
        XCTAssertEqual(try second.connection()?.bearerToken(), "second")
    }

    func testInvalidPresetAndUnreadableChoiceNeverSelectADefaultService() throws {
        XCTAssertTrue(store("").invalidPreset)
        XCTAssertTrue(store("bad path").invalidPreset)
        for origin in ["http://provider.example", "https://user@provider.example", "https://provider.example/path",
                       "https://provider.example?query", "https://provider.example#fragment"] {
            XCTAssertNil(DemoWalletProvider(name: "Demo", origin: origin, service: "demo.wallet.provider"))
        }
        UserDefaults.standard.set(Data("unknown".utf8), forKey: "wallet-provider-choice:\(wallet)")
        XCTAssertTrue(store().needsRepair)
        XCTAssertThrowsError(try store().connection())
        try store().stage(.none, token: "")
        try store().finishSetup()
        XCTAssertNil(try store().connection())
    }
}
