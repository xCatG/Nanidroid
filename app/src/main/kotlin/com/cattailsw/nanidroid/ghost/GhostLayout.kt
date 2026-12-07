package com.cattailsw.nanidroid.ghost

import java.io.File

internal object GhostLayout {
    const val GHOST_DIR_NAME = "ghost"
    const val BUNDLED_GHOST_ID = "nanidroid"

    fun ghostRoot(filesDir: File): File = File(filesDir, GHOST_DIR_NAME)

    fun isReservedBundledId(directoryId: String): Boolean =
        directoryId.equals(BUNDLED_GHOST_ID, ignoreCase = true)
}
