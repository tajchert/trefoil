/* Thread handoff flow adapted from T3 Code mobile `ThreadHandoffSheet` and `HandoffRequestCard` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.HandoffOptionsLoad
import com.tajchert.trefoil.ui.HandoffUi
import com.tajchert.trefoil.ui.ThreadAdoption
import com.tajchert.trefoil.ui.handoffBusyKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** "Continue on another machine" open for [threadId] of [environmentId]; [error] is the last failed move from it. */
data class HandoffSheet(val environmentId: String, val threadId: String, val error: String? = null)

/**
 * Thread moves for one connection (memory only). [options] are `threadHandoff.options` reads of [environmentId] by thread id, dropped
 * when the connection changes. [busy] holds the [handoffBusyKey]s of moves and answers in flight; a key that is busy takes no second tap.
 * [adoptErrors] are the last refused take-overs of this connection by thread id. Kept across connections, in memory only (a process
 * death forgets them): [claims] are take-overs (`threadHandoff.adopt`) by environment and thread, one at a time, shared by the card and
 * the automatic one; [moves] are threads this controller moved whose landing is not known yet, and [follows] are where they landed,
 * taken over once when this client is connected there (T3 `threadHandoff.start` `onSuccess`).
 */
data class HandoffControllerState(
    val environmentId: String? = null,
    val options: Map<String, HandoffOptionsLoad> = emptyMap(),
    val busy: Set<String> = emptySet(),
    val sheet: HandoffSheet? = null,
    val adoptErrors: Map<String, String> = emptyMap(),
    val claims: Map<ThreadTarget, AdoptClaim> = emptyMap(),
    val moves: Set<FollowedMove> = emptySet(),
    val follows: Set<ThreadTarget> = emptySet(),
)

/**
 * A move of [threadId] on [environmentId] being followed, recorded before its start is sent so an uncertain reply still finds where it
 * landed. [staleFailure] is the earlier failed move it retries: only a later failure ends the follow.
 */
data class FollowedMove(val environmentId: String, val threadId: String, val staleFailure: String? = null)

enum class AdoptPhase { InFlight, Taken, Uncertain }

/**
 * One take-over attempt, recorded before it is sent. [sawStale]: the environment's shell was not live at some point since then, so its
 * next live shell is a fresh snapshot. An [AdoptPhase.Uncertain] one blocks every take-over until that snapshot: then it becomes
 * [AdoptPhase.Taken] if the thread no longer awaits it, or is dropped so the card offers it again (never sent again by itself).
 */
data class AdoptClaim(val phase: AdoptPhase, val sawStale: Boolean = false)

/** Whether moves can be started or answered now: the server moves threads and thread writes are allowed on a live connection. */
internal fun canAnswerThreadHandoff(state: ClientState): Boolean =
    state.threadHandoffSupported && state.connection == ConnectionStatus.Connected && state.canWriteThreads

/**
 * Whether a moved thread can be taken over now: thread writes on a live connection whose shell follows the server. Adopting is local
 * to this machine, so unlike a move it does not need linked environments (T3 `ThreadHandoffCard`).
 */
internal fun canAdoptThread(state: ClientState): Boolean = state.connection == ConnectionStatus.Connected && state.canWriteThreads && state.shellLive

/** Why a moved thread cannot be taken over now: a reconnect hint, T3's wording when this session may not operate, or a catch-up. */
internal fun adoptBlockedReason(state: ClientState): String? = when {
    state.connection != ConnectionStatus.Connected -> "Reconnect to take it over."
    !state.canWriteThreads -> "Only someone who can run agents on this machine can take it over."
    !state.shellLive -> "Catching up with this machine…"
    else -> null
}

/** [threadId]'s move: its projection's when it is the selected thread, else its shell row's. */
private fun handoffOf(state: ClientState, threadId: String): ThreadHandoff? =
    (if (state.selectedThreadId == threadId) state.selectedThreadHandoff else null) ?: state.threads.firstOrNull { it.id == threadId }?.handoff

