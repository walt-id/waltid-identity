import SwiftUI
import WalletDemoSharingUI

struct DigitalCredentialsSettingsView: View {
    @Binding var showWalletReview: Bool

    var body: some View {
        List {
            Section {
                Toggle("Skip status checks", isOn: Binding(
                    get: { !showWalletReview }, set: { showWalletReview = !$0 }
                ))
                    .accessibilityIdentifier(WalletAccessibilityID.settingsShowDcApiPreview)
            } footer: {
                Text("You still review and approve what you share. Requires iOS 26 or later and a compatible app or browser.")
            }
        }
        .frame(maxWidth: 640)
        .frame(maxWidth: .infinity)
        .background(Color(uiColor: .systemGroupedBackground))
        .navigationTitle("Digital Credentials API")
        .navigationBarTitleDisplayMode(.inline)
    }
}
