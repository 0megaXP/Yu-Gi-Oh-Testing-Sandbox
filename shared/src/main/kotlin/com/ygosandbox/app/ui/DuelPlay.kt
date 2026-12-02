@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package com.ygosandbox.app.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.GpsFixed
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.ygoengine.DuelCard
import com.ygoengine.DuelDecision
import com.ygoengine.DuelOption
import com.ygoengine.DuelPlace
import com.ygoengine.DuelState
import com.ygosandbox.app.AppViewModel
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

// ---------------- Answers the engine takes besides the options ----------------

/** A person's selection card by card (the engine's LiveDuel::respond): pick or unpick card k, answer, unpick all. */
internal const val PICK_TOGGLE = 1_000_000
internal const val PICK_CONFIRM = 2_000_000
internal const val PICK_CLEAR = 2_000_001

/** Option kinds that are something a card does, shown as icons over the card. */
private val CARD_ACTIONS = setOf("summon", "spsummon", "mset", "sset", "reposition", "activate", "attack")

/** The piles, by the start of a card key ("gy/0/3"). */
internal val PILE_PREFIXES = listOf("gy", "ban", "extra", "deck")

/** Key of one card: a field zone or hand card as [placeKey] has it, a pile's card its own ("gy/0/3"). */
internal fun cardKey(p: DuelPlace): String? {
    val loc = p.location
    return when {
        loc and DuelPlace.MATERIAL != 0 -> null
        loc and DuelPlace.GRAVEYARD != 0 -> "gy/${p.player}/${p.sequence}"
        loc and DuelPlace.BANISHED != 0 -> "ban/${p.player}/${p.sequence}"
        loc and DuelPlace.EXTRA != 0 -> "extra/${p.player}/${p.sequence}"
        loc and DuelPlace.DECK != 0 -> "deck/${p.player}/${p.sequence}"
        else -> placeKey(p)
    }
}

/** The pile ("gy/0") a pile card's key ("gy/0/3") belongs to, or null for a field or hand card. */
internal fun pileOf(key: String): String? {
    val parts = key.split('/')
    return if (parts.size == 3 && parts[0] in PILE_PREFIXES) "${parts[0]}/${parts[1]}" else null
}

/** What a choice does, as an icon and a word. */
internal fun actionLook(o: DuelOption): Pair<ImageVector, String> = when (o.kind) {
    "summon" -> Icons.Default.ArrowUpward to "Summon"
    "spsummon" -> Icons.Default.AutoAwesome to "Special Summon"
    "mset" -> Icons.Default.VisibilityOff to "Set"
    "sset" -> Icons.Default.VerticalAlignBottom to "Set"
    "reposition" -> Icons.Default.ScreenRotation to "Change position"
    "attack" -> Icons.Default.GpsFixed to "Attack"
    "activate" -> Icons.Default.Bolt to "Activate"
    else -> Icons.Default.Check to o.label
}

// ---------------- The person's decision, as the board shows it ----------------

/**
 * The person's current decision laid out on the board: which cards can do what (icons over them),
 * the phases they can move to, the cards a selection can pick, the zones they can choose and the
 * battle positions. What can't be shown on the board ([listOptions]: yes/no questions, an effect
 * to choose, a name to declare) is offered as buttons in the decision panel, as the game asks it.
 */
internal class PlayCtx(val d: DuelDecision) {
    enum class Mode { ACT, PICK, UNSELECT, ZONE, POSITION, LIST }

    /** Card key → the options that card offers (Summon, Set, activate an effect...). */
    val actions = LinkedHashMap<String, MutableList<Pair<Int, DuelOption>>>()
    /** "battle", "main2", "end" → option. */
    val phases = HashMap<String, Int>()
    /** Don't respond / Cancel / Done selecting. */
    var pass: Int? = null
    var passLabel = ""
    /** Zone key ("m/0/2") → option. */
    val zones = HashMap<String, Int>()
    val positions = ArrayList<Pair<Int, DuelOption>>()
    val pick = d.pick
    /** Card key → index into [pick]'s cards. */
    val pickKeys = HashMap<String, Int>()
    /** select/unselect: card key → option. */
    val unselect = LinkedHashMap<String, Int>()
    /** Everything else: buttons in the panel. */
    val listOptions = ArrayList<Pair<Int, DuelOption>>()

