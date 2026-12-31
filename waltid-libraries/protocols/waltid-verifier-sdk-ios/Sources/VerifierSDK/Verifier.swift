import Foundation
@preconcurrency import VerifierCore

/// Owns at most one live verification. Call close when the host is dismissed.
public actor Verifier {
    private let core: any VerifierCore.Verifier
    private var closed = false
    private var starting = false
    private var active: ProximityVerificationSession?

    public init() { core = AppleVerifierKt.createVerifier() }

    /// Set to false for GATT-only exchanges with wallets that close streams early.
    public init(preferL2cap: Bool) {
        core = AppleVerifierKt.createVerifier(preferL2cap: preferL2cap)
    }

    public func capabilities(configuration: ProximityVerificationConfiguration) async throws -> ProximityVerificationCapabilities {
        guard !closed else { throw VerifierError.closed }
        let input = try configuration.core()
        do {
            let result = try await core.capabilities(configuration: input)
            return .init(unavailableReason: result.unavailableReason, unavailableCode: result.unavailableCode)
        } catch is CancellationError { throw CancellationError() }
        catch { throw VerifierError.unavailable }
    }

    public func startProximityVerification(
        configuration: ProximityVerificationConfiguration
    ) async throws -> ProximityVerificationSession {
        guard !closed else { throw VerifierError.closed }
        guard !starting, active?.finished != false else { throw VerifierError.busy }
        let input = try configuration.core()
        try Task.checkCancellation()
        starting = true
        defer { starting = false }
        // Acquire without inheriting cancellation so the returned handle can always be closed.
        let handle: any VerifierCore.ProximityVerificationSession
        do {
            handle = try await Task.detached { [core] in
                try await core.startProximityVerification(configuration: input)
            }.value
        } catch {
            throw closed ? VerifierError.closed : VerifierError.invalidConfiguration
        }
        let session = ProximityVerificationSession(handle)
        if closed || Task.isCancelled {
            await session.close()
            try Task.checkCancellation()
            throw VerifierError.closed
        }
        // A consumer may keep only the stream. Own its session until the terminal
        // state is delivered, then release the buffered disclosures even if idle.
        active = session
        Task { [weak self, weak session, observer = session.observer] in
            await observer.value
            if let session { await self?.release(session) }
        }
        return session
    }

    private func release(_ session: ProximityVerificationSession) {
        if active === session { active = nil }
    }

    public func close() async {
        closed = true
        await Task.detached { [core] in try? await core.close() }.value
    }
}

/// Single-use session. The stream delivers the terminal state before finishing.
public actor ProximityVerificationSession {
    public nonisolated let states: AsyncStream<ProximityVerificationState>
    private nonisolated let handle: any VerifierCore.ProximityVerificationSession
    fileprivate nonisolated let observer: Task<Void, Never>

    fileprivate nonisolated var finished: Bool {
        switch handle.state.value.phase {
        case .completed, .failed, .cancelled: return true
        default: return false
        }
    }

    fileprivate init(_ handle: any VerifierCore.ProximityVerificationSession) {
        self.handle = handle
        let (stream, output) = AsyncStream.makeStream(of: ProximityVerificationState.self, bufferingPolicy: .bufferingNewest(1))
        states = stream
        let observation = Task {
            for await state in handle.state {
                let value = state.native
                output.yield(value)
                if [.completed, .failed, .cancelled].contains(value.phase) { break }
            }
            output.finish()
        }
        observer = observation
        output.onTermination = { reason in
            if case .cancelled = reason {
                Task.detached { try? await handle.close() }
            }
        }
    }

    deinit {
        Task.detached { [handle] in try? await handle.close() }
    }

    public func submitQr(_ payload: String) async -> Bool {
        (try? await handle.submitQr(payload: payload).boolValue) ?? false
    }

    public func retryPrerequisites() async -> Bool {
        (try? await handle.retryPrerequisites().boolValue) ?? false
    }

    public func close() async {
        await Task.detached { [handle] in try? await handle.close() }.value
        await observer.value
    }
}

private extension ProximityVerificationConfiguration {
    func core() throws -> VerifierCore.ProximityVerificationConfiguration {
        guard let timeout = Int32(exactly: timeoutSeconds), timeout > 0, central || peripheral else {
            throw VerifierError.invalidConfiguration
        }
        return .init(
            documents: documents.map { document in
                .init(docType: document.docType, elements: document.elements.map {
                    .init(namespace: $0.namespace, name: $0.name, required: $0.required, intentToRetain: $0.intentToRetain)
                })
            },
            issuerRoots: issuerRoots.map(\.kotlin),
            engagement: engagement == .qr ? .qr : .nfc,
            identity: identity.map {
                AppleVerifierKt.bridgedReaderIdentity(chain: $0.chain.map(\.kotlin), signer: Signer($0))
            },
            central: central, peripheral: peripheral, timeoutSeconds: timeout,
            policies: Set(policies.map(\.core))
        )
    }
}

