@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.ygosandbox.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ygoengine.ReviewMoment
import com.ygosandbox.app.AppViewModel
import com.ygosandbox.app.UiState
import com.ygosandbox.app.model.GameFormat
import com.ygosandbox.app.play.DuelUi
import kotlinx.coroutines.delay

/** A decision the engine would have played differently by at least this much win chance is marked. */
private const val MARK_LOSS = 0.05

/**
 * Replay review: a replay file from outside the app (a YGO Sandbox duel saved from the simulator,
 * or a YGO Omega replay, rebuilt in the rules core) watched step by step on the duel board, and
 * reviewed by the engine: at each decision it searches the position as that player saw it and
 * marks the plays it would have made differently.
 */
@Composable
fun ReplayReviewScreen(ui: UiState, vm: AppViewModel) {
    val r = ui.replayImport
    var pager by remember { mutableStateOf<Pair<List<Long>, Int>?>(null) }
    var plain by remember(r.title) { mutableStateOf(false) }
    if (plain && r.omegaBytes != null) {
        // the whole YGO Omega game from its messages (no engine): what the follower couldn't rebuild too
        PlainOmegaViewer(vm, r.omegaBytes, r.names, r.viewer.coerceAtLeast(0), onBack = { plain = false })
        return
    }
    if (r.replay == null || r.state == null) {
        Column(Modifier.fillMaxSize()) {
            Header("Replay review", onBack = { vm.back() })
            Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Open a replay file to watch it on the duel board and let the engine review it: at each decision it " +
                        "searches the position as that player saw it and marks the plays it would have made differently.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "• YGO Sandbox duels: the .json files the simulator's Save replay makes (from this device or another).\n" +
                        "• YGO Omega replays: .bytes files, from your replay folder or sent by someone. The engine rebuilds the " +
                        "game in its rules core first; a card that works differently in Omega, or a coin flip, can stop it partway.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when {
                    r.loading != null -> {
                        Text(r.loading)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    else -> Button(onClick = { vm.importReplay() }) { Text("Open a replay file") }
                }
                r.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }
        return
    }

    val s = r.state
    val d = DuelUi(
        active = true, state = s, bottom = r.viewer.coerceAtLeast(0), human = r.viewer, names = r.names,
        // a saved simulator duel: both hands face up, as the simulator shows a bot duel
        setup = com.ygosandbox.app.play.DuelSetup(reveal = r.viewer < 0),
        log = r.log.map { it.second }, moves = r.moves, activations = r.activations, picks = r.picks, moveBatch = r.moveBatch,
    )
    val marked = remember(r.review) { r.review?.moments?.filter { it.loss >= MARK_LOSS && !it.agrees }.orEmpty() }
    val here = r.review?.moments?.firstOrNull { it.step == r.at }

    // Auto play: the next step after this one's animations end.
    LaunchedEffect(r.playing, r.at) {
        if (!r.playing) return@LaunchedEffect
        if (r.at >= r.steps) { vm.setReplayPlaying(false); return@LaunchedEffect }
        delay(400)
        delay((vm.duelAnimationsUntil - System.currentTimeMillis()).coerceAtLeast(0L) + 500)
        vm.replayStep(1)
    }

    Box(Modifier.fillMaxSize()) {
        DuelBoardScreen(
            d, vm, onOpen = { codes, i -> pager = codes to i },
            title = "${r.title} · Turn ${s.turn} · ${s.phase}",
            actions = { TextButton(onClick = { vm.closeImportedReplay() }) { Text("Other file") } },
            controls = { _ ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    r.note?.let { note ->
                        Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (r.omegaBytes != null) TextButton(onClick = { plain = true }) { Text("Watch the whole game (plain viewer)") }
                    }
                    here?.let { MomentCard(it, r.names, current = true) }
                    Text(
                        r.log.lastOrNull { it.first == r.at }?.second?.text ?: if (r.at == 0) "The start: both opening hands." else "",
                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(enabled = r.at > 0, onClick = { vm.setReplayPlaying(false); vm.replayStep(-1) }) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = null)
                            Text("Previous")
                        }
                        Button(enabled = r.at < r.steps, onClick = { vm.setReplayPlaying(false); vm.replayStep(1) }) {
                            Text("Next")
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                        }
                        FilledTonalButton(enabled = r.playing || r.at < r.steps, onClick = { vm.setReplayPlaying(!r.playing) }) {
                            Icon(if (r.playing) Icons.Default.Pause else Icons.Default.PlayArrow, contentDescription = null)
                            Text(if (r.playing) "Stop" else "Auto play")
                        }
                    }
                    var drag by remember(r.at) { mutableStateOf(r.at.toFloat()) }
                    Slider(
                        value = drag, onValueChange = { drag = it }, valueRange = 0f..r.steps.coerceAtLeast(1).toFloat(),
                        onValueChangeFinished = { vm.setReplayPlaying(false); vm.replayJump(drag.toInt()) },
                    )
                    Text(
                        "Step ${r.at} of ${r.steps} · ${r.source}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    r.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            // the engine's review as a tab next to the duel log
            logTabs = listOf(
                LogTab(
                    when {
                        r.reviewing -> "Engine analysis…"
                        r.review != null -> "Engine analysis (${marked.size})"
                        else -> "Engine analysis"
                    },
                ) { ReviewPanel(vm, r, marked) },
            ),
        )
        pager?.let { (codes, start) ->
            CardPager(
                codes.map { PagerItem(it, vm.db.find(it)?.name ?: "Unknown card", vm.db.find(it)) },
                start, GameFormat.TCG, onClose = { pager = null },
            )
        }
    }
}

