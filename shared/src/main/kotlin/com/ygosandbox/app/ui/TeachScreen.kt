@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.ygosandbox.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ygoengine.DuelState
import com.ygosandbox.app.AppViewModel
import com.ygosandbox.app.history.LearningShare
import com.ygosandbox.app.history.TeachQueue
import com.ygosandbox.app.model.GameFormat
import com.ygosandbox.app.play.DuelUi
import kotlinx.coroutines.launch

/**
 * Teach the engine: one position at a time from the queue the nightly runs pick (engine/src/teach.h),
 * on the duel board as the deciding player saw it (the opponent's hand face-down). The legal answers
 * are buttons; the engine's own pick stays hidden until the answer is given. Answers are kept here and
 * uploaded in batches; the next nightly run trains on them at full weight.
 */
@Composable
fun TeachScreen(vm: AppViewModel) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var problem by remember { mutableStateOf<String?>(null) }
    var item by remember { mutableStateOf<TeachQueue.Item?>(null) }
    var state by remember { mutableStateOf<DuelState?>(null) }
    var waiting by remember { mutableIntStateOf(0) }
    var pending by remember { mutableIntStateOf(TeachQueue.pendingCount()) }
    var sendNote by remember { mutableStateOf<String?>(null) }
    // the answer being given: the chosen label, others marked "also fine", a note; then the reveal
    var chosen by remember { mutableStateOf<String?>(null) }
    var also by remember { mutableStateOf(setOf<String>()) }
    var note by remember { mutableStateOf("") }
    var revealed by remember { mutableStateOf(false) }
    var pager by remember { mutableStateOf<Pair<List<Long>, Int>?>(null) }

    suspend fun send() {
        runCatching { TeachQueue.upload() }
            .onSuccess { n -> if (n > 0) sendNote = "$n answer${if (n == 1) "" else "s"} sent to the engine's learning" }
            .onFailure { e -> sendNote = "Not sent yet: ${e.message ?: e.javaClass.simpleName}" }
        pending = TeachQueue.pendingCount()
    }

    suspend fun next() {
        chosen = null; also = emptySet(); note = ""; revealed = false
        val list = TeachQueue.waiting()
        waiting = list.size
        val it = list.firstOrNull()
        item = it
        state = null
        if (it == null) return
        problem = null
        runCatching {
            val duel = vm.engine().openReplay(it.replay, it.to, it.player)
            try { duel.state() } finally { duel.close() }
        }.onSuccess { s ->
            if (s.decision == null || s.decision!!.player != it.player) {
                // this engine plays the game differently now: the position can't be shown; skip it
                TeachQueue.answer(TeachQueue.Answer(it.id, null, emptyList(), "position didn't rebuild", true, System.currentTimeMillis()))
                next()
            } else state = s
        }.onFailure { e ->
            TeachQueue.answer(TeachQueue.Answer(it.id, null, emptyList(), "position didn't rebuild: ${e.message}", true, System.currentTimeMillis()))
            next()
        }
    }

    LaunchedEffect(Unit) {
        runCatching { TeachQueue.load(LearningShare.teachQueue(TeachQueue.cacheFile)) }
            .onFailure { e -> problem = e.message }
        next()
        loading = false
        if (TeachQueue.pendingCount() > 0) send()
    }

    val it = item
    val s = state
    if (loading || it == null || s == null) {
        Column(Modifier.fillMaxSize()) {
            Header("Teach the engine", onBack = { vm.back() })
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    loading -> { Text("Getting the positions…"); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    it != null -> { Text("Setting up the position…"); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    else -> {
                        Text(
                            "No positions waiting. Each nightly run adds about 30: the ones where your judgement teaches the engine the most.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text("${TeachQueue.answeredCount()} answered on this device.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedButton(onClick = {
                            scope.launch {
                                loading = true
                                runCatching { TeachQueue.load(LearningShare.teachQueue(TeachQueue.cacheFile, force = true)) }
                                next(); loading = false
                            }
                        }) { Text("Check for new positions") }
                    }
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (pending > 0) Text("$pending answer${if (pending == 1) "" else "s"} waiting to be sent.", style = MaterialTheme.typography.bodySmall)
                sendNote?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
        return
    }

    val me = it.player
    val names = List(2) { p ->
        val deck = it.decks.getOrNull(p).orEmpty()
        (if (p == me) "You" else "Opponent") + if (deck.isNotBlank()) " ($deck)" else ""
    }
    val ui = DuelUi(active = true, state = s, bottom = me, human = me, names = names)
    fun who(line: String) = line.replace("P$me ", "You ").replace("P${1 - me} ", "Opponent ")

    Box(Modifier.fillMaxSize()) {
        DuelBoardScreen(
            ui, vm, onOpen = { codes, i -> pager = codes to i },
            title = "Teach · Turn ${s.turn} · ${s.phase}",
            actions = {},
            controls = { _ ->
                Column(
                    Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(TeachQueue.sourceText(it.src), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    if (it.recent.isNotEmpty()) Text(
                        it.recent.takeLast(3).joinToString("\n") { l -> who(l) },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 6, overflow = TextOverflow.Ellipsis,
                    )
                    if (!revealed) {
                        Text(if (chosen == null) "What would you do?" else "Anything else just as good? (optional)", style = MaterialTheme.typography.bodyMedium)
                        it.labels.forEach { label ->
                            val isChosen = chosen == label
                            if (chosen == null) {
                                OutlinedButton(onClick = { chosen = label }, modifier = Modifier.fillMaxWidth()) {
                                    Text(label, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                }
                            } else {
                                FilterChip(
                                    selected = isChosen || label in also,
                                    enabled = !isChosen,
                                    onClick = { also = if (label in also) also - label else also + label },
                                    label = { Text((if (isChosen) "Your answer: " else "") + label, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                        if (chosen != null) {
                            OutlinedTextField(
                                value = note, onValueChange = { note = it.take(300) }, modifier = Modifier.fillMaxWidth(),
                                label = { Text("Why (optional)") }, maxLines = 3,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    scope.launch {
                                        TeachQueue.answer(TeachQueue.Answer(it.id, chosen, also.toList(), note, false, System.currentTimeMillis()))
                                        pending = TeachQueue.pendingCount()
                                        revealed = true
                                    }
                                }) { Text("Save answer") }
                                TextButton(onClick = { chosen = null; also = emptySet() }) { Text("Change") }
                            }
                        } else {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = {
                                    scope.launch {
                                        TeachQueue.answer(TeachQueue.Answer(it.id, null, emptyList(), "not sure", true, System.currentTimeMillis()))
                                        pending = TeachQueue.pendingCount()
                                        next()
                                    }
                                }) { Text("Not sure / skip") }
                            }
                        }
                    } else {
                        val agreed = chosen == it.pick || it.pick in also
                        val mean = { l: String -> it.means.getOrNull(it.labels.indexOf(l))?.takeIf { m -> m >= 0 } }
                        Text(
                            if (agreed) "The engine agreed: ${it.pick}" else "The engine picked: ${it.pick}",
                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                        )
                        val mine = chosen?.let(mean)
                        val its = mean(it.pick)
                        if (!agreed && mine != null && its != null) Text(
                            "It rated your answer ${"%.0f".format((its - mine) * 100)} points lower (win chance ${"%.0f".format(mine * 100)}% against ${"%.0f".format(its * 100)}%). Your answer teaches it otherwise.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        it.human?.let { h -> Text("The real player chose: $h", style = MaterialTheme.typography.bodySmall) }
                        Button(onClick = {
                            scope.launch {
                                if (TeachQueue.pendingCount() >= 5) send()
                                next()
                            }
                        }) { Text("Next position") }
                    }
                    Text(
                        "$waiting waiting · ${TeachQueue.answeredCount()} answered" +
                            if (pending > 0) " · $pending to send" else "",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (pending > 0) TextButton(onClick = { scope.launch { send() } }) { Text("Send answers now") }
                    sendNote?.let { n -> Text(n, style = MaterialTheme.typography.bodySmall) }
                }
            },
        )
        pager?.let { (codes, start) ->
            CardPager(
                codes.map { PagerItem(it, vm.db.find(it)?.name ?: "Unknown card", vm.db.find(it)) },
                start, GameFormat.TCG, onClose = { pager = null },
            )
        }
    }
}
