package com.pos.kiosk.domain.model

/** Lives only in the setup ViewModel's memory — never persisted. */
data class StaffSession(val accessToken: String, val email: String)

data class KioskBranch(
    val id: String,
    val name: String,
    val businessName: String?,
    /** Branch photo, else the store logo; null shows the MeeD icon. */
    val imageUrl: String? = null,
)

/**
 * Branches this staff account may set up a kiosk for. When [branches] is empty, [deniedByPermission]
 * tells "has a store but no kiosk permission" apart from "no store at all".
 */
data class KioskAccess(val branches: List<KioskBranch>, val deniedByPermission: Boolean)

data class KioskTerminalOption(
    val id: String,
    val code: String,
    val name: String,
    val isPaired: Boolean,
    val pairedDeviceName: String?,
    /** Reserved for the account pairing: the only terminal it may use in this branch. */
    val assignedToMe: Boolean = false,
    /** The server already has this device on it. */
    val isThisDevice: Boolean = false,
) {
    /** Can be chosen: free, or this device's already. Another device's terminal is only reached through "automatic". */
    val isAvailable: Boolean get() = !isPaired || isThisDevice
}

data class PairedTerminal(
    val terminalId: String,
    val terminalCode: String,
    val terminalName: String,
    val businessId: String,
    val branchId: String,
)
