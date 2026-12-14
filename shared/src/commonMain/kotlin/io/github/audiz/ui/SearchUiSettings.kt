package io.github.audiz.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.AppConfigKeys
import io.github.audiz.loadAppConfig
import io.github.audiz.saveAppConfig
import io.github.audiz.search.SearchSource

internal data class SearchUiConfig(
    val sourcesInSheet: Boolean = true,
    val sourceOrder: List<SearchSource> = SearchSource.entries,
    val hiddenSources: Set<SearchSource> = emptySet(),
)

internal fun normalizeSearchSourceOrder(saved: String?): List<SearchSource> {
    val restored = saved.orEmpty().split(',').mapNotNull { name ->
        SearchSource.entries.firstOrNull { it.name == name.trim() }
    }.distinct()
    return restored + SearchSource.entries.filterNot { it in restored }
}

internal fun normalizeHiddenSearchSources(
    saved: String?,
    order: List<SearchSource> = SearchSource.entries,
): Set<SearchSource> {
    val hidden = saved.orEmpty().split(',').mapNotNull { name ->
        SearchSource.entries.firstOrNull { it.name == name.trim() }
    }.toSet()
    return if (order.any { it !in hidden }) hidden else hidden - order.last()
}

internal object SearchUiSettings {
    private var state by mutableStateOf(load())

    val config: SearchUiConfig get() = state
    val visibleSources: List<SearchSource>
        get() = state.sourceOrder.filterNot { it in state.hiddenSources }

    private fun load(): SearchUiConfig {
        val order = normalizeSearchSourceOrder(loadAppConfig(AppConfigKeys.SEARCH_SOURCE_ORDER))
        return SearchUiConfig(
            sourcesInSheet = loadAppConfig(AppConfigKeys.SEARCH_SOURCES_IN_SHEET) != "false",
            sourceOrder = order,
            hiddenSources = normalizeHiddenSearchSources(
                loadAppConfig(AppConfigKeys.SEARCH_HIDDEN_SOURCES), order,
            ),
        )
    }

    fun setSourcesInSheet(enabled: Boolean) {
        state = state.copy(sourcesInSheet = enabled)
        saveAppConfig(AppConfigKeys.SEARCH_SOURCES_IN_SHEET, enabled.toString())
    }

    fun setVisible(source: SearchSource, visible: Boolean) {
        val hidden = if (visible) state.hiddenSources - source else state.hiddenSources + source
        val normalized = normalizeHiddenSearchSources(hidden.joinToString(",") { it.name }, state.sourceOrder)
        state = state.copy(hiddenSources = normalized)
        saveAppConfig(AppConfigKeys.SEARCH_HIDDEN_SOURCES, normalized.joinToString(",") { it.name })
    }

    fun move(source: SearchSource, delta: Int) {
        val order = state.sourceOrder.toMutableList()
        val from = order.indexOf(source)
        val to = (from + delta).coerceIn(0, order.lastIndex)
        if (from < 0 || from == to) return
        order.removeAt(from)
        order.add(to, source)
        state = state.copy(sourceOrder = order)
        saveAppConfig(AppConfigKeys.SEARCH_SOURCE_ORDER, order.joinToString(",") { it.name })
    }
}
