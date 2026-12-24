package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun CompactHeader(
    title: String,
    sync: SyncState,
    fetched: Long,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    backTag: String,
    refreshTag: String,
    connected: Boolean? = null,
    notice: String? = null,
    noticeIsError: Boolean = false,
    statusAction: (@Composable () -> Unit)? = null,
    onTitle: (() -> Unit)? = null,
    subtitle: String? = null,
) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Tool(Glyph.Back, ui.back, backTag, onBack)
        BoxWithConstraints(Modifier.weight(1f)) {
            // Leave room for the title even with a long localized error or large system text.
            val scale = LocalDensity.current.fontScale
            val stacked = maxWidth < 184.dp * scale
            val statusWidth = if (stacked) maxWidth else maxWidth * .55f
            val fullLabelWidth = if (sync.issue != null) 200.dp else 136.dp
            val compact = statusWidth < fullLabelWidth * scale
            val heading: @Composable (Modifier) -> Unit = { modifier ->
                Column(modifier.then(
                    if (onTitle == null) Modifier else Modifier.clickable(onClick = onTitle).heightIn(min = 44.dp)
                ).padding(end = 8.dp), verticalArrangement = Arrangement.Center) {
                    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                        color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            val status: @Composable () -> Unit = {
                Box(Modifier.widthIn(max = statusWidth)) {
                    if (statusAction != null) statusAction()
                    else if (notice == null) SyncStatus(sync, fetched, connected, compact = compact)
                    else Text(
                        notice, color = if (noticeIsError) colors.error else colors.primary,
                        style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End,
                    )
                }
            }
            if (stacked) {
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalAlignment = Alignment.End) {
                    heading(Modifier.fillMaxWidth())
                    status()
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    heading(Modifier.weight(1f))
                    status()
                }
            }
        }
        if (sync.refreshing) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        } else Tool(Glyph.Refresh, ui.refresh, refreshTag, onRefresh)
    }
}
