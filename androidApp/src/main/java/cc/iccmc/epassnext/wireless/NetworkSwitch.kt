package cc.iccmc.epassnext.wireless

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val NETWORK_CHANGED = "通行证的网络状态已改变，请重试"

internal fun releaseRadioCommand(borrowed: Boolean, bound: Boolean) = when {
    borrowed -> "wifi-return"
    bound -> "wifi-stop-owned"
    else -> "wifi-stop"
}

internal suspend fun existingStationRoute(
    context: Context, ip: String, origin: String, token: String, checkPeer: () -> Unit,
): WifiRoute? {
    checkPeer()
    val route = try { routeToDevice(context, "sta", "", "", ip) }
    catch (e: CancellationException) { throw e }
    catch (_: IllegalStateException) { null }
    if (route != null) {
        var keep = false
        try {
            // 先用设备证明核对路由，确认是同一台通行证后再发管理凭据。
            val valid = withContext(Dispatchers.IO) { provesHotspot(origin, token, route.network) }
            checkPeer()
            keep = valid && !route.lost.isCompleted
            if (keep) return route
        } finally {
            if (!keep) route.close()
        }
    }
    return provenSystemRoute(context, origin, token, checkPeer)
}

internal object NetworkSwitch {
    private var request by mutableStateOf<CompletableDeferred<Boolean>?>(null)

    suspend fun confirm(): Boolean {
        val result = CompletableDeferred<Boolean>()
        check(request == null) { "请先结束当前的 Wi-Fi 管理操作" }
        request = result
        return try { withTimeoutOrNull(60000) { result.await() } == true }
        finally { request = null }
    }

    @Composable
    fun Dialog() {
        val result = request ?: return
        AlertDialog(
            onDismissRequest = { result.complete(false) },
            title = { Text("暂时切换到设备热点") },
            text = { Text("切换会中断通行证上应用的网络连接。操作结束后，通行证会按原设置重新联网。") },
            confirmButton = { TextButton(onClick = { result.complete(true) }) { Text("切换热点") } },
            dismissButton = { TextButton(onClick = { result.complete(false) }) { Text("保留当前连接") } },
        )
    }
}