    init {
        d.options.forEachIndexed { i, o ->
            val key = o.place?.let(::cardKey)
            when {
                pick != null && o.kind == "select" -> Unit  // picked card by card instead
                d.type == "select/unselect" && o.kind == "select" && key != null && key !in unselect -> unselect[key] = i
                o.kind in CARD_ACTIONS && key != null && d.type in setOf("idle", "battle", "chain") ->
                    actions.getOrPut(key) { ArrayList() } += i to o
                o.kind in setOf("battle", "main2", "end") && d.type in setOf("idle", "battle") -> phases[o.kind] = i
                o.kind == "pass" -> { pass = i; passLabel = o.label }
                d.type == "place" && o.zone != null && placeKey(o.zone!!) != null -> zones[placeKey(o.zone!!)!!] = i
                d.type == "position" && o.position != 0 -> positions += i to o
                else -> listOptions += i to o
            }
        }
        pick?.cards?.forEachIndexed { k, c -> cardKey(c.place)?.let { pickKeys.putIfAbsent(it, k) } }
    }

    val mode: Mode = when {
        pick != null && pickKeys.isNotEmpty() -> Mode.PICK
        unselect.isNotEmpty() -> Mode.UNSELECT
        zones.isNotEmpty() -> Mode.ZONE
        positions.isNotEmpty() -> Mode.POSITION
        actions.isEmpty() && phases.isEmpty() -> Mode.LIST
        else -> Mode.ACT
    }

    /** Picked card keys (selections). */
    val pickedKeys: Set<String>
        get() = pick?.picked?.mapNotNull { k -> pick.cards.getOrNull(k)?.place?.let(::cardKey) }?.toSet() ?: emptySet()

    /** The card keys a click does something with now. */
    fun live(key: String): Boolean = when (mode) {
        Mode.ACT -> key in actions
        Mode.PICK -> key in pickKeys
        Mode.UNSELECT -> key in unselect
        Mode.ZONE -> key in zones
        else -> false
    }

    /** Cards in piles that can act or be picked now, by pile ("gy/0" → their keys). */
    fun livePiles(): Map<String, List<String>> {
        val keys = when (mode) {
            Mode.ACT -> actions.keys
            Mode.PICK -> pickKeys.keys
            Mode.UNSELECT -> unselect.keys
            else -> emptySet()
        }
        return keys.mapNotNull { k -> pileOf(k)?.let { it to k } }.groupBy({ it.first }, { it.second })
    }
}

/**
 * What the board remembers while the person plays: the card whose action icons are open, the
 * card under the pointer (its picture in the preview), where the pointer is, and the monster
 * that was told to attack (its arrow follows the pointer to the targets).
 */
internal class BoardPlay {
    /** Card key whose icons are shown. */
    var focus by mutableStateOf<String?>(null)
    /** The focus came from hovering (it closes when the pointer leaves). */
    var focusByHover by mutableStateOf(false)
    /** The pointer is over the icons. */
    var overIcons by mutableStateOf(false)
    /** The card key under the pointer, and its card (the preview's). */
    var hoverKey by mutableStateOf<String?>(null)
    var preview by mutableStateOf(0L)
    /** Where the pointer is (root coordinates; mouse only). */
    var pointer by mutableStateOf<Offset?>(null)
    /** The monster attacking: its place, while its target is picked. */
    var attacker by mutableStateOf<DuelPlace?>(null)
    /** A pile's card list open as a dialog ("gy/0"), or a selection's cards ("pick"). */
    var openPile by mutableStateOf<String?>(null)
    /** The card whose effects are listed to choose one (several effects on one card). */
    var effectsOf by mutableStateOf<String?>(null)
}

/**
 * Clicks, long presses, right clicks and hovering on one card or slot of the board: [onClick]
 * does what the card offers now (or opens its details when nothing), a long press or right click
 * always opens its details, and the pointer entering or leaving is reported for the action icons
 * and the preview.
 */
internal fun Modifier.playable(
    onClick: () -> Unit,
    onDetails: () -> Unit,
    onHover: ((Boolean) -> Unit)? = null,
): Modifier = this
    .pointerInput(onDetails, onHover) {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                when (e.type) {
                    PointerEventType.Enter -> onHover?.invoke(true)
                    PointerEventType.Exit -> onHover?.invoke(false)
                    PointerEventType.Press -> if (e.buttons.isSecondaryPressed) {
                        e.changes.forEach { it.consume() }
                        onDetails()
                    }
                    else -> Unit
                }
            }
        }
    }
    .combinedClickable(onClick = onClick, onLongClick = onDetails)

