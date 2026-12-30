package io.github.alexliz.mediaorganiser.core

enum class DestinationCheck { OK, ASK_USER, IS_PHONE, UNSUPPORTED }

const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

/**
 * Decides whether a folder the user picked can be a backup destination.
 * [sharedVolumeIds] are the filesystem IDs of the volumes Android treats as the phone's shared storage.
 */
fun checkDestination(authority: String?, treeDocumentId: String, sharedVolumeIds: Set<String>): DestinationCheck {
    if (authority != EXTERNAL_STORAGE_AUTHORITY) return DestinationCheck.UNSUPPORTED
    val colon = treeDocumentId.indexOf(':')
    if (colon <= 0) return DestinationCheck.UNSUPPORTED
    val rootId = treeDocumentId.substring(0, colon)
    return when {
        rootId.equals("primary", ignoreCase = true) || rootId.equals("home", ignoreCase = true) ->
            DestinationCheck.IS_PHONE
        // Android only lets the root of a USB drive be picked.
        colon == treeDocumentId.lastIndex -> DestinationCheck.OK
        sharedVolumeIds.none { it.equals(rootId, ignoreCase = true) } -> DestinationCheck.OK
        else -> DestinationCheck.ASK_USER
    }
}
