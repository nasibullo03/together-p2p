package dev.together.p2p.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.together.p2p.updater.UpdateState
import dev.together.p2p.updater.formatDownloadStatus

@Composable
fun UpdateDownloadProgress(
    state: UpdateState.Downloading,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = formatDownloadStatus(state),
            style = MaterialTheme.typography.bodySmall,
        )
        if (state.totalBytes > 0L && state.downloadedBytes > 0L) {
            LinearProgressIndicator(
                progress = { (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}
