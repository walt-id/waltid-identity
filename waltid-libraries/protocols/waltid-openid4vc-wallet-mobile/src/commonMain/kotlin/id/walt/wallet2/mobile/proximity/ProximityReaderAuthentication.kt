package id.walt.wallet2.mobile.proximity

/** Scope covered by one reader-authentication statement. */
public sealed interface ProximityReaderAuthenticationScope {
    /**
     * A verified or attempted statement for exactly one document request.
     *
     * @constructor Use the nonnegative, zero-based index in the reader's request, including when several
     * documents have the same type.
     */
    public data class Document(
        /** Nonnegative zero-based document request index. */
        public val index: Int,
    ) : ProximityReaderAuthenticationScope {
        init { require(index >= 0) }
    }

    /** A statement covering the complete device request. */
    public data object WholeRequest : ProximityReaderAuthenticationScope
}

/** Cryptographic validity of reader authentication, kept separate from trust. */
public enum class ProximityReaderAuthenticationValidity {
    /** The request supplied no authentication statement for this scope. */
    Absent,
    /** The wallet could not parse the supplied statement. */
    Malformed,
    /** The statement parsed but failed cryptographic verification. */
    Invalid,
    /**
     * The statement verified for its scope. Inspect the separate trust decision before identifying the reader.
     */
    Valid,
}

/** Scope-aware summary for the reviewed documents; raw statement evidence remains available. */
public enum class ProximityReaderAuthenticationSummary {
    /** No reader-authentication statement was supplied. */
    Absent,
    /** At least one supplied statement could not be parsed. */
    Malformed,
    /** At least one supplied statement failed cryptographic verification. */
    Invalid,
    /** At least one verified reader statement was revoked. */
    Revoked,
    /** Some reviewed documents lack valid authentication coverage. */
    Partial,
    /** Every document is authenticated, but trusted coverage is incomplete. */
    ValidButUntrusted,
    /** Every document is covered by trusted document or whole-request authentication. */
    Trusted,
}

/** Trust outcome after valid reader authentication. */
public enum class ProximityReaderTrustState {
    /** No trust decision applies, for example when the request has no valid reader signature. */
    NotEvaluated,
    /** The signature verified but the configured policy did not establish trust. */
    ValidButUntrusted,
    /** A certificate in the selected reader path is revoked. This blocks disclosure under either policy. */
    Revoked,
    /** The configured policy accepts this authenticated reader. Check which requests the statement covers. */
    Trusted,
}

/** Result of validating the reader certificate path against explicitly configured trust material. */
public enum class ProximityReaderCertificatePathState {
    /** The trust evaluator did not assess the certificate path. */
    NotEvaluated,
    /** The path could not be linked to a configured authority. */
    UnknownAuthority,
    /** The path failed certificate validation. */
    Invalid,
    /**
     * The path validated against a configured authority. Revocation and product trust are separate decisions.
     */
    Valid,
}

/** Reader-certificate revocation fact, kept independent from path validity and product trust. */
public enum class ProximityReaderRevocationState {
    /** No reader status check ran. The configured policy can still establish trust. */
    NotChecked,
    /** Current evidence cleared the configured scope only. List signer status is separate. */
    Good,
    /** The evaluator found revocation evidence for a certificate on the reader path. */
    Revoked,
    /** Required status was inconclusive. Trust is withheld, so only permissive review can rely on this statement. */
    Indeterminate,
}

/** Optional RICAL evidence fact. A match never establishes product trust by itself. */
public enum class ProximityRicalState {
    /** No reader certificate list evaluation was performed. */
    NotEvaluated,
    /** The configured reader certificate list could not be obtained. */
    Unavailable,
    /** The supplied reader certificate list failed validation. */
    Invalid,
    /** The list supplied no matching authority for this reader. */
    NoMatchingAuthority,
    /** The evaluator matched an authority in the list. Consult the separate trust decision. */
    Matched,
}

/**
 * The wallet supplies this evidence after verifying a request signature. Direct construction verifies nothing.
 *
 * @constructor Supply the verified scope and a nonempty, leaf-first certificate chain. Number statements from
 * zero within that scope.
 */
public data class ProximityReaderEvidence(
    /** Request scope covered by the verified statement. */
    public val scope: ProximityReaderAuthenticationScope,
    /** DER certificates in leaf-first order, encoded as unpadded Base64URL. */
    public val certificateChainDerBase64Url: List<String>,
    /** Zero-based statement index within the authentication scope. */
    public val authenticationIndex: Int = 0,
) {
    init {
        require(authenticationIndex >= 0)
        require(certificateChainDerBase64Url.isNotEmpty()) {
            "Verified reader evidence requires a certificate chain"
        }
        require(certificateChainDerBase64Url.all(String::isNonEmptyBase64Url)) {
            "Reader certificates must be non-empty unpadded Base64URL values"
        }
    }
}

