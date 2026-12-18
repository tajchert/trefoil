package com.tajchert.trefoil.ui

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Test hook: when provided, the hot composables beside a streaming transcript (the composer, its pickers, the thread list and
 * its rows) call it each time they compose, with their name. Null in the app. Read in the composable's own body (a separate
 * composable for it could be skipped, since its argument never changes).
 * See RecompositionCountTest.
 */
internal val LocalRecompositionProbe = staticCompositionLocalOf<((String) -> Unit)?> { null }
