package id.walt.walletdemo.compose.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import id.walt.walletdemo.compose.logic.issuanceCopyLimit
import id.walt.walletdemo.compose.logic.WalletDemoOfferPreview
import id.walt.walletdemo.compose.logic.WalletDemoTransactionCodeInputMode
import id.walt.walletdemo.compose.ui.WalletUiTestTags
import id.walt.walletdemo.compose.ui.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun OfferReviewSection(
    preview: WalletDemoOfferPreview,
    acceptEnabled: Boolean,
    reviewEnabled: Boolean,
    txCode: String,
    onTxCodeChange: (String) -> Unit,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
    showActions: Boolean = true,
    copies: Map<String, Int> = emptyMap(),
    onCopiesChange: ((String, Int) -> Unit)? = null,
) {
    val focusManager = LocalFocusManager.current
    val awaitingSigning = preview.awaitingSigning
    val credentials = preview.signingReview?.remainingSigningTargets?.mapNotNull { id ->
        preview.offeredCredentials.firstOrNull { it.configurationId == id }
    } ?: preview.offeredCredentials
    val changeCopies = onCopiesChange.takeUnless { awaitingSigning }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag(WalletUiTestTags.OfferReview),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        val issuerName = preview.issuer.display?.name?.trim()?.takeIf { it.isNotEmpty() }
        val issuerIdentifier = preview.issuer.credentialIssuer.trim()
        IssuanceIssuerSection(preview.issuer)

        if (credentials.isNotEmpty()) {
            val selected = credentials.count { (copies[it.configurationId] ?: 1) > 0 }
            WalletSection(
                title = stringResource(if (awaitingSigning) Res.string.issuance_credentials_to_sign else Res.string.issuance_offered_credentials),
                footer = if (changeCopies == null || credentials.size == 1) null else if (selected == 0)
                    stringResource(Res.string.issuance_select_one)
                else stringResource(Res.string.issuance_selection_summary, selected, credentials.size),
                modifier = Modifier.testTag(WalletUiTestTags.OfferCredentialsSection),
            ) {
                credentials.forEachIndexed { index, credential ->
                    if (index > 0) HorizontalDivider()
                    OfferedCredentialRow(
                        credential = credential,
                        issuer = issuerName ?: issuerIdentifier,
                        issuerIdentifier = issuerIdentifier,
                        count = copies[credential.configurationId] ?: 1,
                        limit = issuanceCopyLimit(preview, copies, credential.configurationId),
                        enabled = reviewEnabled,
                        allowsSelection = preview.offeredCredentials.size > 1,
                        largeArt = preview.offeredCredentials.size == 1,
                        onCountChange = changeCopies?.let { change -> { count -> change(credential.configurationId, count) } },
                    )
                }
            }
        }

        if (preview.requiresIssuerAuthentication && !awaitingSigning) {
            ReviewMetadataSection(
                title = "Issuer sign-in",
                modifier = Modifier.testTag(WalletUiTestTags.OfferAuthorizationSection),
            ) {
                Text(
                    text = "Continuing opens your browser to sign in with the issuer before the credential is issued.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        preview.transactionCode?.takeUnless { awaitingSigning }?.let { requirement ->
            // Feed IME edits back synchronously. The controller's Flow remains the
            // request draft, but a delayed frame must not replace a newer iOS edit.
            var editingCode by remember(requirement) { mutableStateOf(txCode) }
            var codeFocused by remember { mutableStateOf(false) }
            LaunchedEffect(txCode, codeFocused) { if (!codeFocused) editingCode = txCode }
            ReviewMetadataSection(
                title = "Transaction code",
                modifier = Modifier.testTag(WalletUiTestTags.OfferTransactionCodeSection),
            ) {
                Text(
                    text = requirement.description ?: "Enter the transaction code provided by the issuer.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = editingCode,
                    onValueChange = { value ->
                        editingCode = requirement.normalizeInput(value)
                        onTxCodeChange(editingCode)
                    },
                    label = { Text("Code") },
                    supportingText = requirement.length?.let { length ->
                        { Text("$length characters") }
                    },
                    singleLine = true,
                    enabled = reviewEnabled,
                    keyboardOptions = KeyboardOptions(
                        imeAction = ImeAction.Done,
                        autoCorrectEnabled = false,
                        keyboardType = when (requirement.inputMode) {
                            WalletDemoTransactionCodeInputMode.Numeric -> KeyboardType.NumberPassword
                            WalletDemoTransactionCodeInputMode.Text -> KeyboardType.Password
                        },
                    ),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    visualTransformation = PasswordVisualTransformation(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surface,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { codeFocused = it.isFocused }
                        .testTag(WalletUiTestTags.TxCodeInput),
                )
            }
        }

        if (showActions) {
            OfferReviewActions(
                requiresIssuerAuthentication = preview.requiresIssuerAuthentication,
                acceptEnabled = acceptEnabled,
                reviewEnabled = reviewEnabled,
                onAccept = onAccept,
                onDecline = onDecline,
                awaitingSigning = awaitingSigning,
            )
        }
    }
}