/** [client]'s shell row of [target] when it awaits a take-over ([isAwaitingAdoption]). */
private fun awaitingAdoption(client: ClientState, target: ThreadTarget): ThreadSummary? =
    client.threads.takeIf { client.environment?.id == target.environmentId }?.firstOrNull { it.id == target.threadId }?.takeIf { it.isAwaitingAdoption }

/**
 * The selected thread when it was moved here over a limited link and nobody has taken it over, read from [client]'s current selection
 * and shell row every time. Hidden once a take-over of it went through; shown busy or uncertain while its [AdoptClaim] says so.
 */
internal fun threadAdoption(state: HandoffControllerState, client: ClientState): ThreadAdoption? {
    val environmentId = client.environment?.id ?: return null
    val threadId = client.selectedThreadId ?: return null
    if (client.selectedHandoff != null) return null
    val target = ThreadTarget(environmentId, threadId)
    val thread = awaitingAdoption(client, target) ?: return null
    val claim = state.claims[target]
    if (claim?.phase == AdoptPhase.Taken) return null
    return ThreadAdoption(environmentId, threadId, thread.linkOrigin?.label.orEmpty(), state.adoptErrors[threadId],
        inFlight = claim?.phase == AdoptPhase.InFlight, uncertain = claim?.phase == AdoptPhase.Uncertain)
}

/**
 * [claims] after [client]: each notes a shell that is not live (another machine, not connected, catching up); an uncertain one meets
 * its fresh snapshot on a live shell of its machine and settles there.
 */
internal fun settleAdoptClaims(claims: Map<ThreadTarget, AdoptClaim>, client: ClientState): Map<ThreadTarget, AdoptClaim> {
    val environmentId = client.environment?.id
    val live = environmentId != null && client.connection == ConnectionStatus.Connected && client.shellLive
    return claims.mapNotNull { (target, claim) ->
        when {
            claim.phase == AdoptPhase.Taken -> target to claim
            !live || target.environmentId != environmentId -> target to if (claim.sawStale) claim else claim.copy(sawStale = true)
            claim.phase == AdoptPhase.Uncertain && claim.sawStale -> {
                val row = client.threads.firstOrNull { it.id == target.threadId }
                if (row == null || row.isAwaitingAdoption) null else target to AdoptClaim(AdoptPhase.Taken)
            }
            else -> target to claim
        }
    }.toMap()
}

/** Whether the selected thread can be moved from here now: [canAnswerThreadHandoff] and no move is under way. */
internal fun canStartThreadHandoff(state: ClientState): Boolean = canAnswerThreadHandoff(state) && state.selectedHandoff.canStartHandoff

/**
 * Why a move cannot be answered now, for the request card: nothing when the server cannot move threads or the view only reads,
 * T3's wording when this session may not operate, a reconnect hint when the connection is not live.
 */
internal fun handoffBlockedReason(state: ClientState): String? = when {
    !state.threadHandoffSupported -> null
    state.connection != ConnectionStatus.Connected -> "Reconnect to answer."
    !state.canWriteThreads -> "Only someone who can run agents on this machine can move it or decline."
    else -> null
}

/** The conversation's view of [state]; machines are named from the saved [environments] (names only, never their tokens). */
internal fun handoffUi(state: HandoffControllerState, environments: List<SavedEnvironment>, client: ClientState, controller: HandoffController,
    openThere: (environmentId: String, threadId: String) -> Unit): HandoffUi = HandoffUi(
    canMove = canAnswerThreadHandoff(client), blockedReason = handoffBlockedReason(client), options = state.options, busy = state.busy, machineNames = environments.associate { it.id to it.name },
    onLoadOptions = { controller.loadOptions(it) }, onStart = controller::start, onCancel = controller::cancel, onOpenThere = openThere,
    onContinueElsewhere = controller::openSheet, sheetThreadId = state.sheet?.threadId, sheetError = state.sheet?.error, onCloseSheet = controller::closeSheet,
    adoption = threadAdoption(state, client), canAdopt = canAdoptThread(client), adoptBlockedReason = adoptBlockedReason(client), onAdopt = controller::adopt,
)