/** The glow around a card that can do something now, pulsing gently; stronger once picked. */
@Composable
internal fun Modifier.glow(color: Color?, picked: Boolean): Modifier {
    if (color == null) return this
    val pulse by rememberInfiniteTransition(label = "glow").animateFloat(
        0.45f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "glow",
    )
    val a = if (picked) 1f else pulse
    return this
        .background(color.copy(alpha = if (picked) 0.35f else 0.12f * a), RoundedCornerShape(5.dp))
        .border(if (picked) 3.dp else 2.dp, color.copy(alpha = a), RoundedCornerShape(5.dp))
}

/** Gold: a card that can act. Cyan: a card a selection can pick. Green: a free zone to choose. */
internal val GLOW_ACT = Color(0xFFFFC107)
internal val GLOW_PICK = Color(0xFF26C6DA)
internal val GLOW_ZONE = Color(0xFF66BB6A)

/** How a card key looks and behaves on the board right now. */
internal class SlotLook(val color: Color?, val picked: Boolean, val onClick: (() -> Unit)?)

/** Decides each card's glow and what a click on it does, from the person's decision. */
internal class BoardInput(
    val ctx: PlayCtx?,
    val play: BoardPlay,
    val choose: (Int) -> Unit,
) {
    fun look(key: String?): SlotLook {
        val c = ctx ?: return SlotLook(null, false, null)
        if (key == null || !c.live(key)) return SlotLook(null, false, null)
        return when (c.mode) {
            PlayCtx.Mode.ACT -> SlotLook(GLOW_ACT, play.focus == key) {
                play.focus = key
                play.focusByHover = false
            }
            PlayCtx.Mode.PICK -> SlotLook(GLOW_PICK, key in c.pickedKeys) { choose(PICK_TOGGLE + c.pickKeys.getValue(key)) }
            PlayCtx.Mode.UNSELECT -> SlotLook(GLOW_PICK, false) { choose(c.unselect.getValue(key)) }
            PlayCtx.Mode.ZONE -> SlotLook(GLOW_ZONE, false) { choose(c.zones.getValue(key)) }
            else -> SlotLook(null, false, null)
        }
    }

    /** The pointer entered or left card [key] (a card [code] the viewer can see, else 0). */
    fun hover(key: String, code: Long, inside: Boolean) {
        if (inside) {
            play.hoverKey = key
            if (code != 0L) play.preview = code
            val c = ctx
            if (c != null && c.mode == PlayCtx.Mode.ACT && key in c.actions && pileOf(key) == null) {
                play.focus = key
                play.focusByHover = true
            }
        } else if (play.hoverKey == key) {
            play.hoverKey = null
        }
    }

    /** A pile was clicked: its list, where its cards can be played or picked. */
    fun openPile(pile: String) {
        play.openPile = pile
    }
}

/** Closes hover-opened icons a moment after the pointer leaves both the card and the icons. */
@Composable
internal fun HoverCloser(play: BoardPlay) {
    LaunchedEffect(play.hoverKey, play.overIcons, play.focus) {
        if (play.focusByHover && play.focus != null && play.hoverKey != play.focus && !play.overIcons) {
            kotlinx.coroutines.delay(350)
            if (play.hoverKey != play.focus && !play.overIcons) play.focus = null
        }
    }
}

// ---------------- Action icons over a card ----------------

/**
 * The icons over the focused card: one per thing it can do (Summon, Special Summon, Set, change
 * position, attack, activate). A card with several effects has one activate icon that lists them.
 */
