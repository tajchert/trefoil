package com.tajchert.trefoil.core.session

/** T3 `HEADER_SOCKET_PATIENCE`: a proxy that drops an upgrade carrying credentials says nothing, so a silent one gives way to a ticket. */
internal const val HEADER_SOCKET_PATIENCE_MS = 1_000L

/**
 * Origins where a WebSocket upgrade with a DPoP token and proof in its headers was refused (401/403) or stayed silent. For [ttlMillis]
 * they are asked with a ticket straight away; then the headers are tried again. Memory only, for the client's lifetime.
 * [nowMillis] must never go back.
 */
internal class HeaderUpgradeMemory(private val nowMillis: () -> Long, private val ttlMillis: Long = 3_600_000) {
    private val refusedAt = mutableMapOf<String, Long>()

    fun usesTicket(origin: String): Boolean = synchronized(refusedAt) {
        val at = refusedAt[origin] ?: return false
        if (nowMillis() - at < ttlMillis) return true
        refusedAt.remove(origin)
        false
    }

    fun refused(origin: String) = synchronized(refusedAt) { refusedAt[origin] = nowMillis() }

    fun worked(origin: String) { synchronized(refusedAt) { refusedAt.remove(origin) } }
}
