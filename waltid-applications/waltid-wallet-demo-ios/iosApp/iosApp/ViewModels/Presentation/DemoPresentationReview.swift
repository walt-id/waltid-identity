import Foundation
import WalletSDK

final class DemoPresentationReview: Sendable {
    let claims: ReviewedPresentationClaims
    let statuses: [CredentialStatusRecord]
    let mockPayment: PaymentConsent?
    let transactions: [ReviewedTransaction]?
    let submit: @Sendable () async throws -> PresentationResult

    init(claims: ReviewedPresentationClaims, statuses: [CredentialStatusRecord], mockPayment: PaymentConsent? = nil,
         transactions: [ReviewedTransaction]? = nil,
         submit: @escaping @Sendable () async throws -> PresentationResult) {
        self.claims = claims
        self.statuses = statuses
        self.mockPayment = mockPayment
        self.transactions = transactions
        self.submit = submit
    }
}

struct PresentationStatusRefresh: Equatable {
    enum Phase: Equatable { case checking, awaitingRender }
    let id: UUID
    let credentialID: String
    let phase: Phase
}
