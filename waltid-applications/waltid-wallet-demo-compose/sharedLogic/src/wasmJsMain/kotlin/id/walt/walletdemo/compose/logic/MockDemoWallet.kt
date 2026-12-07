package id.walt.walletdemo.compose.logic

fun createMockDemoWallet(): DemoWallet = MockDemoWallet()

private class MockDemoWallet : DemoWallet {
    private var credentials = emptyList<WalletDemoCredential>()

    override suspend fun bootstrap(signingProtection: WalletDemoSigningProtection): WalletDemoBootstrapResult =
        WalletDemoBootstrapResult(
            keyId = "mock-key",
            did = "did:key:mock-wallet-demo",
            publicJwk = """{"kty":"OKP","crv":"Ed25519","x":"test"}""",
            signingProtection = signingProtection,
        )

    override suspend fun signingProtectionAvailability(
        signingProtection: WalletDemoSigningProtection,
    ): WalletDemoSigningProtectionAvailability = WalletDemoSigningProtectionAvailability.Available

    override suspend fun credential(id: String): WalletDemoCredential? = credentials.firstOrNull { it.id == id }

    override suspend fun listCredentialSummaries(): List<WalletDemoCredential> = credentials

    override suspend fun startIssuance(
        offerUrl: String,
        redirectUri: String,
    ): WalletDemoIssuanceSession = WalletDemoIssuanceSession(
        id = "mock-issuance-session",
        grant = WalletDemoIssuanceGrant.PreAuthorizedCode,
        preview =
        WalletDemoOfferPreview(
            issuer = WalletDemoIssuerMetadata(
                credentialIssuer = "https://issuer.example",
                display = WalletDemoMetadataDisplay(
                    name = "walt.id demo issuer",
                    logoUri = null,
                    logoAltText = null,
                ),
            ),
            offeredCredentials = listOf(
                WalletDemoOfferedCredentialMetadata(
                    configurationId = "MockCredential",
                    format = "jwt_vc_json",
                    vct = null,
                    doctype = null,
                    display = WalletDemoMetadataDisplay(
                        name = "Mock credential",
                        logoUri = "https://issuer.example/mock-logo.png",
                        logoAltText = "Mock credential logo",
                        description = "A mock credential with card art",
                        backgroundColor = "#12107c",
                        backgroundImageUri = "https://issuer.example/mock-bg.png",
                        textColor = "#FFFFFF",
                    ),
                    claims = emptyList(),
                ),
                WalletDemoOfferedCredentialMetadata(
                    configurationId = "DefaultCardCredential",
                    format = "jwt_vc_json",
                    vct = null,
                    doctype = null,
                    display = WalletDemoMetadataDisplay(
                        name = "Default card credential",
                        logoUri = null,
                        logoAltText = null,
                    ),
                    claims = emptyList(),
                ),
            ),
            transactionCode = null,
        ),
    )

    override suspend fun beginAuthorizationIssuance(sessionId: String, redirectUri: String, credentials: List<WalletDemoCredentialSelection>): WalletDemoIssuanceAuthorization =
        WalletDemoIssuanceAuthorization(sessionId, "https://issuer.example/authorize")

