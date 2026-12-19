package cc.iccmc.epassnext.wireless

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class NewFolderDialogTest {
    @get:Rule val ui = createComposeRule()

    private fun show(parent: String, create: suspend (String) -> Unit) {
        val open = mutableStateOf(true)
        ui.setContent {
            if (open.value) NewFolderDialog(parent, busy = false, onDismiss = { open.value = false }, create = create)
        }
    }

    @Test fun invalidNameAndCancelNeverStartCreation() {
        show("/root") { fail("不应发起创建请求") }
        ui.onNodeWithText("创建").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextInput("../其他")
        ui.onNodeWithText("创建").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextReplacement("照片")
        ui.onNodeWithText("创建").assertIsEnabled()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("新建文件夹").assertDoesNotExist()
    }

    @Test fun duplicateKeepsNameAndAllowsRetryInSameParent() {
        val targets = mutableListOf<String>()
        show("/sd/相册") {
            targets.add(it)
            if (targets.size == 1) throw WirelessFiles.FileError(17)
        }
        ui.onNode(hasSetTextAction()).performTextInput("冬天")
        ui.onNodeWithText("创建").performClick()
        ui.onNodeWithText("已存在同名文件或文件夹，请换个名称").assertIsDisplayed()
        ui.onNode(hasSetTextAction()).assertTextContains("冬天").performTextReplacement("冬天 2")
        ui.onNode(hasSetTextAction()).performImeAction()
        ui.onNodeWithText("新建文件夹").assertDoesNotExist()
        assertEquals(listOf("/sd/相册/冬天", "/sd/相册/冬天 2"), targets)
    }

    @Test fun creationWaitsForDeviceAcknowledgement() {
        val done = CompletableDeferred<Unit>()
        val targets = mutableListOf<String>()
        show("/") { targets.add(it); done.await() }
        ui.onNode(hasSetTextAction()).performTextInput("资料")
        ui.onNodeWithText("创建").performClick()
        ui.onNodeWithText("创建中…").assertIsNotEnabled()
        ui.onNodeWithText("取消").assertIsNotEnabled()
        ui.runOnIdle { done.complete(Unit) }
        ui.onNodeWithText("新建文件夹").assertDoesNotExist()
        assertEquals(listOf("/资料"), targets)
    }
}
