import SwiftUI

/// Credential content pushes technical information within its existing navigation owner.
public struct CredentialDetailsView: View {
    public let details: CredentialDetails
    @State private var technicalOpen = false
    private let restoredTechnicalPage: Binding<Bool>?

    public init(details: CredentialDetails, technicalPage: Binding<Bool>? = nil) {
        self.details = details
        self.restoredTechnicalPage = technicalPage
    }

    public var body: some View {
        let isPresented = restoredTechnicalPage ?? $technicalOpen
        CredentialDetailsBody(details: details, onTechnicalDetails: { isPresented.wrappedValue = true })
            .walletDetailDestination(isPresented: isPresented) {
                WalletDetailPage(String(localized: "Technical details", bundle: .module)) {
                    CredentialTechnicalInformation(details: details)
                }
            }
    }
}
