import Foundation
import WalletSDK

enum PaymentSigningProof { case issuerInstructed, mdoc }

/// One rendering contract for issuer-instructed and legacy payments. It grants no consent.
struct PaymentDisplay: Identifiable {
    let id: String
    let title: String?
    let securityHint: String?
    let requiresUnsignedRequestWarning: Bool
    let fields: [PaymentDisplayField]
    var technical: [ClaimItem] = []
    var signingProof: PaymentSigningProof?
}

struct PaymentDisplayField: Identifiable {
    let item: ClaimItem
    let placement: PaymentConsentFieldPlacement
    var description: String? = nil
    var id: String { item.id }
}

// Keep these rendering groups aligned with the Compose demo; validated values, labels,
// locale and placement continue to come from the same wallet core.
enum PaymentDisplayGroup { case payee, amount, timing, terms, provider, other }

extension PaymentDisplayField {
    var paymentPath: [String] {
        guard item.pathComponents.dropFirst().first == "details" else { return item.pathComponents }
        let fields = Array(item.pathComponents.dropFirst(2))
        return fields.first == "payload" ? Array(fields.dropFirst()) : fields
    }
    var group: PaymentDisplayGroup {
        switch paymentPath.first {
        case "payee": .payee
        case "amount", "currency": .amount
        case "execution_date": .timing
        case "recurrence":
            switch paymentPath.dropFirst().first {
            case "start_date", "end_date", "number", "frequency": .timing
            case "mit_options": .terms
            default: .other
            }
        case "pisp": .provider
        default: .other
        }
    }
    var isLogo: Bool { paymentPath == ["payee", "logo"] }
    var isWebsite: Bool { paymentPath == ["payee", "website"] }
}

extension PaymentReviewState {
    var isMdoc: Bool {
        if case .mdoc = self { return true }
        return false
    }

    func displays(transactions: [ClaimGroup]) -> [PaymentDisplay] {
        var displays: [PaymentDisplay] = []
        if let consent {
            displays.append(PaymentDisplay(id: consent.revision, title: consent.title, securityHint: consent.securityHint,
                requiresUnsignedRequestWarning: consent.requiresUnsignedRequestWarning,
                fields: consent.fields.enumerated().map { index, field in
                    PaymentDisplayField(item: ClaimItem(path: ClaimItemPath(id: "payment").indexedChild(index),
                        pathComponents: field.path, label: field.label, value: field.displayValue, rawValue: field.value),
                        placement: field.placement, description: field.description)
                }, signingProof: .issuerInstructed))
        }
        // An unresolved/rejected TS-12 consent must never fall back to transaction values.
        for transaction in transactions where transaction.transactionType != "urn:eudi:sca:payment:1" || isMdoc {
            displays.append(PaymentDisplay(id: transaction.id, title: nil, securityHint: nil, requiresUnsignedRequestWarning: transaction.transactionType == "urn:eudi:sca:payment:1" && unsigned,
                fields: transaction.items.filter { $0.pathComponents.dropFirst().first == "details" }.map {
                    PaymentDisplayField(item: $0, placement: $0.isPaymentSummary ? .prominent : .main)
                }, technical: transaction.items.filter { $0.pathComponents.dropFirst().first != "details" },
                signingProof: transaction.transactionType == "urn:eudi:sca:payment:1" && isMdoc ? .mdoc : nil))
        }
        return displays
    }
}

private let paymentTimestampPaths: Set<[String]> = [
    ["date_time"], ["execution_date"], ["recurrence", "start_date"], ["recurrence", "end_date"],
]

private extension PaymentConsentField {
    var displayValue: DisplayValue {
        guard paymentTimestampPaths.contains(path), let instant = WalletInstant.parseTimestamp(value) else {
            return .text(value)
        }
        return .instant(instant)
    }
}

extension PaymentDisplay {
    func amountAction() -> String? {
        guard !fields.contains(where: {
            $0.paymentPath.first == "recurrence" ||
                ($0.paymentPath == ["amount_estimated"] && !["false", "no", "nein"].contains($0.item.rawValue?.lowercased() ?? ""))
        }) else { return nil }
        func uniqueVisibleValue(_ key: String) -> String? {
            let matching = fields.filter { ($0.placement == .main || $0.placement == .prominent) && $0.paymentPath == [key] }
            guard matching.count == 1, let value = matching.first?.item.rawValue, !value.isEmpty else { return nil }
            return value
        }
        guard let amount = uniqueVisibleValue("amount"), let currency = uniqueVisibleValue("currency") else { return nil }
        if currency == "EUR" { return String(localized: "Pay €\(amount)", bundle: .module) }
        return String(localized: "Pay \(amount) \(currency)", bundle: .module)
    }
}

extension SharingRequest {
    public func unsignedStatusPaymentAction(payment: PaymentReviewState, claimReview: ClaimReviewState = .legacy) -> String? {
        guard payment.unsigned else { return nil }
        let displays: [PaymentDisplay]
        if let transactions = claimReview.previous?.transactions {
            let payments = transactions.filter { $0.group.isPaymentTransaction }
            guard payments.count == 1, let selected = payments.first else { return nil }
            displays = selected.payment.displays(transactions: [selected.group])
        } else {
            let payments = transactionData.filter(\.isPaymentTransaction)
            guard payments.count <= 1 else { return nil }
            displays = payment.displays(transactions: payments)
        }
        guard displays.count == 1, let display = displays.first else { return nil }
        return display.amountAction()
    }

    public var hasPaymentTransaction: Bool { transactionData.contains(where: \.isPaymentTransaction) }
}

extension ClaimGroup {
    var isPaymentTransaction: Bool {
        transactionType == "urn:eudi:sca:payment:1" || transactionType == "org.waltid.transaction-data.payment-authorization"
    }
}

private extension ClaimItem {
    var isPaymentSummary: Bool {
        let fields = Array(pathComponents.dropFirst(2))
        let path = fields.first == "payload" ? Array(fields.dropFirst()) : fields
        return pathComponents.dropFirst().first == "details" &&
            [["amount"], ["currency"], ["payee"], ["payee", "name"]].contains(path)
    }
}
