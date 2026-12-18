package com.tajchert.trefoil.ui

import android.content.Context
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.rememberSearchQuery
import com.tajchert.trefoil.ui.adaptive.focusRing
import com.tajchert.trefoil.ui.adaptive.handPointer
import org.json.JSONArray

/**
 * The recent thread searches of each machine, newest first. App-private preferences (the app opts out of backup),
 * removed with the machine. Queries are user content: never logged.
 */
class RecentSearchStore(context: Context) {
    private val prefs = context.getSharedPreferences("trefoil.search", Context.MODE_PRIVATE)

    fun read(environmentId: String): List<String> {
        val stored = prefs.getString(environmentId, null) ?: return emptyList()
        return runCatching { JSONArray(stored).let { array -> List(array.length()) { array.getString(it) } } }.getOrDefault(emptyList())
    }

    fun write(environmentId: String, queries: List<String>) {
        prefs.edit().apply { if (queries.isEmpty()) remove(environmentId) else putString(environmentId, JSONArray(queries).toString()) }.apply()
    }

    fun clear(environmentId: String) = write(environmentId, emptyList())
}

/** One machine's history as state; read from disk the first time it is shown or added to. */
@Stable
internal class RecentSearches(private val store: () -> RecentSearchStore, private val environmentId: String?) {
    private val state by lazy { mutableStateOf(environmentId?.let { store().read(it) }.orEmpty()) }
    val queries: List<String> get() = state.value

    fun remember(query: String) = replace(rememberSearchQuery(queries, query))
    fun clear() = replace(emptyList())

    private fun replace(next: List<String>) {
        if (environmentId == null || next == queries) return
        state.value = next
        store().write(environmentId, next)
    }
}

@Composable
internal fun rememberRecentSearches(environmentId: String?): RecentSearches {
    val context = LocalContext.current
    return remember(environmentId) { RecentSearches({ RecentSearchStore(context) }, environmentId) }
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
