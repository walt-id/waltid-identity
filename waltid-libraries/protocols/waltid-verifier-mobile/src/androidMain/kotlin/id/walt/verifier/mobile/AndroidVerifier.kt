package id.walt.verifier.mobile

import android.app.Activity
import id.walt.crypto2.algorithms.EcdsaSignatureCodec
import id.walt.mdoc.proximity.mobile.AndroidReaderTransport
import java.security.PrivateKey
import java.security.Signature

/** Close before releasing the foreground Activity. The application owns permission prompts. */
public fun createVerifier(activity: Activity): Verifier = MobileVerifier(AndroidReaderTransport(activity))

/** Supports Android Keystore handles without exporting key material. */
public fun androidReaderIdentity(chain: List<ByteArray>, privateKey: PrivateKey): ReaderIdentity =
    ReaderIdentity(chain) { payload ->
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(payload)
            sign()
        }
        EcdsaSignatureCodec.derToP1363(signature, 32)
    }
