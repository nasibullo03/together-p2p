package dev.together.p2p.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.together.p2p.updater.UpdateState

@Composable
fun UpdateDownloadProgress(
    @Suppress("UNUSED_PARAMETER") state: UpdateState.Downloading,
    @Suppress("UNUSED_PARAMETER") modifier: Modifier = Modifier,
) = Unit
