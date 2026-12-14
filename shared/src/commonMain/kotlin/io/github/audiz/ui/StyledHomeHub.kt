package io.github.audiz.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.audiz.SearchViewModel

@Composable
internal fun HomeHub(
    viewModel: SearchViewModel,
    scrollState: ScrollState,
    onOpenMediaLibrary: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenCollections: () -> Unit,
    modifier: Modifier = Modifier,
) {
    HomeHub(
        viewModel = viewModel,
        scrollState = scrollState,
        onOpenMediaLibrary = onOpenMediaLibrary,
        onOpenDevices = onOpenDevices,
        onOpenCollections = onOpenCollections,
        hasHeroCover = false,
        modifier = modifier,
    )
}
