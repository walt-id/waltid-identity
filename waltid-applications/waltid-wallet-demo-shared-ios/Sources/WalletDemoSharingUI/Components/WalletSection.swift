import SwiftUI

/// Grouped information uses the same surfaces and hierarchy as native settings.
public struct WalletSection<Content: View>: View {
    private let title: String?
    private let subtitle: String?
    private let titleIdentifier: String?
    private let content: Content
    private let background: Color

    public init(_ title: String? = nil, titleIdentifier: String? = nil, subtitle: String? = nil, background: Color = Color(.secondarySystemGroupedBackground), @ViewBuilder content: () -> Content) {
        self.subtitle = subtitle
        self.title = title
        self.titleIdentifier = titleIdentifier
        self.content = content()
        self.background = background
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if let title {
                Text(title)
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.secondary)
                    .padding(.horizontal, 16)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier(titleIdentifier ?? "")
            }
            if let subtitle {
                Text(subtitle)
                    .font(.footnote).foregroundStyle(.secondary)
                    .padding(.horizontal, 16)
            }
            content
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(background)
                .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
        }
    }
}
