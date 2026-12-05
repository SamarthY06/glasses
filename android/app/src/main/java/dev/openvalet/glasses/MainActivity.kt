package dev.openvalet.glasses

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import dev.openvalet.glasses.glasses.GlassesPermission
import dev.openvalet.glasses.glasses.GlassesPermissionState
import dev.openvalet.glasses.service.BatteryOptimization
import dev.openvalet.glasses.service.Permissions
import dev.openvalet.glasses.settings.PairIntentRouter
import dev.openvalet.glasses.settings.PairRoute
import dev.openvalet.glasses.ui.ActivityActions
import dev.openvalet.glasses.ui.GlassesRoot
import dev.openvalet.glasses.ui.MainViewModel

class MainActivity : ComponentActivity(), ActivityActions {
    private val graph: AppGraph get() = (application as GlassesApp).graph
    private val vm: MainViewModel by viewModels { MainViewModel.factory(graph, application) }

    private lateinit var permissionsLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var glassesPermissionLauncher: ActivityResultLauncher<GlassesPermission>
    private lateinit var settingsLauncher: ActivityResultLauncher<Intent>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        permissionsLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            vm.refreshChecks()
            graph.serviceController.refreshTypes(this)
        }
        glassesPermissionLauncher = registerForActivityResult(graph.glasses.registration.permissionContract()) { state ->
            vm.onGlassesPermission(state ?: GlassesPermissionState.UNKNOWN)
        }
        settingsLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            vm.refreshChecks()
        }
        setContent { GlassesRoot(vm, this) }
        if (savedInstanceState == null) route(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        route(intent)
    }

    override fun onResume() {
        super.onResume()
        vm.refreshChecks()
        graph.serviceController.refreshTypes(this) // CAMERA may have been granted in system settings
    }

    private fun route(intent: Intent?) {
        intent ?: return
        if (graph.glasses.registration.handleIntent(intent)) {
            // A request started from the Meta AI app needs this Activity to continue.
            graph.glasses.registration.continuePendingRegistration(this)
            vm.refreshChecks()
            return
        }
        val route = PairIntentRouter.route(
            action = intent.action,
            scheme = intent.data?.scheme,
            categories = intent.categories ?: emptySet(),
            pairExtra = intent.getStringExtra(PairIntentRouter.EXTRA_PAIR_URI),
        )
        when (route) {
            is PairRoute.Confirm -> vm.showPairConfirm(route.info)
            PairRoute.Reject -> graph.log.w(TAG, "ignored a pairing intent that was browsable or malformed")
            PairRoute.NotPairing -> Unit
        }
    }

    // ---------------------------------------------------------------- ActivityActions

    override fun requestPermissions() {
        permissionsLauncher.launch(Permissions.runtime().toTypedArray())
    }

    override fun requestGlassesCamera() {
        glassesPermissionLauncher.launch(GlassesPermission.CAMERA)
    }

    override fun requestBatteryExemption() {
        launchSafely(BatteryOptimization.requestIntent(this))
    }

    override fun openSamsungBattery() {
        BatteryOptimization.samsungSleepingAppsIntent(this)?.let(::launchSafely)
    }

    override fun registerGlasses() {
        graph.glasses.registration.startRegistration(this)
    }

    override fun unregisterGlasses() {
        graph.glasses.registration.startUnregistration(this)
    }

    private fun launchSafely(intent: Intent) {
        try {
            settingsLauncher.launch(intent)
        } catch (e: ActivityNotFoundException) {
            graph.log.w(TAG, "no activity for ${intent.action ?: intent.component}")
        }
    }

    private companion object {
        const val TAG = "MainActivity"
    }
}
