package id.walt.wallet2.mobile.migration

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

internal actual fun wrapMigrationKey(kek: ByteArray, key: ByteArray, wrap: Boolean): ByteArray {
    val cipher = Cipher.getInstance("AESWrap")
    cipher.init(if (wrap) Cipher.WRAP_MODE else Cipher.UNWRAP_MODE, SecretKeySpec(kek, "AES"))
    return if (wrap) cipher.wrap(SecretKeySpec(key, "AES")) else cipher.unwrap(key, "AES", Cipher.SECRET_KEY).encoded
}
