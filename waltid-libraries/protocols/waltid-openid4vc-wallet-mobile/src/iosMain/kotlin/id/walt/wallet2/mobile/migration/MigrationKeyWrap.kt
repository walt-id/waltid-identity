@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package id.walt.wallet2.mobile.migration

import kotlinx.cinterop.*
import platform.CoreCrypto.*
import platform.posix.size_tVar

internal actual fun wrapMigrationKey(kek: ByteArray, key: ByteArray, wrap: Boolean): ByteArray = memScoped {
    val output = ByteArray(if (wrap) 24 else 16)
    val size = alloc<size_tVar> { value = output.size.convert() }
    val status = kek.usePinned { k -> key.usePinned { input -> output.usePinned { out ->
        if (wrap) CCSymmetricKeyWrap(kCCWRAPAES, CCrfc3394_iv, CCrfc3394_ivLen, k.addressOf(0).reinterpret(),
            kek.size.convert(), input.addressOf(0).reinterpret(), key.size.convert(), out.addressOf(0).reinterpret(), size.ptr)
        else CCSymmetricKeyUnwrap(kCCWRAPAES, CCrfc3394_iv, CCrfc3394_ivLen, k.addressOf(0).reinterpret(),
            kek.size.convert(), input.addressOf(0).reinterpret(), key.size.convert(), out.addressOf(0).reinterpret(), size.ptr)
    } } }
    require(status == 0 && size.value.toInt() == output.size) { "Migration key could not be processed" }
    output
}