private final class Signer: AppleReaderSigner {
    private let identity: ReaderIdentity
    init(_ identity: ReaderIdentity) { self.identity = identity }

    func sign(payload: KotlinByteArray, completion: AppleSigningCompletion) -> any AppleSigningTask {
        let job = Task.detached { [identity] in
            let signature = try? await identity.sign(payload.data)
            completion.complete(signature: signature?.kotlin)
        }
        return SigningTask(job)
    }
}

private final class SigningTask: AppleSigningTask {
    private let job: Task<Void, Never>
    init(_ job: Task<Void, Never>) { self.job = job }
    func cancel() { job.cancel() }
}

private extension Data {
    var kotlin: KotlinByteArray {
        let buffer = KotlinByteArray(size: Int32(count))
        for (index, byte) in enumerated() {
            buffer.set(index: Int32(index), value: Int8(bitPattern: byte))
        }
        return buffer
    }
}

private extension KotlinByteArray {
    var data: Data { AppleVerifierKt.doCopyVerifierData(bytes: self) }
}

private extension VerifierCore.ProximityVerificationState {
    var native: ProximityVerificationState {
        .init(phase: phase.native, message: message, result: result.map { result in
            VerificationResult(verdict: result.verdict.native, documents: result.documents.map { document in
                VerifiedDocument(docType: document.docType, trusted: document.trusted,
                                 authentication: document.authentication, elements: document.elements.map {
                    VerifiedElement(namespace: $0.namespace, name: $0.name, source: $0.source,
                                    valueCbor: $0.valueCbor?.data, signedName: $0.signedName, ageOver: $0.ageOver?.boolValue, displayText: $0.displayText,
                                    binaryValue: $0.binaryValue?.data)
                })
            }, revocationChecked: result.revocationChecked, failedCheck: result.failedCheck, policies: result.policies.map {
                PolicyResult(docType: $0.docType, policy: $0.policy.native, outcome: $0.outcome.native, detail: $0.detail)
            })
        }, failure: failure?.native)
    }
}

private extension VerifierCore.VerificationPhase {
    var native: VerificationPhase {
        switch self {
        case .checkingPrerequisites: .checkingPrerequisites
        case .prerequisitesRequired: .prerequisitesRequired
        case .awaitingEngagement: .awaitingEngagement
        case .connecting: .connecting
        case .sendingRequest: .sendingRequest
        case .awaitingResponse: .awaitingResponse
        case .receivingResponse: .receivingResponse
        case .decodingResponse: .decodingResponse
        case .verifying: .verifying
        case .checkingStatus: .checkingStatus
        case .closing: .closing
        case .completed: .completed
        case .failed: .failed
        case .cancelled: .cancelled
        }
    }
}

private extension VerifierCore.VerificationVerdict {
    var native: VerificationVerdict {
        switch self {
        case .verified: .verified
        case .untrusted: .untrusted
        case .invalid: .invalid
        case .incomplete: .incomplete
        case .declined: .declined
        case .indeterminate: .indeterminate
        }
    }
}

private extension VerificationPolicy {
    var core: VerifierCore.VerificationPolicy {
        switch self {
        case .certificateProfile: .certificateProfile
        case .documentValidity: .documentValidity
        case .issuerJurisdiction: .issuerJurisdiction
        case .credentialStatus: .credentialStatus
        }
    }
}

private extension VerifierCore.VerificationPolicy {
    var native: VerificationPolicy {
        switch self {
        case .certificateProfile: .certificateProfile
        case .documentValidity: .documentValidity
        case .issuerJurisdiction: .issuerJurisdiction
        case .credentialStatus: .credentialStatus
        }
    }
}

private extension VerifierCore.PolicyOutcome {
    var native: PolicyOutcome {
        switch self {
        case .passed: .passed
        case .failed: .failed
        case .skipped: .skipped
        case .notApplicable: .notApplicable
        case .unavailable: .unavailable
        }
    }
}

private extension VerifierCore.VerificationFailure {
    var native: VerificationFailure {
        switch self {
        case .timeout: .timeout
        case .invalidEngagement: .invalidEngagement
        case .protocol: .protocolError
        case .peerResponse: .peerResponse
        case .signing: .signing
        case .transport: .transport
        }
    }
}
