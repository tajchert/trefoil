package com.tajchert.trefoil.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.security.RecentSearchStore
import com.tajchert.trefoil.ui.adaptive.focusRing
import com.tajchert.trefoil.ui.adaptive.handPointer

/** One machine's history (see [RecentSearchStore]), removed with the machine. Read from disk once search opens. */
@Stable
internal class RecentSearches(private val store: RecentSearchStore, private val all: State<Map<String, List<String>>>, private val environmentId: String?) {
    val queries: List<String> get() = environmentId?.let { all.value[it] }.orEmpty()

    fun load() { if (environmentId != null) store.load() }
    fun remember(query: String) { if (environmentId != null && query.isNotBlank()) store.remember(environmentId, query) }
    fun clear() { if (environmentId != null) store.clear(environmentId) }
}

@Composable
internal fun rememberRecentSearches(environmentId: String?): RecentSearches {
    val store = RecentSearchStore.get(LocalContext.current)
    val all = store.searches.collectAsState()
    return remember(environmentId, store) { RecentSearches(store, all, environmentId) }
}

/** Shown under an open, empty search field: tap a query to run it again. */
@Composable
internal fun RecentSearchList(queries: List<String>, pick: (String) -> Unit, clear: () -> Unit, modifier: Modifier = Modifier) {
    val c = Tf.colors
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("Recent searches", Modifier.weight(1f).semantics { heading() })
            TextButton(clear) { Text("Clear search history", color = c.muted) }
        }
        queries.forEach { query ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).focusRing().handPointer()
                    .clickable(onClickLabel = "Search again", role = Role.Button) { pick(query) }.padding(horizontal = 30.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(TfIcons.Search, null, Modifier.size(16.dp), tint = c.muted)
                Text(query, style = TrefoilType.preview, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
