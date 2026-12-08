package id.walt.crypto.exceptions


open class CryptoArgumentException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)
open class CryptoStateException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

class KeyTypeNotSupportedException(type: String, cause: Throwable? = null) :
    CryptoArgumentException("The key type '$type' is not supported. Please provide a valid key type.", cause)

class KeyBackendNotSupportedException(backend: String, cause: Throwable? = null) :
    CryptoArgumentException("The key backend '$backend' is not supported. Ensure you are using a compatible backend.", cause)

class KeyTypeMissingException(cause: Throwable? = null) :
    CryptoArgumentException("The key type is missing from the serialized key. Please include the key type.", cause)

class KeyNotFoundException(
    id: String = "",
    message: String = "The key with ID '$id' could not be found. Please verify the ID and try again.",
    cause: Throwable? = null,
) : CryptoArgumentException(message, cause)

class SigningException(message: String, cause: Throwable? = null) :
    CryptoStateException("An error occurred during the signing process: $message", cause)

class VerificationException(message: String, cause: Throwable? = null) :
    CryptoArgumentException("An error occurred during verification: $message", cause)

class MissingSignatureException(message: String, cause: Throwable? = null) :
    CryptoArgumentException("The signature is missing or invalid: $message", cause)

class KeyCreationFailed(message: String, cause: Throwable? = null) :
    CryptoStateException(message, cause)

class KeyAlreadyExistsException(
    keyName: String,
    message: String = "A key with name '$keyName' already exists.",
    cause: Throwable? = null,
) : CryptoArgumentException(message, cause)

class UnauthorizedKeyAccess(message: String, cause: Throwable? = null) :
    CryptoStateException(message, cause)

class KeyVaultUnavailable(message: String, cause: Throwable? = null) :
    CryptoStateException(message, cause)

class KeySerializationException(
    keyType: String,
    message: String = "Failed to serialize key of type '$keyType'. " +
            "This usually means the key type is not registered with KeySerialization. " +
            "Ensure the corresponding feature is enabled (e.g., 'crypto-aws' for AWS keys, 'crypto-azure' for Azure keys).",
    cause: Throwable? = null,
) : CryptoStateException(message, cause)

