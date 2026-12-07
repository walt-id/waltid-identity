package id.walt.crypto2.algorithms

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Scheme for protecting key material with another key. Availability and parameters depend on the provider. */
@Serializable
sealed interface KeyWrappingAlgorithm {
    /**
     * Built-in wrapping scheme selected by identifier.
     *
     * @constructor Supply a supported scheme that needs no extra parameters.
     */
    @Serializable
    @SerialName("builtin")
    data class BuiltIn(
        /** Nonblank identifier of the built-in scheme. */
        val id: String,
    ) : KeyWrappingAlgorithm {
        init {
            require(id.isNotBlank()) { "Built-in key-wrapping algorithm ID cannot be blank" }
        }
    }

    /**
     * Wrapping scheme identified by a provider name and optional parameters.
     *
     * @constructor Use the identifier and parameters agreed with the provider.
     */
    @Serializable
    @SerialName("named")
    data class Named(
        /** Nonblank algorithm identifier, interpreted by the provider. */
        val id: String,
        /** Algorithm options in the provider’s vocabulary. Empty when no options are needed. */
        val parameters: Map<String, String> = emptyMap(),
    ) : KeyWrappingAlgorithm {
        init {
            require(id.isNotBlank()) { "Named key-wrapping algorithm ID cannot be blank" }
        }
    }

    /**
     * Provider-specific wrapping scheme.
     *
     * @constructor Use the identifier and parameters agreed with the provider.
     */
    @Serializable
    @SerialName("custom")
    data class Custom(
        /** Nonblank algorithm identifier, interpreted by the provider. */
        val id: String,
        /** Algorithm options in the provider’s vocabulary. Empty when no options are needed. */
        val parameters: Map<String, String> = emptyMap(),
    ) : KeyWrappingAlgorithm {
        init {
            require(id.isNotBlank()) { "Custom key-wrapping algorithm ID cannot be blank" }
        }
    }
}
