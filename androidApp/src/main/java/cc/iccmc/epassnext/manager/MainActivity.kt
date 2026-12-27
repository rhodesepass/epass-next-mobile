package cc.iccmc.epassnext.manager

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import cc.iccmc.epassnext.manager.repository.ManagerUpdateModel
import cc.iccmc.epass.cast.PairCode
import cc.iccmc.epassnext.manager.ui.navigation.AppNavigation
import cc.iccmc.epassnext.manager.ui.theme.EPass管理器Theme
import cc.iccmc.epassnext.wireless.BootCaptureService
import kotlinx.coroutines.flow.MutableStateFlow

internal fun shouldDispatchLaunch(restored: Boolean, fromHistory: Boolean) = !restored && !fromHistory

class MainActivity : ComponentActivity() {
    internal val managerUpdates by viewModels<ManagerUpdateModel>()
    private val hotspot = cc.iccmc.epassnext.wireless.HotspotAccess(this)

    override fun onDestroy() {
        hotspot.close()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cc.iccmc.epassnext.wireless.HotspotAccess.current = hotspot
        // Android may restore the original launch Intent even after its local copy was consumed.
        if (shouldDispatchLaunch(savedInstanceState != null,
                intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0)) {
            handleViewIntent(intent)
        }
        enableEdgeToEdge()
        setContent {
            EPass管理器Theme {
                AppNavigation()
                cc.iccmc.epassnext.wireless.NetworkSwitch.Dialog()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        managerUpdates.updates.check()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleViewIntent(intent)
    }

    private fun handleViewIntent(intent: Intent?) {
        if (intent?.action == BootCaptureService.OPEN_BOOT_CAPTURE) {
            openBootCapture.value = true
            intent.action = null
            return
        }
        if (intent?.action == Intent.ACTION_VIEW || intent?.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val shared = if (intent.action == Intent.ACTION_SEND) intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) else intent.data
            if (shared?.scheme == "content") {
                val name = runCatching {
                    contentResolver.query(shared, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                }.getOrNull() ?: shared.lastPathSegment.orEmpty()
                if (name.endsWith(".eppk", ignoreCase = true)) {
                    pendingEppk.value = shared
                    intent.action = null
                    return
                }
            }
            if (intent.action == Intent.ACTION_SEND) return
        }
        val uri = intent?.data ?: return
        val link = uri.toString()
        if (uri.scheme == "https" && uri.host == "epnext.iccmc.cc" && uri.path == "/app") {
            intent.data = null
            intent.action = null
            return
        }
        if (intent.action == ACTION_BLE_PAIR || (intent.action == Intent.ACTION_VIEW && link.startsWith(PairCode.PREFIX))) {
            pendingBlePairLink.value = link
            intent.data = null
            intent.action = null
            return
        }
        if (intent.action == Intent.ACTION_VIEW) {
            intent.action = null
            intent.data = null
            pendingZipImport.value = uri
        }
    }

    companion object {
        const val ACTION_BLE_PAIR = "cc.iccmc.epassnext.action.BLE_PAIR"
        val openBootCapture = MutableStateFlow(false)
        val pendingBlePairLink = MutableStateFlow<String?>(null)
        val pendingEppk = MutableStateFlow<Uri?>(null)
        val pendingZipImport = MutableStateFlow<Uri?>(null)
    }
}