/**
 * Starts and answers thread moves. Each `threadHandoff.start` or `.cancel` is sent once through [track] (counted as a mutation in
 * flight) and never replayed: an uncertain outcome is reported as such. Failures go to the open sheet, or else to [notify].
 */
class HandoffController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
    private val track: suspend (suspend () -> Unit) -> Unit = { it() },
    private val notify: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow(HandoffControllerState())
    val state: StateFlow<HandoffControllerState> = _state.asStateFlow()

    init {
        scope.launch {
            client.state.map { it.environment?.id to (it.connection == ConnectionStatus.Connected) }.distinctUntilChanged().collect { (environmentId, _) ->
                // A new or dropped connection may reach other machines: earlier options and the open sheet no longer apply.
                _state.update { HandoffControllerState(environmentId = environmentId, busy = it.busy, claims = it.claims, moves = it.moves, follows = it.follows) }
            }
        }
        scope.launch { client.state.collect(::observe) }
    }

    /**
     * Settles take-over claims against [client], then follows each move this controller started to where it lands; once this client
     * is connected there with a live shell listing the landed thread, it is taken over once if it still awaits that. A failed move
     * stops being followed; a landed thread that needs no take-over is dropped.
     */
    private fun observe(client: ClientState) {
        _state.update { s -> settleAdoptClaims(s.claims, client).let { if (it == s.claims) s else s.copy(claims = it) } }
        val environmentId = client.environment?.id ?: return
        val landed = _state.value.moves.filter { it.environmentId == environmentId }.mapNotNull { move ->
            val handoff = handoffOf(client, move.threadId) ?: return@mapNotNull null
            when {
                handoff.state == HandoffState.Failed && handoff.handoffId != move.staleFailure -> move to null
                handoff.state == HandoffState.Departed && handoff.threadId != null -> move to ThreadTarget(handoff.environmentId, handoff.threadId!!)
                else -> null
            }
        }
        if (landed.isNotEmpty()) _state.update { s -> s.copy(moves = s.moves - landed.map { it.first }.toSet(), follows = s.follows + landed.mapNotNull { it.second }) }
        if (!canAdoptThread(client)) return
        for (target in _state.value.follows) {
            if (target.environmentId != environmentId) continue
            val row = client.threads.firstOrNull { it.id == target.threadId } ?: continue
            if (row.isAwaitingAdoption) adoptOnce(target, automatic = true) else _state.update { it.copy(follows = it.follows - target) }
        }
    }

    /** "Take over" on a card bound to [environmentId]'s [threadId]. Sent once; a refusal shows the server's reason on the card. */
    fun adopt(environmentId: String, threadId: String) = adoptOnce(ThreadTarget(environmentId, threadId), automatic = false)

    /**
     * One `threadHandoff.adopt` of [target] through [track], never replayed. Under the send guard, the connection must be [target]'s
     * and able to take it over, its fresh shell row must still await that, and no [AdoptClaim] may hold it; the claim (and, for the
     * [automatic] one, consuming its follow) is recorded before sending. A failure before sending releases the claim and keeps the
     * follow; a refusal is shown on the card unless [automatic], which the card still offers; an uncertain outcome is reported and
     * reconciled from the next fresh snapshot ([settleAdoptClaims]).
     */
    private fun adoptOnce(target: ThreadTarget, automatic: Boolean) {
        while (true) {
            val before = _state.value
            if (target in before.claims) {
                // An attempt already answers this landing.
                if (automatic && target in before.follows && !_state.compareAndSet(before, before.copy(follows = before.follows - target))) continue
                return
            }
            val current = client.state.value
            if (!canAdoptThread(current) || awaitingAdoption(current, target) == null) return
            val claimed = before.copy(claims = before.claims + (target to AdoptClaim(AdoptPhase.InFlight)), adoptErrors = before.adoptErrors - target.threadId,
                follows = if (automatic) before.follows - target else before.follows)
            if (_state.compareAndSet(before, claimed)) break
        }
        scope.launch {
            val outcome = try { track { client.adoptHandoff(target.environmentId, target.threadId) }; null }
            catch (e: CancellationException) { throw e }
            catch (_: UncertainOutcomeException) { AdoptPhase.Uncertain }
            catch (e: ThreadHandoffRefused) { e.message ?: ADOPT_FAILED }
            catch (_: Exception) { ADOPT_NOT_SENT }
            _state.update { s ->
                val here = s.environmentId == target.environmentId
                when (outcome) {
                    null -> s.copy(claims = s.claims + (target to AdoptClaim(AdoptPhase.Taken)))
                    AdoptPhase.Uncertain -> {
                        val sawStale = s.claims[target]?.sawStale == true || settleAdoptClaims(mapOf(target to AdoptClaim(AdoptPhase.InFlight)), client.state.value)[target]?.sawStale == true
                        s.copy(claims = s.claims + (target to AdoptClaim(AdoptPhase.Uncertain, sawStale)))
                    }
                    ADOPT_NOT_SENT -> s.copy(claims = s.claims - target, follows = if (automatic) s.follows + target else s.follows,
                        adoptErrors = if (!automatic && here) s.adoptErrors + (target.threadId to ADOPT_FAILED) else s.adoptErrors)
                    else -> s.copy(claims = s.claims - target, adoptErrors = if (!automatic && here) s.adoptErrors + (target.threadId to outcome.toString()) else s.adoptErrors)
                }
            }
            if (outcome == AdoptPhase.Uncertain) notify(ADOPT_UNCERTAIN)
        }
    }

    /** Reads the machines [threadId] can move to; [force] re-reads ones already loaded (the sheet opening). */
    fun loadOptions(threadId: String, force: Boolean = false) {
        val environmentId = client.state.value.environment?.id ?: return
        val current = _state.value
        if (current.environmentId != environmentId) return
        val held = current.options[threadId]
        if (held == HandoffOptionsLoad.Loading || (!force && held is HandoffOptionsLoad.Loaded)) return
        _state.update { it.copy(options = it.options + (threadId to HandoffOptionsLoad.Loading)) }
        scope.launch {
            val load = try { HandoffOptionsLoad.Loaded(client.handoffOptions(threadId)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { HandoffOptionsLoad.Failed(e.message ?: "Could not load linked machines.") }
            _state.update { if (it.environmentId == environmentId) it.copy(options = it.options + (threadId to load)) else it }
        }
    }

    /** "Continue on another machine…" for the selected thread. */
    fun openSheet() {
        val current = client.state.value
        val environmentId = current.environment?.id ?: return
        val threadId = current.selectedThreadId ?: return
        if (!canStartThreadHandoff(current)) return
        _state.update { it.copy(sheet = HandoffSheet(environmentId, threadId)) }
        loadOptions(threadId, force = true)
    }

    fun closeSheet() = _state.update { it.copy(sheet = null) }

    /**
     * A start without [turnItemId] is the sheet's own: only it closes the sheet or shows its failure there. The move is followed to
     * where it lands ([HandoffControllerState.moves]) from before it is sent, so an uncertain reply still follows a move that departs;
     * a refusal or a failure before sending stops following it.
     */
    fun start(threadId: String, environmentId: String, projectId: String?, turnItemId: String?) {
        val retried = handoffOf(client.state.value, threadId)?.takeIf { it.state == HandoffState.Failed }?.handoffId
        var move: FollowedMove? = null
        send(threadId, turnItemId, "Could not move the thread.", fromSheet = turnItemId == null,
            prepare = { s, here -> FollowedMove(here, threadId, retried).also { move = it }.let { m -> s.copy(moves = s.moves.filterNot { it.environmentId == here && it.threadId == threadId }.toSet() + m) } },
            settle = { s, _, outcome -> if (outcome == SendOutcome.Failed) s.copy(moves = s.moves - setOfNotNull(move)) else s }) {
            client.startHandoff(threadId, environmentId, projectId, turnItemId)
        }
    }

    /**
     * Keeping a pending move here stops following it. The move or request answer the user saw is named, so a stale tap
     * cannot end a newer move: keeping here names the thread's move, a request its accepted move.
     */
    fun cancel(threadId: String, turnItemId: String?) {
        val shown = client.state.value
        val handoffId = if (turnItemId == null) handoffOf(shown, threadId)?.handoffId
            else shown.activities.firstNotNullOfOrNull { a -> a.handoffRequest?.takeIf { it.itemId == turnItemId && it.threadId == threadId } }?.acceptedHandoffId
        send(threadId, turnItemId, if (turnItemId == null) "Could not keep the thread here." else "Could not decline the move.", fromSheet = false,
            settle = { s, here, outcome -> if (outcome == SendOutcome.Sent && turnItemId == null) s.copy(moves = s.moves.filterNot { it.environmentId == here && it.threadId == threadId }.toSet()) else s }) {
            client.cancelHandoff(threadId, turnItemId, handoffId)
        }
    }

    private enum class SendOutcome { Sent, Uncertain, Failed }

    /** Sends [block] once; [prepare] is applied with taking the busy slot, [settle] with its outcome. */
    private fun send(threadId: String, turnItemId: String?, failure: String, fromSheet: Boolean,
        prepare: (HandoffControllerState, environmentId: String) -> HandoffControllerState = { s, _ -> s },
        settle: (HandoffControllerState, environmentId: String, SendOutcome) -> HandoffControllerState, block: suspend () -> Unit) {
        val key = handoffBusyKey(threadId, turnItemId)
        val environmentId = client.state.value.environment?.id ?: return
        while (true) {
            // Retried when another update (options loading) lands in between; a busy key takes no second tap.
            val before = _state.value
            if (key in before.busy) return
            val cleared = if (fromSheet && before.sheet?.threadId == threadId) before.sheet.copy(error = null) else before.sheet
            if (_state.compareAndSet(before, prepare(before.copy(busy = before.busy + key, sheet = cleared), environmentId))) break
        }
        scope.launch {
            var outcome = SendOutcome.Failed
            val message = try { track(block); outcome = SendOutcome.Sent; null }
            catch (e: CancellationException) { throw e }
            catch (_: UncertainOutcomeException) { outcome = SendOutcome.Uncertain; "The move outcome is uncertain. Reconnect and check the thread before trying again." }
            catch (e: ThreadHandoffRefused) { e.message ?: failure }
            catch (_: Exception) { failure }
            var shownInSheet = false
            _state.update { held ->
                val s = settle(held, environmentId, outcome)
                val sheet = s.sheet?.takeIf { fromSheet && it.threadId == threadId }
                shownInSheet = sheet != null && message != null
                when {
                    sheet == null -> s.copy(busy = s.busy - key)
                    message == null -> s.copy(busy = s.busy - key, sheet = null)
                    else -> s.copy(busy = s.busy - key, sheet = sheet.copy(error = message))
                }
            }
            if (message != null && !shownInSheet) notify(message)
            // The stream may have shown where the move landed before its reply came back.
            if (outcome != SendOutcome.Failed) observe(client.state.value)
        }
    }
}

private const val ADOPT_FAILED = "Could not take over the thread."
private const val ADOPT_UNCERTAIN = "The take-over outcome is uncertain. Reconnect and check the thread before trying again."
/** A take-over that failed before it was sent (the connection changed or went stale); never shown as such. */
private const val ADOPT_NOT_SENT = "not sent"
