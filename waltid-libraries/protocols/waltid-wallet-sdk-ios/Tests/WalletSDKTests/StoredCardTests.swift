import XCTest
// doc-snippet:start swift-card-payload
import Foundation
import WalletSDK

private struct CardPayload: Codable {
    let signed: String
    let format: String
    let label: String?
    let addedAt: Date?
    let metadata: String?
    let binding: String?
}

private func encodePayload(_ card: StoredCredential) throws -> Data {
    try JSONEncoder().encode(CardPayload(
        signed: card.serializedCredential, format: card.format, label: card.label,
        addedAt: card.addedAt, metadata: card.metadataJSON, binding: card.holderKeyBindingJSON
    ))
}

private func decodeCard(id: String, bytes: Data) throws -> StoredCredential {
    let row = try JSONDecoder().decode(CardPayload.self, from: bytes)
    return StoredCredential(
        id: id, serializedCredential: row.signed, format: row.format, label: row.label,
        addedAt: row.addedAt, metadataJSON: row.metadata, holderKeyBindingJSON: row.binding
    )
}
// doc-snippet:end swift-card-payload

final class StoredCardTests: XCTestCase {
    func testReloadPreservesOpaqueContentsAndRejectsDamagedRows() throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: file) }
        let card = StoredCredential(
            id: "pid", serializedCredential: "signed~disclosure~", format: "dc+sd-jwt",
            label: "Personal", addedAt: Date(timeIntervalSince1970: 1_800_000_000.125),
            metadataJSON: #"{"display": {"issuer":"Example"}}"#, holderKeyBindingJSON: #"{"opaque":1}"#
        )
        try encodePayload(card).write(to: file, options: .atomic)
        XCTAssertEqual(try decodeCard(id: card.id, bytes: Data(contentsOf: file)), card)
        XCTAssertThrowsError(try decodeCard(id: card.id, bytes: Data("{".utf8)))
    }
}