@Composable
internal fun ActionIcons(input: BoardInput, spots: BoardSpots, origin: Offset, bottom: Int) {
    val ctx = input.ctx ?: return
    val play = input.play
    val key = play.focus ?: return
    if (ctx.mode != PlayCtx.Mode.ACT || pileOf(key) != null) return
    val opts = ctx.actions[key] ?: return
    val r = spots.rect(key) ?: return
    val density = LocalDensity.current
    // one icon per kind; the effects of one card share the activate icon
    val byKind = opts.groupBy { it.second.kind }
    var width by remember { mutableStateOf(0) }
    var height by remember { mutableStateOf(0) }
    // above the card, or below it when it is near the top of the window
    val above = r.top - origin.y > with(density) { 64.dp.toPx() }
    Box(
        Modifier
            .offset {
                IntOffset(
                    (r.center.x - origin.x - width / 2f).roundToInt(),
                    (if (above) r.top - origin.y - height - 4.dp.toPx() else r.bottom - origin.y + 4.dp.toPx()).roundToInt(),
                )
            }
            .onGloballyPositioned { width = it.size.width; height = it.size.height }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Initial)
                        if (e.type == PointerEventType.Enter) play.overIcons = true
                        if (e.type == PointerEventType.Exit) play.overIcons = false
                    }
                }
            },
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (play.effectsOf == key) EffectList(opts.filter { it.second.kind == "activate" }) { i ->
                play.effectsOf = null
                play.focus = null
                input.choose(i)
            }
            Row(
                Modifier.clip(RoundedCornerShape(18.dp)).background(Color(0xE6101418)).padding(horizontal = 4.dp, vertical = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                byKind.forEach { (kind, list) ->
                    val (icon, word) = actionLook(list.first().second)
                    ActionIcon(icon, word) {
                        if (kind == "activate" && list.size > 1) {
                            play.effectsOf = if (play.effectsOf == key) null else key
                            return@ActionIcon
                        }
                        val (i, o) = list.first()
                        if (o.kind == "attack") play.attacker = o.place
                        play.focus = null
                        play.effectsOf = null
                        input.choose(i)
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionIcon(icon: ImageVector, word: String, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(Brush.radialGradient(listOf(Color(0xFFFFE082), Color(0xFFFF8F00)))),
            contentAlignment = Alignment.Center) {
            Icon(icon, word, tint = Color(0xFF3E2723), modifier = Modifier.size(20.dp))
        }
        Text(word, color = Color.White, fontSize = 9.sp, maxLines = 1)
    }
}

/** A card's effects to choose from, each by its own text. */
@Composable
private fun EffectList(opts: List<Pair<Int, DuelOption>>, onChoose: (Int) -> Unit) {
    Column(
        Modifier.padding(bottom = 4.dp).widthIn(max = 300.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xF0101418)).padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        opts.forEach { (i, o) ->
            Text(
                o.effect.ifBlank { o.label }, color = Color.White, fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable { onChoose(i) }
                    .background(Color(0x33FFC107)).padding(horizontal = 8.dp, vertical = 5.dp),
            )
        }
    }
}

// ---------------- The attack arrow ----------------

/**
 * While the person picks the target of an attack: an arrow from the attacking monster to the
 * pointer (a mouse), or to the target under it / last picked.
 */
@Composable
internal fun AttackArrow(input: BoardInput, spots: BoardSpots, origin: Offset, color: Color) {
    val ctx = input.ctx ?: return
    val from = input.play.attacker ?: return
    if (ctx.mode != PlayCtx.Mode.PICK && ctx.mode != PlayCtx.Mode.LIST) return
    val start = spots.find(from)?.center ?: return
    val hovered = input.play.hoverKey?.takeIf { it in ctx.pickKeys }?.let { spots.rect(it)?.center }
    val picked = ctx.pickedKeys.firstOrNull()?.let { spots.rect(it)?.center }
    val end = hovered ?: picked ?: input.play.pointer ?: return
    val pulse by rememberInfiniteTransition(label = "arrow").animateFloat(0.6f, 1f, infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "a")
    Canvas(Modifier.fillMaxSize()) {
        val a = start - origin
        val b = end - origin
        val c = color.copy(alpha = pulse)
        drawLine(c, a, b, strokeWidth = 6.dp.toPx(), cap = StrokeCap.Round)
        val ang = atan2(b.y - a.y, b.x - a.x)
        val head = 18.dp.toPx()
        for (side in listOf(-1, 1)) {
            val t = ang + Math.PI.toFloat() + side * 0.5f
            drawLine(c, b, Offset(b.x + head * cos(t), b.y + head * sin(t)), strokeWidth = 6.dp.toPx(), cap = StrokeCap.Round)
        }
        drawCircle(c, radius = 10.dp.toPx(), center = a, style = Stroke(3.dp.toPx()))
    }
}

// ---------------- The decision panel ----------------

/**
 * What the person is asked, beside the board: a short line saying what to do on the board, the
 * buttons it needs (move to a phase, don't respond, confirm a selection), and the questions the
 * board can't show (yes/no, an effect to choose, a name to declare) as buttons.
 */
@Composable
internal fun PlayPanel(vm: AppViewModel, s: DuelState, human: Int, input: BoardInput, onOpen: (List<Long>, Int) -> Unit) {
    val ctx = input.ctx ?: return
    val d = ctx.d
    val choose = input.choose
    val title = when (ctx.mode) {
        PlayCtx.Mode.ACT -> when (d.type) {
            "battle" -> "Battle Phase: pick a monster to attack with (glowing), or move on"
            "chain" -> "Respond? Glowing cards can be chained"
            else -> "${s.phase}: play a glowing card, or move on"
        }
        PlayCtx.Mode.PICK -> d.prompt.ifBlank { "Select cards" }
        PlayCtx.Mode.UNSELECT -> d.prompt.ifBlank { "Select cards" }
        PlayCtx.Mode.ZONE -> "Choose a zone (glowing)"
        PlayCtx.Mode.POSITION -> "Choose a battle position"
        PlayCtx.Mode.LIST -> when (d.type) {
            "effect yes/no" -> "Use this effect?"
            "yes/no" -> "Choose"
            "option" -> "Choose an effect"
            else -> d.prompt
        }
    }
    Text(title, fontWeight = FontWeight.SemiBold)
    val piles = ctx.livePiles()
    if (piles.isNotEmpty() && ctx.mode != PlayCtx.Mode.PICK) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            piles.forEach { (pile, keys) ->
                OutlinedButton(onClick = { input.openPile(pile) }) {
                    Text("${pileName(pile, human)} (${keys.size})", maxLines = 1)
                }
            }
        }
    }
    when (ctx.mode) {
        PlayCtx.Mode.PICK -> PickControls(vm, ctx, input)
        PlayCtx.Mode.POSITION -> PositionChoice(vm, ctx.positions, choose)
        else -> Unit
    }
    // buttons: phases, pass / cancel / done, and the list questions
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf("battle" to "Battle Phase", "main2" to "Main Phase 2", "end" to "End Phase").forEach { (k, label) ->
            ctx.phases[k]?.let { i -> Button(onClick = { choose(i) }) { Text(label) } }
        }
        ctx.pass?.let { i -> OutlinedButton(onClick = { choose(i) }) { Text(passWord(ctx)) } }
    }
    if (ctx.listOptions.isNotEmpty()) ListChoices(vm, d, ctx.listOptions, choose)
}

