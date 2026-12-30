package io.github.alexliz.mediaorganiser

import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.READ_MEDIA_IMAGES
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.alexliz.mediaorganiser.phone.PhotoAccess
import io.github.alexliz.mediaorganiser.ui.MainScreen
import io.github.alexliz.mediaorganiser.ui.MediaOrganiserTheme
import io.github.alexliz.mediaorganiser.ui.MainViewModel
import io.github.alexliz.mediaorganiser.ui.ScreenActions

class MainActivity : ComponentActivity(), ScreenActions {
    private val viewModel: MainViewModel by viewModels()

    /** Android may no longer show its question. It does not say so, and dismissing the question looks the same. */
    private var offerSettings by mutableStateOf(false)

    private val requestAccess = registerForActivityResult(RequestMultiplePermissions()) {
        viewModel.refreshAccess()
        offerSettings = PhotoAccess.of(this) != PhotoAccess.FULL &&
            !shouldShowRequestPermissionRationale(READ_MEDIA_IMAGES)
    }
    private val requestNotifications = registerForActivityResult(RequestPermission()) { viewModel.controller.scan() }
    private val pickFolder = registerForActivityResult(OpenDocumentTree()) { it?.let(viewModel::onPicked) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        offerSettings = savedInstanceState?.getBoolean(OFFER_SETTINGS) == true
        setContent { MediaOrganiserTheme { MainScreen(viewModel, this, offerSettings) } }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshAccess()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(OFFER_SETTINGS, offerSettings)
    }

    override fun allowAccess() = requestAccess.launch(PhotoAccess.permissions)

    override fun openAppSettings() =
        open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    override fun openStorageSettings() = open(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS))

    override fun chooseDrive() =
        try {
            pickFolder.launch(null)
        } catch (_: ActivityNotFoundException) {
            viewModel.show(getString(R.string.no_picker))
        }

    override fun scan() {
        if (checkSelfPermission(POST_NOTIFICATIONS) == PERMISSION_GRANTED || viewModel.askedForNotifications) {
            viewModel.controller.scan()
        } else {
            viewModel.askedForNotifications = true
            requestNotifications.launch(POST_NOTIFICATIONS)
        }
    }

    private fun open(intent: Intent) =
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            viewModel.show(getString(R.string.no_settings))
        }

    private companion object {
        const val OFFER_SETTINGS = "offerSettings"
    }
}
