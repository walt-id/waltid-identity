package id.walt.wallet2.mobile

import id.walt.sdjwt.SdJwtDisclosureReader

/** Reuse a decoded scalar for the wallet lifetime only on platforms where that reduces memory pressure. */
internal expect fun walletDisclosureReader(): SdJwtDisclosureReader?
