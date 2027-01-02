package cc.iccmc.epassnext.design

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeUIViewController
import platform.UIKit.UIViewController

@OptIn(ExperimentalComposeUiApi::class)
fun deviceIdentityController(dark: Boolean, status: String): UIViewController =
    ComposeUIViewController(configure = { opaque = false }) {
        DeviceIdentity(if (dark) NextDesign.sableOps else NextDesign.loneTrail, status)
    }