private fun passWord(ctx: PlayCtx): String = when {
    ctx.d.type == "chain" -> "Don't respond"
    ctx.mode == PlayCtx.Mode.UNSELECT -> "Done"
    ctx.passLabel.isNotBlank() -> ctx.passLabel
    else -> "Cancel"
}

internal fun pileName(pile: String, human: Int): String {
    val parts = pile.split('/')
    val whose = if (parts.getOrNull(1)?.toIntOrNull() == human) "Your" else "Opponent's"
    val what = when (parts[0]) {
        "gy" -> "GY"
        "ban" -> "banished"
        "extra" -> "Extra Deck"
        "deck" -> "Deck"
        else -> parts[0]
    }
    return "$whose $what"
}

/** A selection's count, the total a Sum needs, and Confirm / Clear; the cards off the board in a list. */
@Composable
private fun PickControls(vm: AppViewModel, ctx: PlayCtx, input: BoardInput) {
    val pick = ctx.pick ?: return
    val n = pick.picked.size
    val need = when {
        pick.min == pick.max -> "${pick.max}"
        else -> "${pick.min}–${pick.max}"
    }
    Text(
        "Picked $n of $need" + if (pick.sum > 0) " · total ${if (pick.atLeast) "at least " else ""}${pick.sum}" else "",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    // cards off the board (Deck, piles): picked from a list; the board's own glow where they are
    val off = pick.cards.count { c -> cardKey(c.place)?.let { pileOf(it) != null } ?: true }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { input.choose(PICK_CONFIRM) }, enabled = pick.ready) { Text("Confirm") }
        if (n > 0) OutlinedButton(onClick = { input.choose(PICK_CLEAR) }) { Text("Clear") }
        if (off > 0) OutlinedButton(onClick = { input.play.openPile = "pick" }) { Text("Show the cards ($off)") }
    }
}

