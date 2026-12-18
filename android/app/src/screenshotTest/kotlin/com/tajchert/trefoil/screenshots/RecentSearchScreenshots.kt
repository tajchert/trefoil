package com.tajchert.trefoil.screenshots

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.ui.RecentSearchList
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.ThreadSearchField

@Composable
private fun RecentSearchesUnderTheField() {
    Column(Modifier.fillMaxSize().background(Tf.colors.bg).padding(top = 8.dp)) {
        ThreadSearchField("", {}, close = {})
        RecentSearchList(listOf("host key", "release notes", "a much longer query that runs past the end of the row and is cut there"), pick = {}, clear = {})
    }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 280)
@Composable
fun RecentSearches_Light() {
    PinnedTheme(darkTheme = false) { RecentSearchesUnderTheField() }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 280, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun RecentSearches_Dark() {
    PinnedTheme(darkTheme = true) { RecentSearchesUnderTheField() }
}
