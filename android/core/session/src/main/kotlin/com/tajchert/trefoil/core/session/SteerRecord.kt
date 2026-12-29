/* Adapted from T3 Code client-runtime operations/commands.ts dispatchMessage (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.protocol.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** T3 `LATE_REPLY_DELAY`: a steer whose reply is on time never scans the thread. */
internal const val LATE_STEER_REPLY_MS = 1_000L

/**
 * Whether [projection] shows that the host committed the steer [messageId] into the running turn. A steering item without a
 * provider turn is a restart, which proves nothing yet.
 */
internal fun recordsSteer(projection: JsonObject, threadId: String, messageId: String): Boolean =
    (projection["turnItems"] as? JsonArray).orEmpty().asReversed().any { element ->
        val item = element as? JsonObject ?: return@any false
        item.string("messageId") == messageId && item.string("type") == "user_message" && item.string("threadId") == threadId &&
            item.string("inputIntent") == "steer" && item.string("providerTurnId").isNotEmpty() &&
            item.string("status").let { it == "pending" || it == "completed" }
    }
