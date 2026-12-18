import SwiftUI

/// A grouped settings-style row for a detail destination.
public struct WalletNavigationRow: View {
    private let title: String
    private let subtitle: String?
    private let trailingText: String?
    private let symbol: String
    private let action: () -> Void

    public init(_ title: String, subtitle: String? = nil, symbol: String = "info.circle", trailingText: String? = nil, action: @escaping () -> Void) {
        self.title = title
        self.subtitle = subtitle
        self.symbol = symbol
        self.trailingText = trailingText
        self.action = action
    }

    public var body: some View {
        Button(action: action) {
            HStack(spacing: 12) {
                Image(systemName: symbol).frame(width: 24).accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 4) {
                    Text(title).font(.body).foregroundStyle(.primary)
                    if let subtitle { Text(subtitle).font(.footnote).foregroundStyle(.secondary) }
                }.frame(maxWidth: .infinity, alignment: .leading)
                if let trailingText { Text(trailingText).font(.caption.monospacedDigit()).foregroundStyle(.secondary) }
                Image(systemName: "chevron.forward").font(.footnote).foregroundStyle(.tint).accessibilityHidden(true)
            }
            .padding(16)
            .frame(minHeight: 56)
            .contentShape(Rectangle())
        }.buttonStyle(.plain)
    }
}
