package com.ygosandbox.app.play

import com.ygoengine.DuelActivation
import com.ygoengine.DuelMove
import com.ygoengine.DuelState
import com.ygoengine.Progress
import com.ygoengine.ReplayReview

/**
 * A replay imported from a file (Replay review screen): the simulator's own saved duels (.json)
 * or YGO Omega replays (.bytes, followed in the rules core by the engine), watched step by step
 * on the board and reviewed by the engine.
 */
data class ReplayImportUi(
    /** The replay as the engine rebuilds it ({"setup","responses"}), null before one is open. */
    val replay: String? = null,
    val title: String = "",
    /** "YGO Sandbox duel" / "YGO Omega replay". */
    val source: String = "",
    /** Per engine player: who it is ("You", "Opponent", or the saved duel's names). */
    val names: List<String> = listOf("Player 1", "Player 2"),
    /** The player whose hidden cards are shown (the recording player), -1: both. */
    val viewer: Int = -1,
    /** Steps in the replay, and the one shown (0 = the start). */
    val steps: Int = 0,
    val at: Int = 0,
    val state: DuelState? = null,
    /** What the shown step did, and the log so far (by step, so going back trims it). */
    val log: List<Pair<Int, LogEntry>> = emptyList(),
    val moves: List<DuelMove> = emptyList(),
    val activations: List<DuelActivation> = emptyList(),
    val picks: List<com.ygoengine.DuelPick> = emptyList(),
    val moveBatch: Int = 0,
    val loading: String? = null,
    val error: String? = null,
    /** About the rebuild ("Rebuilt up to turn 6 of 9: ..."), shown above the board. */
    val note: String? = null,
    /** YGO Omega replays: the file, so the plain viewer can show what the engine couldn't rebuild. */
    val omegaBytes: ByteArray? = null,
    val playing: Boolean = false,
    // the engine's review
    val reviewPlayers: Set<Int> = setOf(0, 1),
    val reviewing: Boolean = false,
    val reviewProgress: Progress? = null,
    val review: ReplayReview? = null,
)
