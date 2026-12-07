package id.walt.mdoc.proximity.mobile

import id.walt.mdoc.proximity.ReaderSelectedTransportProvider

/**
 * Truthful iOS capability boundary for the currently incompatible public Wi-Fi Aware API.
 *
 * @constructor Create the unsupported-platform adapter for explicit availability reporting. No radio operation is possible.
 */
public class IosWifiAwareProximityTransportFactory : WifiAwareProximityTransportFactory {
    /** Reports the static iOS limitation without touching the radio or requesting permission. */
    override suspend fun capability(): WifiAwareProximityAvailability = WifiAwareProximityAvailability.Unavailable(
        implemented = false,
        code = "wifi_aware_ios_api_unsupported",
        message = "iOS Wi-Fi Aware requires prior pairing and a statically declared short service name, which cannot express ISO mdoc transaction-derived discovery",
    )

    /** Always throws [IllegalStateException]. Choose a supported bearer before creating a provider. */
    override fun create(
        configuration: WifiAwareProximityTransportConfiguration,
    ): ReaderSelectedTransportProvider = error(
        "ISO mdoc Wi-Fi Aware retrieval is not implementable with the current public iOS API",
    )
}