@Composable
private fun ReviewPanel(vm: AppViewModel, r: com.ygosandbox.app.play.ReplayImportUi, marked: List<ReviewMoment>) {
    run {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when {
                r.reviewing -> {
                    val p = r.reviewProgress
                    Text(
                        if (p != null && p.total > 0) "Searching decision ${p.done + 1} of ${p.total}…" else "Finding the decisions…",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (p != null && p.total > 0) LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton(onClick = { vm.stopReview() }) { Text("Stop (keep what it found)") }
                }
                r.review == null -> {
                    Text("Whose plays:", style = MaterialTheme.typography.bodySmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        (0..1).forEach { p ->
                            FilterChip(selected = p in r.reviewPlayers, onClick = { vm.toggleReviewPlayer(p) }, label = { Text(r.names[p]) })
                        }
                    }
                    Text(
                        "About a second per decision on a computer, a few on a phone.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = { vm.reviewImportedReplay() }) { Text("Review with the engine") }
                }
                else -> {
                    val rv = r.review
                    Text(
                        "${rv.reviewed} decisions reviewed" + (if (rv.cancelled) " (stopped early)" else "") + ": " +
                            if (marked.isEmpty()) "the engine agrees with every play, or prefers another by very little."
                            else "${marked.size} where it would have played differently. Tap one to see the position.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        marked.forEach { m ->
                            Box(Modifier.clickable { vm.setReplayPlaying(false); vm.replayJump(m.step) }) {
                                MomentCard(m, r.names, current = m.step == r.at)
                            }
                        }
                    }
                    TextButton(onClick = { vm.reviewImportedReplay() }) { Text("Review again") }
                }
            }
        }
    }
}

/** One reviewed decision: what was played and what the engine preferred, with the win chances it saw. */
@Composable
private fun MomentCard(m: ReviewMoment, names: List<String>, current: Boolean) {
    fun pct(v: Double) = "${(v * 100).toInt()}%"
    val agrees = m.agrees || m.loss < MARK_LOSS
    Surface(
        color = when {
            agrees -> MaterialTheme.colorScheme.surfaceContainerHigh
            m.loss >= 0.15 -> MaterialTheme.colorScheme.errorContainer
            else -> MaterialTheme.colorScheme.tertiaryContainer
        },
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Turn ${m.turn} · ${names.getOrElse(m.player) { "P${m.player + 1}" }}" + if (current) " · this position" else "",
                    style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                )
                if (!agrees) Text("−${pct(m.loss)}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            }
            Text(
                "Played: ${m.played}" + (m.playedMean?.let { " (${pct(it)})" } ?: " (not considered)"),
                style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
            if (agrees) Text("The engine agrees.", style = MaterialTheme.typography.bodySmall)
            else Text(
                "Engine: ${m.best} (${pct(m.bestMean)})",
                style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The plain viewer (ReplayPlayback: from the replay's messages, no engine), for an imported YGO Omega file. */
@Composable
private fun PlainOmegaViewer(vm: AppViewModel, bytes: ByteArray, names: List<String>, me: Int, onBack: () -> Unit) {
    var steps by remember(bytes) { mutableStateOf<List<com.ygosandbox.app.history.ReplayStep>?>(null) }
    var problem by remember(bytes) { mutableStateOf<String?>(null) }
    var index by remember(bytes) { mutableStateOf(0) }
    var batch by remember(bytes) { mutableStateOf(0) }
    var forward by remember(bytes) { mutableStateOf(false) }
    LaunchedEffect(bytes) {
        runCatching {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                com.ygosandbox.app.history.ReplayPlayback.build(bytes, vm.db, names)
            }
        }.onSuccess { steps = it }.onFailure { problem = it.message ?: it.toString() }
    }
    val all = steps
    if (all.isNullOrEmpty()) {
        Column(Modifier.fillMaxSize()) {
            Header("Replay", onBack = onBack)
            Text(problem ?: "Reading the replay…", Modifier.padding(16.dp))
        }
        return
    }
    val step = all[index]
    val ui = DuelUi(
        active = true, state = step.state, bottom = me, human = me, names = names,
        log = all.take(index + 1).flatMap { it.log },
        moves = if (forward) step.state.moves else emptyList(),
        activations = if (forward) step.state.activations else emptyList(),
        moveBatch = batch,
    )
    DuelBoardScreen(
        ui, vm, onOpen = { _, _ -> },
        title = "Replay · Turn ${step.state.turn} · ${step.state.phase}",
        actions = { TextButton(onClick = onBack) { Text("Back to the review") } },
        controls = { _ ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(enabled = index > 0, onClick = { forward = false; index-- }) { Text("Previous") }
                Button(enabled = index < all.size - 1, onClick = { forward = true; batch++; index++ }) { Text("Next") }
                Text("${index + 1} / ${all.size}", Modifier.width(80.dp), style = MaterialTheme.typography.bodySmall)
            }
        },
    )
}
