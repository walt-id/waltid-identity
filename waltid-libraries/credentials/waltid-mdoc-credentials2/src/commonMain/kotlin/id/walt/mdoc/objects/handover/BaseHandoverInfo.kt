@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.objects.handover

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.CborObjectAsArray

/**
 * Handover data for a session transcript. Choose the concrete layout for the exchange before encoding or
 * hashing it.
 */
@Serializable
@CborObjectAsArray
sealed interface BaseHandoverInfo
