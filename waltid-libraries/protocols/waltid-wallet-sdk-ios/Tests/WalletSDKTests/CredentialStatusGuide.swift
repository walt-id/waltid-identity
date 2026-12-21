import WalletSDK

@MainActor
private protocol StatusScreen {
    func render(_ snapshot: CredentialStatusSnapshot)
    func showUnavailable()
    func retryLater(_ id: String)
    func reloadRows()
}

private extension StatusScreen {
    // doc-snippet:start swift-status
    func observe(_ wallet: Wallet) async {
        do {
            for try await snapshot in await wallet.credentialStatuses {
                guard !Task.isCancelled else { return }
                render(snapshot)
            }
        } catch {
            if !Task.isCancelled { showUnavailable() }
        }
    }

    func refresh(_ wallet: Wallet, id: String) async throws {
        do {
            let results = try await wallet.refreshCredentialStatuses(ids: [id], force: true)
            try Task.checkCancellation()
            for result in results {
                switch result.outcome {
                case .deferred: retryLater(result.reference.credentialID)
                case .removed, .unknown: reloadRows()
                case .completed, .unchanged: break
                }
            }
            let snapshot = try await wallet.credentialStatusSnapshot()
            try Task.checkCancellation()
            render(snapshot)
        } catch {
            if !Task.isCancelled { showUnavailable() }
            throw error
        }
    }

    func dismiss(_ wallet: Wallet, displayed: PendingCredentialStatusNotice) async throws {
        try await wallet.acknowledgeCredentialStatusNotice(
            credentialID: displayed.credentialID, version: displayed.version
        )
    }
    // doc-snippet:end swift-status
}

#if os(iOS)
private func cards(_ wallet: Wallet, selectedID: String) async throws {
    // doc-snippet:start swift-cards
    let rows = try await wallet.credentialSummaries()
    let locales = ["de-AT", "en"]
    let cards = rows.map { ($0.id, $0.display(preferredLocales: locales)) }
    let detail = try await wallet.credential(id: selectedID)
    let labels = detail.map { CredentialSummary($0).claimLabels(preferredLocales: locales) }
    // doc-snippet:end swift-cards
    _ = (cards, detail, labels)
}
#endif