/**
 * Trust decision supplied by the hosting wallet application.
 *
 * @constructor Report an evaluated decision. Trusted and revoked outcomes require a valid path. Revoked status
 * must agree with the revocation evidence, and indeterminate revocation precludes trust.
 */
public data class ProximityReaderTrustDecision(
    /** Product trust outcome. */
    public val state: ProximityReaderTrustState,
    /** Result of path validation against configured trust material. */
    public val certificatePath: ProximityReaderCertificatePathState =
        ProximityReaderCertificatePathState.NotEvaluated,
    /** Independently evaluated certificate revocation fact. */
    public val revocation: ProximityReaderRevocationState =
        ProximityReaderRevocationState.NotChecked,
    /** Optional RICAL evidence fact. */
    public val rical: ProximityRicalState = ProximityRicalState.NotEvaluated,
    /** Reader name from the verified leaf or app policy. Identify the reader only for [ProximityReaderTrustState.Trusted]. */
    public val displayName: String? = null,
    /** Display-safe explanation of the decision. */
    public val reason: String? = null,
    /** Label of the matched Reader CA or list authority. Never use this as the reader's identity. */
    public val authorityName: String? = null,
) {
    init {
        require(authorityName == null || authorityName.isNotBlank())
        require(displayName == null || displayName.isNotBlank())
        require(reason == null || reason.isNotBlank())
        validateReaderTrustFacts(state, certificatePath, revocation, rical)
    }
}

/**
 * Application policy after request signature verification. See
 * [the reader deployment guide](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#require-a-trusted-reader-and-current-status).
 */
public fun interface ProximityReaderTrustEvaluator {
    /**
     * Own the checks behind the decision, including independent anchors, certificate profile and any
     * required status. Calls may repeat before consent or delivery. Bound I/O and propagate cancellation.
     * Return untrusted for insufficient evidence, with a safe explanation. A thrown exception stops review.
     */
    public suspend fun evaluate(
        evidence: ProximityReaderEvidence,
    ): ProximityReaderTrustDecision
}

/**
 * Display-safe reader authentication and trust fact for holder consent.
 *
 * @constructor Associate an outcome with its precise scope and zero-based position. Only verified statements can
 * carry a trust decision.
 */
public data class ProximityReaderAuthentication(
    /** Request scope covered by this authentication statement. */
    public val scope: ProximityReaderAuthenticationScope,
    /** Only valid authentication carries evaluated trust facts. */
    public val outcome: ProximityReaderAuthenticationOutcome,
    /** Zero-based statement index within the authentication scope. */
    public val authenticationIndex: Int = 0,
    /**
     * Zero-based identifier for the signing leaf within this request. Equal values group signatures
     * by certificate even when names collide. Null means no known signer. Never compare across requests.
     */
    public val readerIndex: Int? = null,
) {
    init {
        require(authenticationIndex >= 0)
        require(readerIndex == null || (readerIndex >= 0 && outcome is ProximityReaderAuthenticationOutcome.Valid))
    }

    /** Display validity derived from the outcome. */
    public val validity: ProximityReaderAuthenticationValidity
        get() = when (outcome) {
            ProximityReaderAuthenticationOutcome.Absent -> ProximityReaderAuthenticationValidity.Absent
            is ProximityReaderAuthenticationOutcome.Malformed -> ProximityReaderAuthenticationValidity.Malformed
            is ProximityReaderAuthenticationOutcome.Invalid -> ProximityReaderAuthenticationValidity.Invalid
            is ProximityReaderAuthenticationOutcome.Valid -> ProximityReaderAuthenticationValidity.Valid
        }

    /** Display trust state; authentication failure has no evaluated trust decision. */
    public val trust: ProximityReaderTrustState
        get() = decision?.state ?: ProximityReaderTrustState.NotEvaluated

    /** Independently evaluated certificate-path fact. */
    public val certificatePath: ProximityReaderCertificatePathState
        get() = decision?.certificatePath ?: ProximityReaderCertificatePathState.NotEvaluated

    /** Independently evaluated revocation fact. */
    public val revocation: ProximityReaderRevocationState
        get() = decision?.revocation ?: ProximityReaderRevocationState.NotChecked

    /** Independently evaluated RICAL fact. */
    public val rical: ProximityRicalState
        get() = decision?.rical ?: ProximityRicalState.NotEvaluated

    /** Reader name only for a trusted statement. Check [scope] before using it for a document. */
    public val displayName: String? get() = decision?.takeIf { it.state == ProximityReaderTrustState.Trusted }?.displayName

    /** Matched authority label, separate from the reader's identity and trust state. */
    public val authorityName: String? get() = decision?.authorityName

    /** Display-safe authentication or trust explanation. */
    public val reason: String?
        get() = when (outcome) {
            ProximityReaderAuthenticationOutcome.Absent -> null
            is ProximityReaderAuthenticationOutcome.Malformed -> outcome.reason
            is ProximityReaderAuthenticationOutcome.Invalid -> outcome.reason
            is ProximityReaderAuthenticationOutcome.Valid -> outcome.trust.reason
        }

    private val decision: ProximityReaderTrustDecision?
        get() = (outcome as? ProximityReaderAuthenticationOutcome.Valid)?.trust
}

