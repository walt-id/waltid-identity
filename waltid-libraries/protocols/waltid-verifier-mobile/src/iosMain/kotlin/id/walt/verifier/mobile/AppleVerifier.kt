package id.walt.verifier.mobile

import id.walt.mdoc.proximity.mobile.IosReaderTransport
import kotlinx.coroutines.CompletableDeferred

/** Create an independent foreground reader using Core Bluetooth and Core NFC. */
public fun createVerifier(): Verifier = MobileVerifier(IosReaderTransport())

/** Completion owned by a single request. Late and duplicate callbacks have no effect. */
public class AppleSigningCompletion internal constructor(private val result: CompletableDeferred<ByteArray?>) {
    /** Supply a raw ES256 signature, or null on signing failure. */
    public fun complete(signature: ByteArray?) {
        result.complete(signature?.copyOf())
    }
}

/** Handle to cancel native signing when the session ends. */
public fun interface AppleSigningTask {
    /** Stop the outstanding signing operation. */
    public fun cancel()
}

/** Platform signer used by the Swift facade. */
public fun interface AppleReaderSigner {
    /** Start signing and return the handle for cancellation. */
    public fun sign(payload: ByteArray, completion: AppleSigningCompletion): AppleSigningTask
}

/** Adapt an Apple signing callback for the Kotlin request builder. */
public fun bridgedReaderIdentity(chain: List<ByteArray>, signer: AppleReaderSigner): ReaderIdentity =
    ReaderIdentity(chain) { payload ->
        val result = CompletableDeferred<ByteArray?>()
        val task = signer.sign(payload, AppleSigningCompletion(result))
        try {
            checkNotNull(result.await()) { "Reader signing failed" }
        } finally {
            if (!result.isCompleted) {
                result.cancel()
                task.cancel()
            }
        }
    }
