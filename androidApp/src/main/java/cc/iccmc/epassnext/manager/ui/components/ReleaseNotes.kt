package cc.iccmc.epassnext.manager.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun ReleaseNotes(version: String, text: String, expanded: Boolean = false,
                          earlier: List<Pair<String, String>> = emptyList()) {
    if (text.isBlank() && earlier.isEmpty()) return
    var visible by remember(version, text, earlier, expanded) { mutableStateOf(expanded) }
    var history by remember(version, earlier) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { visible = !visible }, contentPadding = PaddingValues(0.dp)) {
            Text(if (visible) "收起更新日志" else "更新日志")
        }
        if (visible) {
            if (text.isNotBlank()) {
                Text(version, style = MaterialTheme.typography.labelLarge)
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }
            if (earlier.isNotEmpty()) {
                TextButton(onClick = { history = !history }) {
                    Text(if (history) "收起中间版本" else "查看中间版本")
                }
                if (history) for ((name, notes) in earlier) {
                    Text(name, style = MaterialTheme.typography.labelLarge)
                    Text(notes, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