    override suspend fun continuePreAuthorizedIssuance(
        sessionId: String,
        transactionCode: String?,
        credentials: List<WalletDemoCredentialSelection>,
    ): WalletDemoIssuanceOutcome {
        val offered = listOf(
            WalletDemoCredential(
                id = "mock-credential",
                format = "jwt_vc_json",
                issuer = "walt.id demo issuer",
                subject = "did:key:mock-holder",
                label = "Mock credential",
                addedAt = "2026-06-17",
                credentialDataJson = WalletDemoSampleCredentialData.credentialDataJsonWithPortrait,
                metadataJson = """
                    {
                      "issuerDisplay":[{"name":"walt.id demo issuer","locale":"en"}],
                      "credentialDisplay":[{
                        "name":"Mock credential",
                        "locale":"en",
                        "logo":{"uri":"https://issuer.example/mock-logo.png","alt_text":"Mock credential logo"},
                        "background_color":"#12107c",
                        "background_image":{"uri":"https://issuer.example/mock-bg.png"},
                        "text_color":"#FFFFFF"
                      }]
                    }
                """.trimIndent(),
            ),
            WalletDemoCredential(
                id = "mock-default-card",
                format = "jwt_vc_json",
                issuer = "walt.id demo issuer",
                subject = "did:key:mock-holder",
                label = "Default card credential",
                addedAt = "2026-06-17",
                credentialDataJson = """{"given_name":"Ada"}""",
            ),
        )
        val configurations = listOf("MockCredential", "DefaultCardCredential").zip(offered).toMap()
        val issued = credentials.flatMap { selection ->
            val template = configurations.getValue(selection.credentialConfigurationId)
            val holders = when (val choice = selection.holders) {
                is WalletDemoCredentialHolders.Existing -> choice.bindings
                is WalletDemoCredentialHolders.NewKeys -> createIssuanceHolderKeys(choice.count)
            }
            holders.mapIndexed { index, holder ->
                template.copy(id = "${template.id}-$index", subject = holder.did ?: holder.keyId)
            }
        }
        this.credentials = issued
        return WalletDemoIssuanceOutcome.Stored(issued.map { it.id })
    }

    override suspend fun completeAuthorization(
        authorizationId: String,
        callbackUri: String,
    ): WalletDemoIssuanceOutcome = WalletDemoIssuanceOutcome.Failed("Mock issuer does not use authorization code")

    override suspend fun cancelIssuance(sessionId: String): WalletDemoIssuanceOutcome =
        WalletDemoIssuanceOutcome.Cancelled

    private fun createIssuanceHolderKeys(count: Int) =
        List(count) { WalletDemoHolderBinding("batch-holder-$it", "did:key:batch-holder-$it") }

    override suspend fun listDeferredIssuance(): List<WalletDemoDeferredCredential> = emptyList()

    override suspend fun resumeDeferredIssuance(deferredCredentialId: String) =
        WalletDemoIssuanceOutcome.Failed("No mock deferred credential")

    override suspend fun previewPresentation(requestUrl: String): WalletDemoPresentationPreviewResult =
        WalletDemoPresentationPreviewResult.Ready(
            WalletDemoPresentationPreview(
                previewHandle = WalletDemoPresentationPreviewHandle("mock-presentation-preview"),
                responseEncryption = WalletDemoResponseEncryption.NotRequired,
                verifierMetadata = WalletDemoVerifierMetadata(
                    display = WalletDemoMetadataDisplay(
                        name = "Mock verifier",
                        logoUri = null,
                        logoAltText = null,
                    ),
                    clientUri = null,
                    policyUri = null,
                    termsOfServiceUri = null,
                ),
                clientId = "mock-verifier",
                credentialOptions = emptyList(),
            ),
        )

    override suspend fun submitStatusReviewedPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
        selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
        selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
        reviewedStatus: Map<String, String>, paymentConsentRevision: String?, statusReviewEpoch: Long?,
    ): WalletDemoOperationResult {
        credentialStatusSnapshot().requireReviewed(selectedCredentialOptions, reviewedStatus, statusReviewEpoch)
        return WalletDemoOperationResult.Success("Mock presentation sent")
    }

    override suspend fun rejectPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
    ): WalletDemoOperationResult = WalletDemoOperationResult.Success("Mock presentation rejected")

    override suspend fun discardPresentationPreview(previewHandle: WalletDemoPresentationPreviewHandle) = Unit

    override suspend fun deleteCredential(credentialId: String): Boolean {
        val remaining = credentials.filterNot { it.id == credentialId }
        val removed = remaining.size != credentials.size
        credentials = remaining
        return removed
    }

    override suspend fun deleteWallet() {
        credentials = emptyList()
    }
}