/** A Summon's battle position: the card shown in each position it can take. */
@Composable
private fun PositionChoice(vm: AppViewModel, positions: List<Pair<Int, DuelOption>>, choose: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
        positions.forEach { (i, o) ->
            val defense = o.position and 0xC != 0
            val down = o.position and 0xA != 0
            Column(
                Modifier.clip(RoundedCornerShape(8.dp)).clickable { choose(i) }.glow(GLOW_ACT, false).padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.rotate(if (defense) 90f else 0f)) {
                        if (down) CardBackSmall(40) else CardThumbnail(vm, o.code, width = 40)
                    }
                }
                Text(
                    when {
                        down && defense -> "Set"
                        down -> "Face-down ATK"
                        defense -> "Defense"
                        else -> "Attack"
                    },
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@Composable
internal fun CardBackSmall(width: Int) {
    Box(
        Modifier.width(width.dp).aspectRatio(0.686f).clip(RoundedCornerShape(3.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF5B3A1E), Color(0xFF2E1B0E))))
            .border(1.dp, Color(0xFFB8860B), RoundedCornerShape(3.dp)),
    )
}

/** Questions the board can't show: each answer a button, with its card where it has one. */
@Composable
private fun ListChoices(vm: AppViewModel, d: DuelDecision, options: List<Pair<Int, DuelOption>>, choose: (Int) -> Unit) {
    Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        options.forEach { (i, o) ->
            val passive = o.kind in setOf("pass", "no", "end", "main2")
            Surface(
                color = if (passive) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().clickable { choose(i) },
            ) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (o.code != 0L) {
                        CardThumbnail(vm, o.code, width = 28)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        when (o.kind) {
                            "yes" -> if (d.type == "effect yes/no") "Yes, use it" else o.label.removePrefix("Yes: ").let { "Yes — $it" }
                            "no" -> if (d.type == "effect yes/no") "No" else "No"
                            else -> o.label
                        },
                        style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

// ---------------- Card lists: GY, banished, Extra Deck, and a selection's cards ----------------

/**
 * A pile's cards as a grid (or, for a selection, the cards it can pick): the ones that can act or
 * be picked now glow; a click plays (with the card's icons under it) or picks, a long press or
 * right click opens the card. The opponent's face-down Extra Deck shows card backs.
 */
@Composable
internal fun PileDialog(
    vm: AppViewModel,
    s: DuelState,
    human: Int,
    reveal: Boolean,
    input: BoardInput,
    onOpen: (List<Long>, Int) -> Unit,
) {
    val play = input.play
    val pile = play.openPile ?: return
    val ctx = input.ctx
    // the cards: (key, code, visible)
    val cards: List<Triple<String, Long, Boolean>> = if (pile == "pick") {
        ctx?.pick?.cards?.mapNotNull { c -> cardKey(c.place)?.let { Triple(it, c.code, true) } }.orEmpty()
    } else {
        val (kind, who) = pile.split('/').let { it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
        val p = s.players.getOrNull(who) ?: return
        val list: List<DuelCard> = when (kind) {
            "gy" -> p.graveyard
            "ban" -> p.banished
            "extra" -> p.extra
            else -> emptyList()
        }
        // the top of the pile first
        list.mapIndexed { i, c ->
            val slot = if (c.slot >= 0) c.slot else i
            Triple("$kind/$who/$slot", c.code, kind != "extra" || who == human || reveal || c.faceUp)
        }.reversed()
    }
    var chosen by remember(pile) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { play.openPile = null },
        title = {
            Text(
                if (pile == "pick") (ctx?.d?.prompt ?: "Select cards") else "${pileName(pile, human)} (${cards.size})",
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (cards.isEmpty()) Text("Empty")
                if (pile == "pick" && ctx?.pick != null) {
                    val pk = ctx.pick
                    Text("Picked ${pk.picked.size} of ${if (pk.min == pk.max) "${pk.max}" else "${pk.min}–${pk.max}"}",
                        style = MaterialTheme.typography.bodySmall)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    cards.forEachIndexed { idx, (key, code, visible) ->
                        val look = input.look(key)
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(64.dp)) {
                            Box(
                                Modifier.glow(look.color, look.picked).padding(3.dp).playable(
                                    onClick = {
                                        when {
                                            ctx?.mode == PlayCtx.Mode.ACT && key in ctx.actions -> chosen = if (chosen == key) null else key
                                            look.onClick != null -> look.onClick.invoke()
                                            visible -> onOpen(cards.filter { it.third }.map { it.second }, cards.filter { it.third }.indexOfFirst { it.first == key }.coerceAtLeast(0))
                                        }
                                    },
                                    onDetails = { if (visible) onOpen(listOf(code), 0) },
                                    onHover = { inside -> if (inside && visible) play.preview = code },
                                ),
                            ) {
                                if (visible) CardThumbnail(vm, code, width = 56) else CardBackSmall(56)
                                if (look.picked) Box(
                                    Modifier.align(Alignment.TopEnd).size(18.dp).clip(CircleShape).background(GLOW_PICK),
                                    contentAlignment = Alignment.Center,
                                ) { Icon(Icons.Default.Check, "Picked", tint = Color.White, modifier = Modifier.size(14.dp)) }
                            }
                            if (visible) Text(vm.db.find(code)?.name ?: "", fontSize = 9.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center)
                            // this card's actions, under it
                            if (chosen == key && ctx != null) ctx.actions[key]?.let { opts ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    opts.forEach { (i, o) ->
                                        val (icon, word) = actionLook(o)
                                        Row(
                                            Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xFFFFB300)).clickable {
                                                play.openPile = null
                                                input.choose(i)
                                            }.padding(horizontal = 4.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(icon, word, tint = Color(0xFF3E2723), modifier = Modifier.size(14.dp))
                                            Text(
                                                if (o.kind == "activate" && opts.count { it.second.kind == "activate" } > 1) o.effect.ifBlank { word }.take(40) else word,
                                                fontSize = 9.sp, color = Color(0xFF3E2723), maxLines = 2,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (pile == "pick" && ctx?.pick != null) {
                Button(onClick = { input.choose(PICK_CONFIRM) }, enabled = ctx.pick.ready) { Text("Confirm") }
            } else {
                TextButton(onClick = { play.openPile = null }) { Text("Close") }
            }
        },
        dismissButton = { if (pile == "pick") TextButton(onClick = { play.openPile = null }) { Text("Hide") } },
    )
}

// ---------------- The card under the pointer, large (a computer's side panel) ----------------

/** The card the pointer is (or was last) over: its picture and text, like YGO Omega's card panel. */
@Composable
internal fun CardPreview(vm: AppViewModel, code: Long, modifier: Modifier = Modifier) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(10.dp), modifier = modifier.fillMaxWidth()) {
        if (code == 0L) {
            Box(Modifier.fillMaxWidth().height(60.dp), contentAlignment = Alignment.Center) {
                Text("Point at a card to read it here", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Surface
        }
        val card = vm.db.find(code)
        Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AsyncImage(
                model = card?.imageUrl() ?: "https://images.ygoprodeck.com/images/cards/$code.jpg",
                contentDescription = card?.name, contentScale = ContentScale.Crop,
                modifier = Modifier.width(110.dp).aspectRatio(0.686f).clip(RoundedCornerShape(4.dp)),
            )
            Column(Modifier.weight(1f).heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
                Text(card?.name ?: "Card $code", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                if (card != null) {
                    val stats = listOfNotNull(
                        card.attribute.takeIf { it.isNotBlank() },
                        card.race.takeIf { it.isNotBlank() },
                        card.level?.let { if (card.isLink) "Link $it" else if (card.isXyz) "Rank $it" else "Level $it" },
                        if (card.atk != null) "ATK ${card.atk}" + (card.def?.let { " / DEF $it" } ?: "") else null,
                    ).joinToString(" · ")
                    Text(card.type + if (stats.isNotEmpty()) " · $stats" else "", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    Text(card.desc, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** Follows the mouse over the whole board (for the attack arrow), without taking its clicks. */
internal fun Modifier.trackPointer(play: BoardPlay, origin: () -> Offset): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent(PointerEventPass.Initial)
            when (e.type) {
                PointerEventType.Move, PointerEventType.Enter -> e.changes.firstOrNull()?.let { play.pointer = it.position + origin() }
                PointerEventType.Exit -> play.pointer = null
                else -> Unit
            }
        }
    }
}

/** Remembers where an element is in the window (for overlays drawn in window coordinates). */
internal fun Modifier.rootOrigin(set: (Offset) -> Unit): Modifier = onGloballyPositioned { set(it.positionInRoot()) }

/** True when [r] holds [p]. */
internal fun Rect.holds(p: Offset) = p.x in left..right && p.y in top..bottom
