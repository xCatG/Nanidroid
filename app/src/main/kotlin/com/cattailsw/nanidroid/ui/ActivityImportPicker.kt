package com.cattailsw.nanidroid.ui

import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.IOException
import java.io.InputStream

/** Registers a document picker at Activity construction time and tracks its started host token. */
internal class ActivityImportPicker(
    activity: ComponentActivity,
    private val onStartHost: (Any) -> Unit,
    private val onSetStarted: (Any, Boolean) -> Unit,
    private val onStopNotChangingConfig: () -> Unit,
    private val onSubmitResult: ((() -> InputStream)?) -> Unit
) {
    private val host = Any()
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val resolver = activity.application.contentResolver
        onSubmitResult(
            uri?.let { selected ->
                {
                    if (selected.scheme != "content") throw IOException("Unsupported document URI")
                    resolver.openInputStream(selected) ?: throw IOException("Unable to read document")
                }
            }
        )
    }

    fun launch() {
        launcher.launch(arrayOf("*/*"))
    }

    fun onStart() {
        onStartHost(host)
    }

    fun onStop(isChangingConfigurations: Boolean) {
        onSetStarted(host, false)
        if (!isChangingConfigurations) onStopNotChangingConfig()
    }
}
