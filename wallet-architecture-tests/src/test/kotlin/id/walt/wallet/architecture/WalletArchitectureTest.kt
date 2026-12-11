package id.walt.wallet.architecture

import io.github.baole.konture.Konture
import io.github.baole.konture.SourceSets
import io.github.baole.konture.files
import io.github.baole.konture.modules
import org.junit.Test

class WalletArchitectureTest {
    @Test
    fun presentationDoesNotDependOnConcreteStores() {
        Konture.files(SourceSets.inModule(WALLET) and SourceSets.named("commonMain")) {
            // Presentation models and the native SCA authorizer also live in the wallet root package.
            that().inPackage("id.walt.wallet2.mobile.presentation..")
                .or().named("MobileWalletPresentationModels.kt", "NativeScaPresentationAuthorizer.kt")
            should().notDependOnPackages("id.walt.wallet2.persistence.stores..")
        }
    }

    @Test
    fun credentialExamplesStayOutOfCommonProductionPersistence() {
        Konture.modules {
            that().haveNamePath(PERSISTENCE)
            should().notDependOnModuleViaConfiguration(CREDENTIAL_EXAMPLES, "commonMainImplementation")
                .andShould().notDependOnModuleViaConfiguration(CREDENTIAL_EXAMPLES, "commonMainApi")
        }
    }

    @Test
    fun findsTheWalletBridgeInIosMain() {
        Konture.files(SourceSets.inModule(WALLET) and SourceSets.named("iosMain")) {
            that().named("WalletSdkBridge.kt")
            should().inPackage("id.walt.wallet2.mobile.swiftinterop")
        }
    }

    private companion object {
        const val WALLET = ":waltid-libraries:protocols:waltid-openid4vc-wallet-mobile"
        const val PERSISTENCE = ":waltid-libraries:protocols:waltid-openid4vc-wallet-persistence-mobile"
        const val CREDENTIAL_EXAMPLES = ":waltid-libraries:credentials:waltid-digital-credentials-examples"
    }
}
