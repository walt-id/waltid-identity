import Foundation
import WalletSDK

final class DemoPresentationReview: Sendable {
    let claims: ReviewedPresentationClaims?
    let statuses: [CredentialStatusRecord]
    let payment: PaymentConsent?
    let submit: @Sendable () async throws -> PresentationResult

    init(claims: ReviewedPresentationClaims?, statuses: [CredentialStatusRecord], payment: PaymentConsent?,
         submit: @escaping @Sendable () async throws -> PresentationResult) {
        self.claims = claims
        self.statuses = statuses
        self.payment = payment
        self.submit = submit
    }
}

struct PresentationStatusRefresh: Equatable {
    enum Phase: Equatable { case checking, awaitingRender }
    let id: UUID
    let credentialID: String
    let phase: Phase
}
