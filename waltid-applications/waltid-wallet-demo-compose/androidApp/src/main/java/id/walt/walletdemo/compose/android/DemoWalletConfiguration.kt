package id.walt.walletdemo.compose.android

import android.content.Context
import id.walt.walletdemo.compose.logic.DemoWalletConfig
import id.walt.walletdemo.compose.logic.WalletDemoSigningProtection
import id.walt.walletdemo.compose.logic.WalletDemoSigningProtectionMode
import id.walt.walletdemo.compose.logic.WalletDemoSigningProtectionStore
import id.walt.walletdemo.compose.logic.createAndroidDemoSigningProtectionStore

// This demo integrates the AndroidX Play Services registry. Trust the Google release signing
// lineage for that broker only. privileged_apps.json independently controls browser delegation.
internal val credentialBrokers = mapOf(
    "com.google.android.gms" to buildSet {
        add("F0:FD:6C:5B:41:0F:25:CB:25:C3:B5:33:46:C8:97:2F:AE:30:F8:EE:74:11:DF:91:04:80:AD:6B:2D:60:DB:83")
        // The Google APIs emulator uses a separate test signing lineage.
        if (BuildConfig.DEBUG && BuildConfig.FLAVOR == "preview") {
            add("19:75:B2:F1:71:77:BC:89:A5:DF:F3:1F:9E:64:A6:CA:E2:81:A5:3D:C1:D1:D5:9B:1D:14:7F:E1:C8:2A:FA:00")
        }
    },
)

/** The coordinated instrumentation sets the exact port before opening any wallet. */
internal var testIssuerOrigin: String? = null

/**
 * The demo app's build-time wallet configuration, shared by every Android entry point.
 *
 * The Credential Manager provider activity is launched by the operating system independently of
 * [MainActivity], so both must read the same values or they open different wallet databases and apply
 * different transaction-data or signing-protection policies.
 */
internal fun demoWalletConfig(): DemoWalletConfig = DemoWalletConfig(
    developmentHttpOrigins = if (BuildConfig.DEBUG) setOfNotNull(testIssuerOrigin) else emptySet(),
    historyTestCaPem = BuildConfig.HISTORY_TEST_CA_BASE64.takeIf(String::isNotEmpty)?.let {
        android.util.Base64.decode(it, android.util.Base64.DEFAULT).decodeToString()
    },
    migrationProfilesJson = BuildConfig.MIGRATION_PROFILES_BASE64.takeIf(String::isNotEmpty)?.let {
        android.util.Base64.decode(it, android.util.Base64.DEFAULT).decodeToString()
    },
    walletProviderDisplayName = BuildConfig.WALLET_PROVIDER_DISPLAY_NAME,
    walletProviderBaseUrl = BuildConfig.WALLET_PROVIDER_BASE_URL,
    walletProviderServicePath = BuildConfig.WALLET_PROVIDER_SERVICE_PATH,
    transactionDataProfilesUrl = BuildConfig.TRANSACTION_DATA_PROFILES_URL,
    signingProtectionMode = WalletDemoSigningProtectionMode.parse(BuildConfig.WALLET_SIGNING_PROTECTION_MODE),
    paymentCredentialIssuerKeys = if (BuildConfig.ITB_PAYMENT_TRUST) itbPaymentCredentialIssuerKeys else emptyMap(),
)

internal fun DemoWalletConfig.signingProtectionStore(context: Context): WalletDemoSigningProtectionStore =
    createAndroidDemoSigningProtectionStore(context, walletId)

internal fun DemoWalletConfig.selectedSigningProtection(context: Context): WalletDemoSigningProtection =
    signingProtectionStore(context).load()?.takeIf(signingProtectionMode::allows)
        ?: when (signingProtectionMode) {
            WalletDemoSigningProtectionMode.Optional -> error(
                "Open the wallet app to choose signing protection before using Digital Credentials",
            )
            WalletDemoSigningProtectionMode.Required,
            WalletDemoSigningProtectionMode.Disabled,
            -> signingProtectionMode.defaultSelection
        }

// TS-12 credential signing key from the reference issuer's x509EC/client_certificate.crt.
private val itbPaymentCredentialIssuerKeys = mapOf(
    "https://dev-i4mlab.aegean.gr/rfc-issuer" to
        """{"kty":"EC","crv":"P-256","x":"dMLtMHM-bYdiJRHJmfA7ypihS8JDAmci4q3FOeLy6mA","y":"8ZXh3dOsLoJFT1Y6F--HgR6uBjsOifnTIiiVnQfgoWs"}""",
)
