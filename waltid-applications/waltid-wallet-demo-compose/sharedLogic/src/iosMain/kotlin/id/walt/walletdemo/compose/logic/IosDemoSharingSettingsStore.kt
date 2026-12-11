package id.walt.walletdemo.compose.logic

import platform.Foundation.NSUserDefaults

fun createIosDemoSharingSettingsStore(appGroupIdentifier: String): DemoSharingSettingsStore {
    require(appGroupIdentifier.isNotEmpty()) {
        "Sharing settings require an App Group"
    }
    val defaults = NSUserDefaults(suiteName = appGroupIdentifier)
    return PersistentDemoSharingSettingsStore(
        readStatusChecks = { if (defaults.objectForKey(AUTOMATIC_CREDENTIAL_STATUS_CHECKS_KEY) == null) true else defaults.boolForKey(AUTOMATIC_CREDENTIAL_STATUS_CHECKS_KEY) },
        writeStatusChecks = { defaults.setBool(it, forKey = AUTOMATIC_CREDENTIAL_STATUS_CHECKS_KEY) },
        readEnabled = { true },
        writeEnabled = {},
        readProximityTransportProfile = {
            defaults.stringForKey(PROXIMITY_TRANSPORT_PROFILE_KEY)
        },
        writeProximityTransportProfile = { profile ->
            defaults.setObject(profile, forKey = PROXIMITY_TRANSPORT_PROFILE_KEY)
        },
        readProximityApprovalMode = { defaults.stringForKey(PROXIMITY_APPROVAL_MODE_KEY) },
        writeProximityApprovalMode = { mode -> defaults.setObject(mode, forKey = PROXIMITY_APPROVAL_MODE_KEY) },
    )
}