/** Authentication result whose trust payload exists only after successful verification. */
public sealed interface ProximityReaderAuthenticationOutcome {
    /** No authentication statement was supplied. */
    public data object Absent : ProximityReaderAuthenticationOutcome
    /**
     * The statement could not be parsed.
     *
     * @constructor Give a nonblank display-safe reason why the statement could not be parsed.
     */
    public data class Malformed(
        /** Display-safe parsing failure. */
        public val reason: String,
    ) : ProximityReaderAuthenticationOutcome {
        init { require(reason.isNotBlank()) }
    }

    /**
     * Cryptographic authentication failed.
     *
     * @constructor Give a nonblank display-safe reason why the parsed statement failed verification.
     */
    public data class Invalid(
        /** Display-safe verification failure. */
        public val reason: String,
    ) : ProximityReaderAuthenticationOutcome {
        init { require(reason.isNotBlank()) }
    }

    /**
     * Verified authentication with independent application trust facts.
     *
     * @constructor Attach the app's trust decision after cryptographic verification. A verified reader can still
     * be untrusted.
     */
    public data class Valid(
        /** Evaluated application trust, or the explicit not-evaluated default. */
        public val trust: ProximityReaderTrustDecision,
    ) :
        ProximityReaderAuthenticationOutcome
}

/** Default policy: validity is reported, but no reader certificate becomes trusted implicitly. */
public object UnconfiguredProximityReaderTrustEvaluator :
    ProximityReaderTrustEvaluator {
    /** Returns valid-but-untrusted because no application trust policy is configured. */
    override suspend fun evaluate(
        evidence: ProximityReaderEvidence,
    ): ProximityReaderTrustDecision = ProximityReaderTrustDecision(
        state = ProximityReaderTrustState.ValidButUntrusted,
        reason = "No reader trust policy is configured",
    )
}

/** Document index derived from the scope, without an independent nullable constructor argument. */
internal val ProximityReaderAuthenticationScope.documentRequestIndex: Int?
    get() = (this as? ProximityReaderAuthenticationScope.Document)?.index

private fun validateReaderTrustFacts(
    state: ProximityReaderTrustState,
    certificatePath: ProximityReaderCertificatePathState,
    revocation: ProximityReaderRevocationState,
    rical: ProximityRicalState,
) {
    require(state != ProximityReaderTrustState.NotEvaluated) {
        "Valid reader authentication requires an evaluated trust state"
    }
    require(state != ProximityReaderTrustState.Revoked ||
        revocation == ProximityReaderRevocationState.Revoked) {
        "A revoked trust decision requires a revoked certificate result"
    }
    require(revocation != ProximityReaderRevocationState.Revoked ||
        state == ProximityReaderTrustState.Revoked) {
        "A revoked certificate result requires a revoked trust decision"
    }
    require(state != ProximityReaderTrustState.Trusted ||
        certificatePath == ProximityReaderCertificatePathState.Valid) {
        "A trusted reader requires a valid certificate path"
    }
    require(state != ProximityReaderTrustState.Revoked ||
        certificatePath == ProximityReaderCertificatePathState.Valid) {
        "A revoked reader requires a valid certificate path"
    }
    require(certificatePath != ProximityReaderCertificatePathState.UnknownAuthority ||
        state == ProximityReaderTrustState.ValidButUntrusted) {
        "An unknown reader authority must remain valid but untrusted"
    }
    require(certificatePath != ProximityReaderCertificatePathState.Invalid ||
        state == ProximityReaderTrustState.ValidButUntrusted) {
        "An invalid reader path must remain valid but untrusted"
    }
    require(certificatePath != ProximityReaderCertificatePathState.Invalid ||
        revocation == ProximityReaderRevocationState.NotChecked) {
        "Revocation cannot be evaluated for an invalid reader path"
    }
    require(state != ProximityReaderTrustState.Trusted ||
        revocation != ProximityReaderRevocationState.Indeterminate) {
        "A reader with indeterminate revocation status cannot be trusted"
    }
    require(rical != ProximityRicalState.Matched ||
        certificatePath == ProximityReaderCertificatePathState.Valid) {
        "A matching RICAL authority requires a valid reader path"
    }
}
