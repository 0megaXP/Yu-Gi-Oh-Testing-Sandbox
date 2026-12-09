package com.ygosandbox.app

import com.ygosandbox.app.platform.AppPlatform
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ygosandbox.app.data.Banlists
import com.ygosandbox.app.data.CardDatabase
import com.ygosandbox.app.data.DeckSearch
import com.ygosandbox.app.data.DeckStore
import com.ygosandbox.app.data.MyDeckStore
import com.ygosandbox.app.model.DeckPart
import com.ygosandbox.app.model.SavedDeck
import com.ygosandbox.app.data.Settings
import com.ygosandbox.app.model.DeckAnalysis
import com.ygosandbox.app.model.GameFormat
import com.ygosandbox.app.model.TimeSpan
import com.ygosandbox.app.net.ApiException
import com.ygosandbox.app.update.UpdateInfo
import com.ygosandbox.app.update.Updater
import com.ygoengine.AnalysisRequest
import com.ygoengine.Knowledge
import com.ygoengine.SearchSettings
import com.ygoengine.SideState
import com.ygoengine.YgoEngine
import com.ygosandbox.app.play.DeckChoice
import com.ygosandbox.app.play.DuelMode
import com.ygosandbox.app.play.DuelSetup
import com.ygosandbox.app.play.DuelUi
import com.ygosandbox.app.play.LogEntry
import com.ygosandbox.app.play.FirstPlayer
import com.ygoengine.LiveDuel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import com.ygosandbox.app.play.PlayState
import com.ygosandbox.app.play.deckChoices
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.ygosandbox.app.platform.CrashReports
import kotlinx.coroutines.launch

sealed interface Screen {
    data object Menu : Screen
    data object Decks : Screen
    data object NewSearch : Screen
    data class DeckDetail(val id: String) : Screen
    data object Cards : Screen
    data object MyDecks : Screen
    data class DeckEditor(val id: String) : Screen
    data object Duel : Screen
    /** Your YGO Omega matches (Best of 3), from the replay folder. */
    data object MatchHistory : Screen
    /** One game of the match history, replayed move by move. */
    data class ReplayViewer(val gameId: String) : Screen
    data object Settings : Screen
    /** A deck learning on this computer (Windows). */
    data object Learn : Screen
    /** A replay file from outside the app, watched and reviewed by the engine. */
    data object ReplayReview : Screen
}

enum class DbStatus { LOADING, MISSING, READY, DOWNLOADING, ERROR }

data class UiState(
    val stack: List<Screen> = listOf(Screen.Menu),
    val dbStatus: DbStatus = DbStatus.LOADING,
    val dbProgress: Float = 0f,
    val dbError: String? = null,
    /** Bumped whenever the card list changes, so screens re-read it. */
    val dbRevision: Int = 0,
    val cardCount: Int = 0,
    val archetypes: List<String> = emptyList(),
    val decks: List<DeckAnalysis> = emptyList(),
    /** The user's own decks, most recently edited first. */
    val myDecks: List<SavedDeck> = emptyList(),
    /** Progress text while a deck search runs, otherwise null. */
    val searching: String? = null,
    /** Show deck lists as a grid of card pictures. */
    val deckGrid: Boolean = true,
    val message: String? = null,
    val update: UpdateInfo? = null,
    val updateProgress: Float? = null,
    /** Play engine: setup, progress and results; also the side plan. */
    val play: PlayState = PlayState(),
    /** Duel simulator. */
    val duel: DuelUi = DuelUi(),
    /** Deck learning (Windows). */
    val learn: com.ygosandbox.app.play.LearnUi = com.ygosandbox.app.play.LearnUi(),
    /** A replay imported from a file, watched and reviewed. */
    val replayImport: com.ygosandbox.app.play.ReplayImportUi = com.ygosandbox.app.play.ReplayImportUi(),
) {
    val screen: Screen get() = stack.last()
}

private const val AUTO_LEARN_EVERY_MS = 5 * 60_000L

class AppViewModel : ViewModel() {
    val settings = Settings()
    val db = CardDatabase()
    private val store = DeckStore()
    private val myStore = MyDeckStore()
    private val search = DeckSearch(db)
    private var searchJob: Job? = null

    private val _ui = MutableStateFlow(
        UiState(
            decks = store.load().sortedByDescending { it.createdAt },
            myDecks = myStore.load().sortedByDescending { it.updatedAt },
        ),
    )
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    init {
        _ui.update { it.copy(deckGrid = settings.deckGrid) }
        checkForUpdates(manual = false)
        viewModelScope.launch { openCardDatabase() }
        viewModelScope.launch { autoLearn() }
        viewModelScope.launch { autoTraining() }
        viewModelScope.launch { engineUpdates() }
    }

    /**
     * Loads the engine library (a downloaded engine that crashes here is set aside on the next
     * start), then looks for a newer engine now and then.
     */
    private suspend fun engineUpdates() {
        val update = com.ygosandbox.app.update.EngineUpdate
        val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            // loads the native library (the class's first use)
            runCatching { Class.forName("com.ygoengine.YgoNative") }.isSuccess
        }
        if (loaded) update.opened() else update.failedToLoad()
        kotlinx.coroutines.delay(15_000)
        while (true) {
            if (update.automatic && visible) update.check(com.ygosandbox.app.platform.AppPlatform.current.engineLibAsset)
            kotlinx.coroutines.delay(6 * 3600_000L)
        }
    }

    // ---------- Replays sent to the engine by themselves ----------

    /** Whether new YGO Omega replays are sent to the engine by themselves (Settings → YGO Omega replays). */
    var autoLearnReplays: Boolean
        get() = com.ygosandbox.app.platform.AppPlatform.current.preferences("replays").getBoolean("auto_learn", true)
        set(v) {
            com.ygosandbox.app.platform.AppPlatform.current.preferences("replays").edit().putBoolean("auto_learn", v).apply()
            if (v) viewModelScope.launch { learnFromNewReplays(since = 0L) }
        }

    /**
     * Once the card database is open, and then every few minutes while the app runs: the replay
     * folder's new games go to the engine (the same analysis as "Analyze replays"), and to the
     * match history. Lines left unreplayed when the app was closed are picked up too.
     */
    private suspend fun autoLearn() {
        _ui.first { it.dbStatus == DbStatus.READY }
        var since = 0L
        while (true) {
            val started = System.currentTimeMillis()
            if (autoLearnReplays && learnFromNewReplays(since)) since = started - 120_000L
            kotlinx.coroutines.delay(AUTO_LEARN_EVERY_MS)
        }
    }

    /** Sends the replays saved since [since] (all for 0) that the engine hasn't seen. False when it couldn't look. */
    private suspend fun learnFromNewReplays(since: Long): Boolean {
        val platform = com.ygosandbox.app.platform.AppPlatform.current
        val folder = platform.preferences("replays").getString("omega_folder", null) ?: platform.omegaReplays?.path ?: return false
        // the engine is busy with a duel, or a run is on: try again next time
        // only while the app is on screen (a phone doesn't let background work start from behind)
        if (!visible) return false
        if (_ui.value.duel.active || db.cards.isEmpty()) return false
        // a replay analysis already running: the engine learning upload still goes ahead
        val analysing = com.ygosandbox.app.combos.ReplayLearning.state.value.running
        val files = runCatching {
            platform.readFolder(folder, ".bytes") { name, modified ->
                since == 0L || com.ygosandbox.app.combos.OmegaImport.savedAt(name, modified) >= since
            }
        }.getOrNull() ?: return false
        val data = com.ygosandbox.app.combos.ReplayLearning.database()
        val fresh = files.filter { (_, b) -> com.ygosandbox.app.combos.OmegaImport.id(b) !in data.ids }
        val waiting = data.pending().size + data.outdated.size
        if (!analysing && (fresh.isNotEmpty() || (since == 0L && waiting > 0))) {
            CrashReports.note("Replays to the engine: ${fresh.size} new, $waiting waiting")
            com.ygosandbox.app.combos.ReplayLearning.analyze(files, db, ::engine)
        }
        // and the engine's nightly learning on GitHub, when a token is set (Settings)
        val share = com.ygosandbox.app.history.LearningShare
        val sharing = share.enabled && share.token.isNotBlank()
        val shareBusy = sharing && share.state.value.running
        if (sharing && !shareBusy) viewModelScope.launch { share.send(files, db, ::engine) }
        // the match history gets the new games as well
        val history = com.ygosandbox.app.history.MatchHistory
        if (fresh.isNotEmpty() && !history.state.value.running) {
            val known = history.known()
            if (files.any { (_, b) -> com.ygosandbox.app.combos.OmegaImport.id(b) !in known }) {
                history.readThisSession = true
                history.refresh(files, db)
            }
        }
        // look at these files again next time when something was still busy with earlier ones
        return !analysing && !shareBusy
    }

    // ---------- Navigation ----------

    fun open(screen: Screen) {
        CrashReports.note("Open $screen")
        _ui.update { it.copy(stack = it.stack + screen) }
    }

    /** What the app is doing now, for crash reports. */
    fun crashContext(): String {
        val u = _ui.value
        val d = u.duel
        val duel = d.state?.let { s ->
            " · duel: ${d.names.joinToString(" vs ")}, turn ${s.turn}, ${s.phase}, LP ${s.players.joinToString("/") { it.lp.toString() }}" +
                (s.decision?.let { " · waiting for player ${it.player + 1} (${it.type})" } ?: "")
        } ?: if (d.active) " · duel starting" else ""
        return "Screen: ${u.screen}$duel"
    }

    /** Returns false when already on the main menu. */
    fun back(): Boolean {
        CrashReports.note("Back from ${_ui.value.screen}")
        if (_ui.value.stack.size <= 1) return false
        _ui.update { it.copy(stack = it.stack.dropLast(1)) }
        return true
    }

    private fun replaceTop(screen: Screen) = _ui.update { it.copy(stack = it.stack.dropLast(1) + screen) }

    // ---------- Card database ----------

    private suspend fun openCardDatabase() {
        val loaded = try {
            db.loadLocal()
        } catch (e: Exception) {
            false
        }
        if (loaded) {
            publishDb()
            refreshCardDatabaseIfChanged()
        } else {
            downloadCardDatabase()
        }
    }

    private fun publishDb() = _ui.update {
        it.copy(
            dbStatus = DbStatus.READY, dbError = null, cardCount = db.cards.size,
            archetypes = db.archetypes, dbRevision = it.dbRevision + 1,
        )
    }

    /** Checks at most once a day whether YGOPRODeck has a newer card list. */
    private suspend fun refreshCardDatabaseIfChanged(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - settings.cardDbCheckedAt < 24 * 3600_000L) return
        try {
            val remote = db.remoteVersion()
            settings.cardDbCheckedAt = now
            if (remote != settings.cardDbVersion) downloadCardDatabase(remote)
            else if (force) showMessage("The card database is up to date")
        } catch (e: Exception) {
            if (force) showMessage("Couldn't reach YGOPRODeck: ${e.message}")
        }
    }

    fun updateCardDatabase() {
        if (_ui.value.dbStatus == DbStatus.DOWNLOADING) return
        keepAwake("Checking the card database") { refreshCardDatabaseIfChanged(force = true) }
    }

    fun redownloadCardDatabase() {
        if (_ui.value.dbStatus == DbStatus.DOWNLOADING) return
        keepAwake("Downloading the card database") { downloadCardDatabase() }
    }

    fun retryCardDatabase() {
        keepAwake("Downloading the card database") { openCardDatabase() }
    }

    private suspend fun downloadCardDatabase(knownVersion: String? = null) {
        val hadCards = db.cards.isNotEmpty()
        _ui.update { it.copy(dbStatus = DbStatus.DOWNLOADING, dbProgress = 0f, dbError = null) }
        try {
            val version = knownVersion ?: runCatching { db.remoteVersion() }.getOrDefault("")
            db.download { p -> _ui.update { it.copy(dbProgress = p) } }
            settings.cardDbVersion = version
            settings.cardDbCheckedAt = System.currentTimeMillis()
            settings.cardDbDownloadedAt = System.currentTimeMillis()
            publishDb()
            if (hadCards) showMessage("Card database updated: ${db.cards.size} cards")
        } catch (e: Exception) {
            if (hadCards) {
                publishDb()
                showMessage("Card database update failed: ${e.message}")
            } else {
                _ui.update { it.copy(dbStatus = DbStatus.ERROR, dbError = e.message ?: e.toString()) }
            }
        }
    }

    // ---------- Decks ----------

    fun banlistDates(format: GameFormat) = Banlists.dates(format, settings.customBanlists(format.name))

    fun startSearch(
        archetypes: List<String>,
        excluded: List<String>,
        format: GameFormat,
        span: TimeSpan,
        replaceId: String? = null,
    ) {
        if (_ui.value.searching != null) return
        if (_ui.value.dbStatus != DbStatus.READY && db.cards.isEmpty()) {
            showMessage("Wait for the card database to finish downloading")
            return
        }
        searchJob = keepAwake("Searching tournament decks") {
            _ui.update { it.copy(searching = "Starting…") }
            try {
                val result = search.run(archetypes, excluded, format, span, banlistDates(format)) { p ->
                    _ui.update { it.copy(searching = p) }
                }
                val list = listOf(result) + _ui.value.decks.filter { it.id != replaceId }
                store.save(list)
                _ui.update { it.copy(decks = list) }
                if (replaceId != null) replaceTop(Screen.DeckDetail(result.id))
                else _ui.update { it.copy(stack = listOf(Screen.Menu, Screen.Decks, Screen.DeckDetail(result.id))) }
            } catch (e: DeckSearch.NoDecksException) {
                showMessage(e.message ?: "No decks found")
            } catch (e: ApiException) {
                showMessage("YGOPRODeck answered with an error (HTTP ${e.code}). Try again later.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage("Search failed: ${e.message ?: e.toString()}")
            } finally {
                _ui.update { it.copy(searching = null) }
            }
        }
    }

    fun cancelSearch() {
        searchJob?.cancel()
        _ui.update { it.copy(searching = null) }
    }

    fun deleteDeck(id: String) {
        val list = _ui.value.decks.filter { it.id != id }
        store.save(list)
        _ui.update { s -> s.copy(decks = list, stack = s.stack.filter { it != Screen.DeckDetail(id) }) }
    }

    // ---------- My decks ----------

    /** Creates an empty deck and opens it in the editor. */
    fun createDeck(name: String, format: GameFormat = GameFormat.TCG) {
        val now = System.currentTimeMillis()
        val deck = SavedDeck(
            id = java.util.UUID.randomUUID().toString(),
            name = name.trim().ifEmpty { "New deck" },
            format = format, main = emptyList(), extra = emptyList(), side = emptyList(),
            createdAt = now, updatedAt = now,
        )
        saveMyDecks(listOf(deck) + _ui.value.myDecks)
        open(Screen.DeckEditor(deck.id))
    }

    /** Copies a tournament deck from a search result into My decks. Returns the new deck's name. */
    fun importDeck(source: com.ygosandbox.app.model.SourceDeck, format: GameFormat): String {
        val now = System.currentTimeMillis()
        fun canon(ids: List<Long>) = ids.map { db.find(it)?.id ?: it }
        val base = source.name.ifBlank { "Imported deck" }
        val taken = _ui.value.myDecks.map { it.name }.toSet()
        val name = if (base !in taken) base else (2..999).map { "$base ($it)" }.first { it !in taken }
        val deck = SavedDeck(
            id = java.util.UUID.randomUUID().toString(), name = name, format = format,
            main = canon(source.main), extra = canon(source.extra), side = canon(source.side),
            createdAt = now, updatedAt = now,
        )
        saveMyDecks(listOf(deck) + _ui.value.myDecks)
        return name
    }

    fun renameDeck(id: String, name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        changeDeck(id) { it.copy(name = clean) }
    }

    /** Sets a card's roles for the Analysis feature; null goes back to the automatic guess. */
    fun setRoles(deckId: String, cardId: Long, roles: Set<com.ygosandbox.app.model.Role>?) = changeDeck(deckId) { d ->
        d.copy(roles = if (roles == null) d.roles - cardId else d.roles + (cardId to roles))
    }

    fun setDeckFormat(id: String, format: GameFormat) = changeDeck(id) { it.copy(format = format) }

    fun deleteMyDeck(id: String) {
        saveMyDecks(_ui.value.myDecks.filter { it.id != id })
        _ui.update { s -> s.copy(stack = s.stack.filter { it != Screen.DeckEditor(id) }) }
    }

    /**
     * Adds one copy of a card. Extra Deck monsters go to the Extra Deck unless [toSide].
     * Returns a message when the card can't be added.
     */
    fun addCard(deckId: String, cardId: Long, toSide: Boolean): String? {
        val deck = _ui.value.myDecks.firstOrNull { it.id == deckId } ?: return null
        val card = db.find(cardId) ?: return "Card not found"
        val id = card.id
        if (deck.copiesOf(id) >= 3) return "You already have 3 copies of ${card.name}"
        val part = when {
            toSide -> DeckPart.SIDE
            card.isExtraDeck -> DeckPart.EXTRA
            else -> DeckPart.MAIN
        }
        val list = deck.part(part)
        if (list.size >= part.max) return "The ${part.label} is full (${part.max} cards)"
        changeDeck(deckId) { it.withPart(part, list + id) }
        return null
    }

    fun removeCard(deckId: String, cardId: Long, part: DeckPart) = changeDeck(deckId) { d ->
        val list = d.part(part).toMutableList()
        val i = list.lastIndexOf(cardId)
        if (i >= 0) list.removeAt(i)
        d.withPart(part, list)
    }

    /** Moves one copy between the Main/Extra Deck and the Side Deck. */
    fun moveCard(deckId: String, cardId: Long, from: DeckPart): String? {
        val deck = _ui.value.myDecks.firstOrNull { it.id == deckId } ?: return null
        val card = db.find(cardId)
        val to = if (from != DeckPart.SIDE) DeckPart.SIDE else if (card?.isExtraDeck == true) DeckPart.EXTRA else DeckPart.MAIN
        if (deck.part(to).size >= to.max) return "The ${to.label} is full (${to.max} cards)"
        val src = deck.part(from).toMutableList()
        val i = src.lastIndexOf(cardId)
        if (i < 0) return null
        src.removeAt(i)
        changeDeck(deckId) { it.withPart(from, src).withPart(to, it.part(to) + cardId) }
        return null
    }

    private fun changeDeck(id: String, change: (SavedDeck) -> SavedDeck) {
        val list = _ui.value.myDecks
        val old = list.firstOrNull { it.id == id } ?: return
        val updated = change(old).copy(updatedAt = System.currentTimeMillis())
        saveMyDecks(listOf(updated) + list.filter { it.id != id })
    }

    private fun saveMyDecks(list: List<SavedDeck>) {
        _ui.update { it.copy(myDecks = list) }
        try {
            myStore.save(list)
        } catch (e: Exception) {
            showMessage("Couldn't save your decks: ${e.message}")
        }
    }

    // ---------- Banlists ----------

    fun addBanlistDate(format: GameFormat, date: String): Boolean {
        val ok = runCatching { java.time.LocalDate.parse(date.trim()) }.isSuccess
        if (!ok) {
            showMessage("Write the date as YYYY-MM-DD, e.g. 2026-10-19")
            return false
        }
        settings.setCustomBanlists(format.name, settings.customBanlists(format.name) + date.trim())
        _ui.update { it.copy(dbRevision = it.dbRevision + 1) }
        return true
    }

    fun removeBanlistDate(format: GameFormat, date: String) {
        settings.setCustomBanlists(format.name, settings.customBanlists(format.name) - date)
        _ui.update { it.copy(dbRevision = it.dbRevision + 1) }
    }

    // ---------- Updates ----------

    fun checkForUpdates(manual: Boolean) {
        viewModelScope.launch {
            try {
                val info = Updater.check()
                _ui.update { it.copy(update = info) }
                if (manual && info == null) showMessage("You have the latest version (${Updater.currentVersion})")
            } catch (e: ApiException) {
                if (manual) showMessage(
                    when (e.code) {
                        404 -> "No release found on GitHub."
                        403, 429 -> "GitHub is limiting update checks from this network; try again in an hour."
                        else -> "Couldn't check for updates (HTTP ${e.code})"
                    },
                )
            } catch (e: Exception) {
                if (manual) showMessage("Couldn't check for updates: ${e.message}")
            }
        }
    }

    /** Set by MainActivity (onScreen): whether the app is on screen. */
    private var visible = true
    private var pendingInstall: java.io.File? = null

    fun onScreen(visible: Boolean) {
        this.visible = visible
        if (visible) pendingInstall?.let { apk ->
            pendingInstall = null
            Updater.install(apk)
        }
    }

    fun installUpdate() {
        val info = _ui.value.update ?: return
        if (_ui.value.updateProgress != null) return
        if (!Updater.canInstall()) {
            showMessage("Allow YGO Sandbox to install updates, then tap Update again")
            Updater.openInstallPermissionSettings()
            return
        }
        keepAwake("Downloading the update") {
            _ui.update { it.copy(updateProgress = 0f) }
            try {
                val apk = Updater.download(info) { p ->
                    _ui.update { it.copy(updateProgress = p) }
                    com.ygosandbox.app.work.BackgroundWork.update("app:Downloading the update", "${(p * 100).toInt()}%", p)
                }
                // Android only opens the installer while the app is on screen: with the phone
                // locked, it waits for the app to come back (see onScreen).
                if (visible) Updater.install(apk) else pendingInstall = apk
            } catch (e: Exception) {
                showMessage("Update failed: ${e.message}")
            } finally {
                _ui.update { it.copy(updateProgress = null) }
            }
        }
    }

    fun setDeckGrid(grid: Boolean) {
        settings.deckGrid = grid
        _ui.update { it.copy(deckGrid = grid) }
    }

    // ---------- Play engine ----------

    private var engine: YgoEngine? = null
    private val engineLock = Mutex()

    /**
     * Like viewModelScope.launch, but held by the background-work service while it runs, so a
     * long search or analysis carries on when the app is in the background (with a notification
     * and a Stop button).
     */
    private fun keepAwake(title: String, block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit): Job {
        val key = "app:$title"
        val job = viewModelScope.launch(block = block)
        com.ygosandbox.app.work.BackgroundWork.start(key, title) { job.cancel() }
        job.invokeOnCompletion { com.ygosandbox.app.work.BackgroundWork.finish(key) }
        return job
    }

    /** Opens the engine once; the first time it copies the card scripts into app storage. */
    suspend fun engine(): YgoEngine = engineLock.withLock {
        engine ?: run {
            _ui.update { it.copy(play = it.play.copy(preparing = true)) }
            try {
                com.ygosandbox.app.platform.AppPlatform.current.openEngine().also { engine = it }
            } finally {
                _ui.update { it.copy(play = it.play.copy(preparing = false)) }
            }
        }
    }

    fun playDeckChoices(): List<DeckChoice> = deckChoices(_ui.value.myDecks, _ui.value.decks)

    fun deckChoice(key: String?): DeckChoice? = key?.let { k -> playDeckChoices().firstOrNull { it.key == k } }

    // ---------- Reference end boards ----------

    val references = com.ygosandbox.app.data.ReferenceStore()

    private val videoCombos = com.ygosandbox.app.combos.ComboStore()

    /** The engine's learned move policy, shared by all decks (see PolicyStore). */
    val policies = com.ygosandbox.app.data.PolicyStore()

    /**
     * The combo pieces the engine's search starts from for a deck: its reference boards' pieces
     * plus those of verified video lines the deck can play (Combos tab).
     */
    fun pieceLibrary(choice: DeckChoice?): String? {
        choice ?: return null
        val video = runCatching {
            com.ygosandbox.app.combos.VideoPieces.libraryFor(videoCombos, (choice.main + choice.extra).toSet()) { id -> db.find(id)?.id ?: id }
        }.getOrNull()
        // and pieces of verified YGO Omega replay lines (any deck's) this deck can play
        val replays = runCatching {
            com.ygosandbox.app.combos.ReplayKnowledge.libraryFor(
                com.ygosandbox.app.combos.ReplayLearning.database(), (choice.main + choice.extra).toSet()) { id -> db.find(id)?.id ?: id }
        }.getOrNull()
        return com.ygosandbox.app.combos.VideoPieces.merge(com.ygosandbox.app.combos.VideoPieces.merge(referenceFor(choice)?.libraryJson, video), replays)
    }

    @Volatile private var cardNames: Pair<Int, com.ygosandbox.app.combos.CardNames>? = null
    private fun names(): com.ygosandbox.app.combos.CardNames =
        cardNames?.takeIf { it.first == db.cards.size }?.second
            ?: com.ygosandbox.app.combos.CardNames(db).also { cardNames = db.cards.size to it }

    /** Choices players make in the analysed replays that the engine doesn't understand yet, for this deck. */
    fun imitations(choice: DeckChoice?): List<com.ygoengine.Imitation> = runCatching {
        choice ?: return emptyList()
        com.ygosandbox.app.combos.ReplayKnowledge.imitationsFor(
            com.ygosandbox.app.combos.ReplayLearning.database(), (choice.main + choice.extra).toSet()) { id -> db.find(id)?.id ?: id }
    }.getOrDefault(emptyList())

    /** What the replay analysis knows about a deck's archetype, for the other bot in a duel (null if nothing). */
    fun deckKnowledge(choice: DeckChoice?): com.ygoengine.DeckKnowledge? = runCatching {
        choice ?: return null
        val cn = names()
        val arche = com.ygosandbox.app.combos.ReplayKnowledge.archetypeOf(choice.main + choice.extra, cn)
        val replays = if (arche.isBlank()) null
        else com.ygosandbox.app.combos.ReplayKnowledge.of(com.ygosandbox.app.combos.ReplayLearning.database(), arche, cn)?.forEngine()
        replays
    }.getOrNull()

    fun referenceFor(choice: DeckChoice?): com.ygoengine.ReferenceResult? =
        choice?.let { references.load(references.signature(it.main, it.extra)) }

    /** A passcode's card name from the downloaded card database (null if unknown). */
    private fun cardName(id: Long): String? = db.find(id)?.name

    // ---------- Duel simulator ----------

    private var liveDuel: LiveDuel? = null
    private var duelJob: Job? = null
    private var humanChoice: CompletableDeferred<Int>? = null
    private val stepRequests = MutableStateFlow(0)

    fun updateDuelSetup(change: (DuelSetup) -> DuelSetup) =
        _ui.update { it.copy(duel = it.duel.copy(setup = change(it.duel.setup), error = null)) }

    private fun updateDuel(change: (DuelUi) -> DuelUi) = _ui.update { it.copy(duel = change(it.duel)) }

    fun startDuel() {
        val setup = _ui.value.duel.setup
        val d1 = deckChoice(setup.deck1)
        val d2 = deckChoice(setup.deck2)
        if (d1 == null || d2 == null) {
            updateDuel { it.copy(error = "Pick both decks") }
            return
        }
        stopDuel()
        // The engine's player 0 always goes first; deck 1 (bottom of the board) may be either.
        val deck1First = when (setup.first) {
            FirstPlayer.ME -> true
            FirstPlayer.THEM -> false
            FirstPlayer.RANDOM -> kotlin.random.Random.nextBoolean()
        }
        val bottom = if (deck1First) 0 else 1
        val humanMode = setup.mode == DuelMode.HUMAN_VS_BOT
        val name1 = if (humanMode) "You" else "Bot 1 (${d1.name})"
        val name2 = if (humanMode) "Bot" else "Bot 2 (${d2.name})"
        val names = if (deck1First) listOf(name1, name2) else listOf(name2, name1)
        val levels = if (deck1First) listOf(setup.level1, setup.level2) else listOf(setup.level2, setup.level1)
        updateDuel {
            it.copy(
                active = true, starting = true, state = null, bottom = bottom,
                human = if (humanMode) bottom else -1, names = names, levels = levels,
                log = listOf(LogEntry(0, "${names[0]} goes first.")), moves = emptyList(), paused = false, thinking = false, error = null,
                replaySetup = null, replayAnswers = emptyList(), rawLog = emptyList(),
            )
        }
        CrashReports.note(
            "Duel start: ${names.joinToString(" vs ")} · ${setup.mode} · levels ${levels.joinToString("/")} · " +
                "decks ${d1.name} (${d1.main.size}+${d1.extra.size}) and ${d2.name} (${d2.main.size}+${d2.extra.size})"
        )
        duelJob = viewModelScope.launch {
            try {
                // Each bot uses its deck's combo pieces when that deck has reference boards.
                val lib1 = pieceLibrary(d1)
                val lib2 = pieceLibrary(d2)
                val duel = engine().newDuel(
                    if (deck1First) d1.toEngine(::cardName) else d2.toEngine(::cardName),
                    if (deck1First) d2.toEngine(::cardName) else d1.toEngine(::cardName),
                    libraries = if (deck1First) listOf(lib1, lib2) else listOf(lib2, lib1),
                    // The engine asks the person for their own zone choices.
                    human = if (humanMode) bottom else -1,
                    policy = policies.load(),
                    // what past games say about each deck (where it is stopped, how many plays it has)
                    knowledge = if (deck1First) listOf(deckKnowledge(d1), deckKnowledge(d2)) else listOf(deckKnowledge(d2), deckKnowledge(d1)),
                    // replay choices the engine doesn't understand yet, followed by each bot
                    imitate = if (deck1First) listOf(imitations(d1), imitations(d2)) else listOf(imitations(d2), imitations(d1)),
                    // a deck that learned on this computer plays with what it learned
                    learned = if (deck1First) listOf(learnedDir(d1), learnedDir(d2)) else listOf(learnedDir(d2), learnedDir(d1)),
                )
                liveDuel = duel
                publishDuelState(duel)
                updateDuel { it.copy(starting = false) }
                playDuel(duel)
                queueDuelForLearning()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                CrashReports.note("Duel stopped by an error: $e")
                CrashReports.record(e, Thread.currentThread().name, fatal = false)
                updateDuel { it.copy(starting = false, error = "The duel stopped: ${e.message ?: e.toString()}") }
            }
        }
    }

    private suspend fun publishDuelState(duel: LiveDuel) {
        val s = duel.state()
        CrashReports.note("Duel: turn ${s.turn}, ${s.phase}, LP ${s.players.joinToString("/") { it.lp.toString() }}" +
            (s.log.lastOrNull()?.let { " · $it" } ?: ""))
        updateDuel { d ->
            val lines = s.log.mapIndexed { i, line ->
                LogEntry(s.logPlayers.getOrElse(i) { -1 }, line.replace("[P0]", d.names[0]).replace("[P1]", d.names[1]))
            }
            d.copy(
                state = s,
                log = (d.log + lines).takeLast(600),
                replaySetup = d.replaySetup ?: s.record?.setup,
                replayAnswers = if (s.record == null) d.replayAnswers else d.replayAnswers + s.record!!.responses,
                rawLog = d.rawLog + s.log,
                moves = s.moves,
                activations = s.activations,
                picks = s.picks,
                attacks = s.attacks,
                moveBatch = if (s.moves.isEmpty() && s.activations.isEmpty() && s.picks.isEmpty() && s.attacks.isEmpty()) d.moveBatch else d.moveBatch + 1,
            )
        }
    }

    /** When the board's current animations end (clock millis); set by the duel screen. */
    @Volatile var duelAnimationsUntil = 0L

    /** Waits until the board has shown the last update's moves and activations (at most a few seconds). */
    private suspend fun awaitDuelAnimations() {
        delay(60) // let the screen pick up the new state and plan its animations
        val limit = System.currentTimeMillis() + 6000
        while (System.currentTimeMillis() < minOf(duelAnimationsUntil, limit)) delay(40)
    }

    private suspend fun playDuel(duel: LiveDuel) {
        while (true) {
            val d = _ui.value.duel
            val state = d.state ?: return
            val decision = state.decision ?: break
            if (state.ended) break
            if (decision.player == d.human) {
                val choice = CompletableDeferred<Int>()
                humanChoice = choice
                val index = choice.await()
                humanChoice = null
                CrashReports.note("Duel: you choose \"${decision.options.getOrNull(index)?.label ?: index}\" (${decision.type})")
                if (!duel.respond(index)) showMessage("That choice isn't allowed right now")
            } else {
                // Bot: wait while paused (a Step request lets one move through), then the delay.
                val steps = stepRequests.value
                if (_ui.value.duel.paused) {
                    kotlinx.coroutines.flow.combine(_ui, stepRequests) { u, s -> !u.duel.paused || s != steps }.first { it }
                }
                if (!_ui.value.duel.paused) {
                    // Let activations and moving cards finish before the next bot move.
                    awaitDuelAnimations()
                    delay(_ui.value.duel.setup.delayMs)
                }
                updateDuel { it.copy(thinking = true) }
                CrashReports.note("Duel: bot ${decision.player + 1} decides (${decision.type}: ${decision.prompt.take(120)}, ${decision.options.size} options)")
                try {
                    val move = duel.botMove(_ui.value.duel.levels[decision.player])
                    CrashReports.note("Duel: bot ${decision.player + 1} chose \"$move\"")
                } finally {
                    updateDuel { it.copy(thinking = false) }
                }
            }
            publishDuelState(duel)
        }
    }

    /**
     * A finished duel the person played against the bot, kept for the engine's nightly learning
     * (Windows, when sharing is on): written to the learning folder at once, then judged and sent
     * in the background (LearningShare.sendDuels); one not sent yet goes with the next.
     */
    private fun queueDuelForLearning() {
        val d = _ui.value.duel
        val share = com.ygosandbox.app.history.LearningShare
        val setup = d.replaySetup ?: return
        if (!canLearn || d.human !in 0..1 || d.state?.ended != true || !share.enabled || !share.shareDuels) return
        viewModelScope.launch {
            runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val dir = java.io.File(duelsRoot, "pending").apply { mkdirs() }
                    val o = org.json.JSONObject().put("setup", org.json.JSONObject(setup))
                        .put("responses", org.json.JSONArray(d.replayAnswers)).put("human", d.human)
                    java.io.File(dir, "duel-${System.currentTimeMillis()}.json").writeText(o.toString())
                }
            }
            sendDuels()
        }
    }

    private val duelsRoot get() = java.io.File(AppPlatform.current.filesDir, "duels")

    private suspend fun sendDuels() = learnShareLock.withLock {
        runCatching { com.ygosandbox.app.history.LearningShare.sendDuels(duelsRoot, ::engine) }
    }

    /**
     * Saves the duel so far as a replay file (the decks, the shuffle, every answer, and the log)
     * and hands it to the person to send or keep. The engine rebuilds it with
     * `ygoe-cli simreplay <file>`.
     */
    fun saveDuelReplay() {
        val d = _ui.value.duel
        val setup = d.replaySetup ?: run {
            showMessage("This engine can't save replays yet: update the engine (Settings) and start a new duel")
            return
        }
        viewModelScope.launch {
            val result = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val s = d.state
                    val o = org.json.JSONObject()
                        .put("format", "ygo-sandbox-replay").put("version", 1)
                        .put("saved", java.time.OffsetDateTime.now().toString())
                        .put("app", AppPlatform.current.versionName)
                        .put("engine", runCatching { com.ygoengine.YgoEngine.nativeVersion()?.first }.getOrNull() ?: "")
                        .put("mode", d.setup.mode.name)
                        .put("names", org.json.JSONArray(d.names))
                        .put("levels", org.json.JSONArray(d.levels.map { it.name }))
                        .put("human", d.human).put("bottom", d.bottom)
                        .put("turn", s?.turn ?: 0).put("phase", s?.phase ?: "")
                        .put("lp", org.json.JSONArray(s?.players?.map { it.lp } ?: emptyList<Int>()))
                        .put("winner", s?.winner ?: -1)
                        .put("setup", org.json.JSONObject(setup))
                        .put("responses", org.json.JSONArray(d.replayAnswers))
                        .put("log", org.json.JSONArray(d.rawLog.map { it.replace("[P0]", d.names[0]).replace("[P1]", d.names[1]) }))
                    val stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmm"))
                    val dir = java.io.File(AppPlatform.current.cacheDir, "shared").apply { mkdirs() }
                    java.io.File(dir, "ygo-duel-$stamp.json").apply { writeText(o.toString(1)) }
                }
            }.mapCatching { file -> AppPlatform.current.shareFile(file, "application/json", "Duel replay") }
            result.onSuccess { msg -> msg?.let(::showMessage) }
                .onFailure { showMessage("Couldn't save the replay: ${it.message ?: it}") }
        }
    }

    /** Saves a deck as a .ydk file and hands it to the person (share sheet / save dialog), for YGO Omega. */
    fun exportDeckYdk(deck: com.ygosandbox.app.model.SavedDeck) {
        viewModelScope.launch {
            runCatching {
                val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val dir = java.io.File(AppPlatform.current.cacheDir, "shared").apply { mkdirs() }
                    val name = deck.name.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim().ifBlank { "deck" }
                    java.io.File(dir, "$name.ydk").apply {
                        writeText(com.ygosandbox.app.combos.OmegaDecks.writeYdk(deck.main, deck.extra, deck.side))
                    }
                }
                AppPlatform.current.shareFile(file, "text/plain", "Deck for YGO Omega")
            }.onSuccess { msg -> msg?.let(::showMessage) }
                .onFailure { showMessage("Couldn't save the deck: ${it.message ?: it}") }
        }
    }

    /** The person's answer to the current decision (option index). */
    fun chooseDuelOption(index: Int) {
        humanChoice?.complete(index)
    }

    fun pauseDuel(paused: Boolean) = updateDuel { it.copy(paused = paused) }

    /** While paused: let the bot make one move. */
    fun stepDuel() {
        stepRequests.value += 1
    }

    /** Makes a thinking bot decide now. */
    fun hurryBot() {
        liveDuel?.hurryBot()
    }

    /** Ends the current duel and goes back to the setup. */
    fun stopDuel() {
        if (liveDuel != null || duelJob != null) CrashReports.note("Duel ended by the player")
        duelJob?.cancel()
        duelJob = null
        humanChoice?.cancel()
        humanChoice = null
        val d = liveDuel
        liveDuel = null
        if (d != null) viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) { d.close() }
        updateDuel { it.copy(active = false, starting = false, thinking = false, state = null) }
    }

    override fun onCleared() {
        duelJob?.cancel()
        liveDuel?.close()
        liveDuel = null
        engine?.close()
        engine = null
    }

    fun showMessage(text: String) = _ui.update { it.copy(message = text) }

    // ---------- Engine training on this computer (Windows) ----------

    private fun updateLearn(change: (com.ygosandbox.app.play.LearnUi) -> com.ygosandbox.app.play.LearnUi) =
        _ui.update { it.copy(learn = change(it.learn)) }

    private var learnJob: Job? = null
    private var learnEngine: com.ygoengine.YgoEngine? = null

    /** Training runs on the Windows app (a phone would get hot and drain its battery). */
    val canLearn: Boolean get() = AppPlatform.current.name == "Windows"

    private val learnRoot get() = java.io.File(AppPlatform.current.filesDir, "learn")

    /** Where a session's files live on this computer: a deck's learning, or the format's games / combo lines. */
    fun learnFolder(key: String): java.io.File = java.io.File(learnRoot, key.replace(Regex("[^A-Za-z0-9._-]"), "_"))

    /** The folder a duel's bot reads the deck's learning from, when it has learned something. */
    private fun learnedDir(choice: DeckChoice): java.io.File? =
        learnFolder(choice.key).takeIf { com.ygoengine.LearnStatus.read(it).learned }

    fun refreshLearnStatuses() {
        // work of earlier sessions not sent yet (no token then, offline, or the app closed mid-session)
        if (_ui.value.learn.running == null) viewModelScope.launch { shareAll() }
        viewModelScope.launch {
            val nights = runCatching {
                com.ygosandbox.app.history.LearningShare.nightRuns(java.io.File(learnRoot, "night-reports.json"))
            }.getOrDefault(emptyList())
            updateLearn { it.copy(nights = nights) }
        }
        viewModelScope.launch {
            val l = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val map = playDeckChoices().associate { it.key to com.ygoengine.LearnStatus.read(learnFolder(it.key)) }
                    .filterValues { it.games > 0 || it.learned }
                fun counter(key: String, field: String) = runCatching {
                    org.json.JSONObject(java.io.File(learnFolder(key), "status.json").readText()).optLong(field)
                }.getOrDefault(0L)
                val pairs = runCatching {
                    java.io.File(learnFolder(com.ygosandbox.app.play.LearnUi.ARENA_KEY), "arena_pairs.jsonl").useLines { it.count().toLong() }
                }.getOrDefault(0L)
                Triple(map, counter(com.ygosandbox.app.play.LearnUi.FORMAT_KEY, "games") to pairs,
                    counter(com.ygosandbox.app.play.LearnUi.DEEPEN_KEY, "hands") to counter(com.ygosandbox.app.play.LearnUi.DEEPEN_KEY, "pieces"))
            }
            updateLearn {
                it.copy(statuses = l.first, formatGames = l.second.first, arenaPairs = l.second.second, deepenHands = l.third.first,
                    deepenPieces = l.third.second)
            }
        }
    }

    fun setTrainMode(m: com.ygosandbox.app.play.TrainMode) = updateLearn { it.copy(mode = m, error = null) }
    fun setLearnDeck(key: String?) = updateLearn { it.copy(deckKey = key, opponents = it.opponents - setOfNotNull(key), error = null) }
    fun toggleLearnOpponent(key: String) = updateLearn {
        it.copy(opponents = if (key in it.opponents) it.opponents - key else it.opponents + key)
    }
    fun toggleDeepenDeck(key: String) = updateLearn {
        it.copy(deepenDecks = if (key in it.deepenDecks) it.deepenDecks - key else it.deepenDecks + key)
    }
    fun setTrainDepth(n: Int) = updateLearn { it.copy(depth = n) }
    fun setLearnMinutes(m: Int) = updateLearn { it.copy(minutes = m.coerceIn(10, 24 * 60)) }

    /** Starts the session of the chosen mode. */
    fun startLearning() = startSession(_ui.value.learn, auto = false)

    // ---- training by itself: when the computer is idle or at night, and again after a restart

    private val learnPrefs get() = AppPlatform.current.preferences("learning")

    /** A session's settings as JSON: what it trains, for how long (until [ends]). */
    private fun sessionJson(l: com.ygosandbox.app.play.LearnUi, ends: Long) = org.json.JSONObject()
        .put("mode", l.mode.name).put("deckKey", l.deckKey ?: "").put("opponents", org.json.JSONArray(l.opponents.toList()))
        .put("deepenDecks", org.json.JSONArray(l.deepenDecks.toList())).put("depth", l.depth).put("ends", ends)

    private fun sessionFrom(o: org.json.JSONObject, base: com.ygosandbox.app.play.LearnUi): com.ygosandbox.app.play.LearnUi? {
        val mode = runCatching { com.ygosandbox.app.play.TrainMode.valueOf(o.optString("mode")) }.getOrNull() ?: return null
        fun set(name: String) = o.optJSONArray(name)?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet()
        return base.copy(mode = mode, deckKey = o.optString("deckKey").ifBlank { null }, opponents = set("opponents"),
            deepenDecks = set("deepenDecks"), depth = o.optInt("depth", base.depth))
    }

    /** Trains by itself: [AutoTrain.IDLE] while nobody uses the computer, [AutoTrain.NIGHT] from 1:00 to 7:00. */
    fun setAutoTrain(a: com.ygosandbox.app.play.AutoTrain) {
        val l = _ui.value.learn
        learnPrefs.edit().putString("auto", a.name).putString("auto_session", sessionJson(l, 0).toString()).apply()
        updateLearn { it.copy(auto = a, autoMode = l.mode) }
    }

    /** Seconds since the last keyboard or mouse input on this computer, or null when the system doesn't tell. */
    val idleSeconds: Long? get() = runCatching { AppPlatform.current.idleSeconds() }.getOrNull()

    private fun nightMinutesLeft(): Int? {
        val now = java.time.LocalTime.now()
        if (now.hour < AUTO_NIGHT_START || now.hour >= AUTO_NIGHT_END) return null
        return (AUTO_NIGHT_END * 60 - (now.hour * 60 + now.minute)).coerceAtLeast(1)
    }

    /**
     * The loop behind training by itself (Windows): a session cut off by closing the app (or the
     * computer restarting) continues when the app opens again; with [AutoTrain] on, a session of
     * the chosen mode starts when the computer is idle or the night begins, and stops (its
     * finished games kept and sent) when someone uses the computer again or the night ends.
     */
    private suspend fun autoTraining() {
        if (!canLearn) return
        val auto = runCatching { com.ygosandbox.app.play.AutoTrain.valueOf(learnPrefs.getString("auto", "OFF") ?: "OFF") }
            .getOrDefault(com.ygosandbox.app.play.AutoTrain.OFF)
        val autoSession = runCatching { org.json.JSONObject(learnPrefs.getString("auto_session", "{}") ?: "{}") }.getOrNull()
        updateLearn { it.copy(auto = auto, autoMode = autoSession?.let { o -> sessionFrom(o, it)?.mode }) }
        kotlinx.coroutines.delay(20_000)  // (the decks and the card database load first)
        // a session the app's closing cut off: the time it had left
        runCatching { org.json.JSONObject(learnPrefs.getString("resume", "") ?: "") }.getOrNull()?.let { o ->
            val left = ((o.optLong("ends") - System.currentTimeMillis()) / 60_000L).toInt()
            val l = sessionFrom(o, _ui.value.learn)
            if (l != null && left >= 5 && _ui.value.learn.running == null) {
                CrashReports.note("Training: resuming the ${l.mode.title} session cut off by closing the app ($left min left)")
                startSession(l.copy(minutes = left), auto = false, resumed = true)
            } else {
                learnPrefs.edit().remove("resume").apply()
            }
        }
        while (true) {
            kotlinx.coroutines.delay(30_000)
            val l = _ui.value.learn
            val idle = idleSeconds
            val night = nightMinutesLeft()
            if (l.running == null) {
                val minutes = when (l.auto) {
                    com.ygosandbox.app.play.AutoTrain.OFF -> null
                    com.ygosandbox.app.play.AutoTrain.IDLE -> if (idle != null && idle >= AUTO_IDLE_MINUTES * 60) 24 * 60 else null
                    com.ygosandbox.app.play.AutoTrain.NIGHT -> night?.takeIf { it >= 10 }
                } ?: continue
                val o = runCatching { org.json.JSONObject(learnPrefs.getString("auto_session", "{}") ?: "{}") }.getOrNull() ?: continue
                val session = sessionFrom(o, l) ?: continue
                CrashReports.note("Training by itself (${l.auto}): ${session.mode.title} for $minutes min")
                startSession(session.copy(minutes = minutes), auto = true)
            } else if (l.autoStarted && !l.stopping) {
                val back = l.auto == com.ygosandbox.app.play.AutoTrain.IDLE && idle != null && idle < 20
                val over = l.auto == com.ygosandbox.app.play.AutoTrain.NIGHT && night == null
                if (back || over || l.auto == com.ygosandbox.app.play.AutoTrain.OFF) stopLearning()
            }
        }
    }

    private fun startSession(l: com.ygosandbox.app.play.LearnUi, auto: Boolean, resumed: Boolean = false) {
        if (_ui.value.learn.running != null) return
        // a session started here is resumed after a restart (one by itself follows its own rule)
        if (!auto) learnPrefs.edit().putString("resume", sessionJson(l, System.currentTimeMillis() + l.minutes * 60_000L).toString()).apply()
        updateLearn { it.copy(autoStarted = auto, resumed = resumed) }
        when (l.mode) {
            com.ygosandbox.app.play.TrainMode.DECK -> {
                val deck = deckChoice(l.deckKey) ?: run { updateLearn { it.copy(error = "Pick the deck to learn") }; return }
                val opponents = l.opponents.mapNotNull { deckChoice(it) }
                CrashReports.note("Learning: ${deck.name} for ${l.minutes} min against ${if (opponents.isEmpty()) "the format's decks" else opponents.joinToString { it.name }}")
                runSession(deck.key, l.mode) { engine, dir, onProgress ->
                    val report = engine.learnDeck(
                        deck.toEngine(::cardName), dir, minutes = l.minutes.toDouble(),
                        opponents = opponents.map { it.toEngine(::cardName) }, library = pieceLibrary(deck),
                        books = com.ygosandbox.app.history.LearningShare.openingBooks(java.io.File(learnRoot, "books")),
                        onProgress = onProgress,
                    )
                    updateLearn { it.copy(lastReport = report) }
                }
            }
            com.ygosandbox.app.play.TrainMode.FORMAT -> {
                CrashReports.note("Training: the format's games for ${l.minutes} min at ${l.depth} iterations")
                runSession(com.ygosandbox.app.play.LearnUi.FORMAT_KEY, l.mode) { engine, dir, onProgress ->
                    // the shared pool of combo pieces, so the bots play the lines the nightly bots do
                    val pool = com.ygosandbox.app.history.LearningShare.comboPool(java.io.File(learnRoot, "combo-pool.json"))
                    // and the format decks' opening books: going first, the bots play their settled lines, as the nightly ones
                    val books = com.ygosandbox.app.history.LearningShare.openingBooks(java.io.File(learnRoot, "books"))
                    val r = engine.contributeGames(dir, l.minutes.toDouble(), iterations = l.depth, pool = pool, books = books, onProgress = onProgress)
                    updateLearn { it.copy(lastSession = "Last session: ${r.games} games of the format's decks" + if (r.cancelled) ", stopped early." else ".") }
                }
            }
            com.ygosandbox.app.play.TrainMode.ARENA -> {
                CrashReports.note("Training: testing the nightly run's new bots for ${l.minutes} min")
                runSession(com.ygosandbox.app.play.LearnUi.ARENA_KEY, l.mode) { engine, dir, onProgress ->
                    val share = com.ygosandbox.app.history.LearningShare
                    val c = share.arenaCandidates(java.io.File(learnRoot, "arena-candidates.json"))
                        ?: throw IllegalStateException("The nightly runs have no undecided new bots to test right now (they post them " +
                            "when one needs more games). Try again after the next run, or pick another mode.")
                    val pool = share.comboPool(java.io.File(learnRoot, "combo-pool.json"))
                    val r = engine.testCandidates(
                        dir, l.minutes.toDouble(), c.getJSONArray("parts"),
                        iterations = c.optInt("iterations", 200), turns = c.optInt("turns", 12), pool = pool, onProgress = onProgress,
                    )
                    updateLearn { it.copy(lastSession = "Last session: ${r.pairs} pairs of test games against the current bots" + if (r.cancelled) ", stopped early." else ".") }
                }
            }
            com.ygosandbox.app.play.TrainMode.DEEPEN -> {
                val decks = l.deepenDecks.mapNotNull { deckChoice(it) }
                CrashReports.note("Training: deeper combo lines for ${l.minutes} min of ${if (decks.isEmpty()) "the format's decks" else decks.joinToString { it.name }}")
                runSession(com.ygosandbox.app.play.LearnUi.DEEPEN_KEY, l.mode) { engine, dir, onProgress ->
                    val r = engine.deepenLines(dir, l.minutes.toDouble(), decks = decks.map { it.toEngine(::cardName) }, onProgress = onProgress)
                    updateLearn {
                        it.copy(lastSession = "Last session: ${r.hands} opening hands searched, ${r.pieces} combo pieces found" +
                            if (r.cancelled) ", stopped early." else ".")
                    }
                }
            }
        }
    }

    /**
     * A training session on an engine of its own (duels and the rest of the app keep theirs).
     * Every 15 minutes, and when it ends, what it saved is sent to the engine's nightly learning.
     */
    private fun runSession(
        key: String,
        mode: com.ygosandbox.app.play.TrainMode,
        work: suspend (com.ygoengine.YgoEngine, java.io.File, (com.ygoengine.Progress) -> Unit) -> Unit,
    ) {
        updateLearn {
            it.copy(running = key, runningMode = mode, stopping = false, progress = null, error = null, lastReport = null,
                lastSession = null, startedAt = System.currentTimeMillis())
        }
        learnJob = viewModelScope.launch {
            var engine: com.ygoengine.YgoEngine? = null
            val dir = learnFolder(key).apply { mkdirs() }
            val ticker = launch {
                while (true) {
                    kotlinx.coroutines.delay(15 * 60_000L)
                    shareFolder(dir, final = false)
                }
            }
            try {
                engine = AppPlatform.current.openEngine()
                learnEngine = engine
                work(engine, dir) { p -> updateLearn { it.copy(progress = p) } }
                learnPrefs.edit().remove("resume").apply()  // (ended: nothing to resume)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                CrashReports.note("Training stopped by an error: $e")
                learnPrefs.edit().remove("resume").apply()
                updateLearn { it.copy(error = e.message ?: e.toString()) }
            } finally {
                ticker.cancel()
                learnEngine = null
                engine?.close()
                updateLearn { it.copy(running = null, runningMode = null, stopping = false, progress = null, autoStarted = false) }
                refreshLearnStatuses()  // (sends what is left)
            }
        }
    }

    private val learnShareLock = kotlinx.coroutines.sync.Mutex()

    /**
     * Sends a session folder's saved work not sent yet to the engine's nightly learning: games
     * (positions and policy examples) and combo-line batches. While its session runs ([final]
     * false), the game written last waits for the next time. One upload at a time.
     */
    private suspend fun shareFolder(dir: java.io.File, final: Boolean) = learnShareLock.withLock {
        val share = com.ygosandbox.app.history.LearningShare
        runCatching {
            val games = if (java.io.File(dir, "positions.jsonl").isFile) share.sendLocal(dir, skipLatest = !final) else 0
            val lines = if (java.io.File(dir, "newpieces").isDirectory) share.sendLines(dir) else 0
            // the test games' results ("Test new bots"), for the next nightly arena
            val pairs = if (java.io.File(dir, "arena_pairs.jsonl").isFile) share.sendArena(dir) else 0
            // games that ran too long or got stuck: as replays, for the engine's fixes
            runCatching { share.sendSlow(dir) }
            Triple(games, lines, pairs)
        }.onSuccess { (g, n, p) ->
            if (g + n + p > 0) updateLearn { it.copy(shared = it.shared + g, sharedLines = it.sharedLines + n, sharedPairs = it.sharedPairs + p, shareError = null) }
        }
            .onFailure { e -> updateLearn { it.copy(shareError = "Couldn't send to the engine's learning: ${e.message ?: e}") } }
    }

    private suspend fun shareAll() {
        if (!com.ygosandbox.app.history.LearningShare.enabled) return
        val dirs = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { learnRoot.listFiles { f -> f.isDirectory }?.toList().orEmpty() }
        dirs.forEach { shareFolder(it, final = true) }
        if (canLearn) sendDuels()
    }

    /** Stops after the game (or batch of hands) being played; what was finished is kept and sent. */
    fun stopLearning() {
        learnPrefs.edit().remove("resume").apply()
        updateLearn { it.copy(stopping = true) }
        learnEngine?.cancel()
    }

    /** Forgets what a deck learned on this computer (its bots go back to the format's learning). */
    fun forgetLearning(key: String) {
        if (_ui.value.learn.running == key) return
        viewModelScope.launch {
            // what wasn't sent yet goes first, then the folder
            shareFolder(learnFolder(key), final = true)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { learnFolder(key).deleteRecursively() }
            refreshLearnStatuses()
        }
    }
    // ---------- Imported replays: watched and reviewed ----------

    private fun updateImport(change: (com.ygosandbox.app.play.ReplayImportUi) -> com.ygosandbox.app.play.ReplayImportUi) =
        _ui.update { it.copy(replayImport = change(it.replayImport)) }

    private var replayJob: Job? = null
    private var reviewJob: Job? = null

    /** Picks a replay file (the simulator's .json or a YGO Omega replay) and opens it. */
    fun importReplay() {
        viewModelScope.launch {
            val files = AppPlatform.current.pickFiles("A replay", extensions = listOf("json", "bytes"))
            val (name, bytes) = files.firstOrNull() ?: return@launch
            openReplayFile(name, bytes)
        }
    }

    fun openReplayFile(name: String, bytes: ByteArray) {
        reviewJob?.cancel()
        replayJob?.cancel()
        updateImport { com.ygosandbox.app.play.ReplayImportUi(loading = "Reading $name…", reviewPlayers = it.reviewPlayers) }
        replayJob = viewModelScope.launch {
            runCatching {
                val text = runCatching { String(bytes, Charsets.UTF_8).trim() }.getOrDefault("")
                if (text.startsWith("{")) {
                    // the simulator's own saved duel
                    val o = org.json.JSONObject(text)
                    if (!o.has("setup") || !o.has("responses")) error("This .json isn't a YGO Sandbox duel replay.")
                    val names = o.optJSONArray("names")?.let { a -> (0 until a.length()).map { a.getString(it) } }?.takeIf { it.size == 2 }
                        ?: listOf("Player 1", "Player 2")
                    val replay = org.json.JSONObject().put("setup", o.getJSONObject("setup")).put("responses", o.getJSONArray("responses")).toString()
                    updateImport {
                        it.copy(replay = replay, title = name.substringBeforeLast('.'), source = "YGO Sandbox duel", names = names,
                            viewer = -1, steps = o.getJSONArray("responses").length(), loading = null)
                    }
                } else {
                    // a YGO Omega replay: the engine follows it in the rules core into a replay
                    val raw = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        com.ygosandbox.app.combos.OmegaReplay.raw(bytes)
                    }
                    val decks = raw.decks.map { d ->
                        d?.let { (all, _) ->
                            val extra = all.filter { c -> db.find(c)?.isExtraDeck == true }
                            all.filterNot { c -> db.find(c)?.isExtraDeck == true } to extra
                        }
                    }
                    updateImport { it.copy(loading = "Rebuilding the game in the rules core…", omegaBytes = bytes) }
                    val res = engine().followReplay(raw.messages, decks, game = name, perTurn = 0, wantReplay = true) { p ->
                        updateImport { it.copy(loading = "Rebuilding the game in the rules core… ${p.phase}".trim()) }
                    }
                    val replay = res.replay ?: error(
                        "The engine couldn't rebuild this game" + (if (res.stopped.isNotBlank()) ": ${res.stopped}." else ".") +
                            " Watch it in Match history instead.",
                    )
                    val ro = org.json.JSONObject(replay)
                    val rec = ro.optJSONArray("recorded")
                    // engine player p is the replay's player rec[p]; the saving player is "You"
                    val names = (0..1).map { p -> if ((rec?.optInt(p, p) ?: p) == raw.owner) "You" else "Opponent" }
                    val me = names.indexOf("You").coerceAtLeast(0)
                    val note = if (res.complete) null else
                        "Rebuilt up to turn ${res.turnsFollowed} of ${res.turns}" +
                            (if (res.stopped.isNotBlank()) " (${res.stopped})" else "") +
                            ": the engine watches and reviews that part. The plain viewer shows the whole game."
                    updateImport {
                        it.copy(replay = replay, title = name.substringBeforeLast('.'), source = "YGO Omega replay", names = names,
                            viewer = me, steps = ro.getJSONArray("responses").length(), note = note, loading = null)
                    }
                }
                showReplayStep(0, forward = false)
            }.onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                updateImport { it.copy(loading = null, error = e.message ?: e.toString()) }
            }
        }
    }

    /**
     * Shows step [to] (0: the start), rebuilt by the engine. Going forward one step animates it;
     * steps that show nothing (a window nobody answered) are passed over when [skipQuiet].
     */
    suspend fun showReplayStep(to: Int, forward: Boolean, skipQuiet: Boolean = false) {
        val r = _ui.value.replayImport
        val replay = r.replay ?: return
        var at = to.coerceIn(0, r.steps)
        val eng = engine()
        while (true) {
            val duel = eng.openReplay(replay, at)
            val s = try { duel.state() } finally { duel.close() }
            val quiet = s.log.isEmpty() && s.moves.isEmpty() && s.activations.isEmpty()
            if (skipQuiet && quiet && at < r.steps) { at++; continue }
            val names = r.names
            val lines = s.log.mapIndexed { i, line ->
                at to LogEntry(s.logPlayers.getOrElse(i) { -1 }, line.replace("[P0]", names[0]).replace("[P1]", names[1]))
            }
            updateImport {
                it.copy(
                    at = at, state = s,
                    log = it.log.filter { (step, _) -> step < at } + lines,
                    moves = if (forward) s.moves else emptyList(),
                    activations = if (forward) s.activations else emptyList(),
                    picks = if (forward) s.picks else emptyList(),
                    moveBatch = if (forward) it.moveBatch + 1 else it.moveBatch,
                    error = null,
                )
            }
            return
        }
    }

    fun replayStep(delta: Int) {
        val r = _ui.value.replayImport
        replayJob?.cancel()
        replayJob = viewModelScope.launch {
            runCatching { showReplayStep(r.at + delta, forward = delta == 1, skipQuiet = delta == 1) }
                .onFailure { e -> if (e !is kotlinx.coroutines.CancellationException) updateImport { it.copy(error = e.message ?: e.toString()) } }
        }
    }

    fun replayJump(to: Int) {
        replayJob?.cancel()
        replayJob = viewModelScope.launch {
            runCatching { showReplayStep(to, forward = false) }
                .onFailure { e -> if (e !is kotlinx.coroutines.CancellationException) updateImport { it.copy(error = e.message ?: e.toString()) } }
        }
    }

    fun setReplayPlaying(on: Boolean) = updateImport { it.copy(playing = on) }

    fun toggleReviewPlayer(p: Int) = updateImport {
        val now = if (p in it.reviewPlayers) it.reviewPlayers - p else it.reviewPlayers + p
        it.copy(reviewPlayers = now.ifEmpty { setOf(p) })
    }

    /** The engine reviews the replay's decisions (of the chosen players). */
    fun reviewImportedReplay() {
        val r = _ui.value.replayImport
        val replay = r.replay ?: return
        if (r.reviewing) return
        updateImport { it.copy(reviewing = true, reviewProgress = null, review = null, error = null) }
        reviewJob = viewModelScope.launch {
            try {
                val review = engine().reviewReplay(replay, r.reviewPlayers.sorted(), iterations = 400) { p ->
                    updateImport { it.copy(reviewProgress = p) }
                }
                updateImport { it.copy(review = review) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                updateImport { it.copy(error = e.message ?: e.toString()) }
            } finally {
                updateImport { it.copy(reviewing = false, reviewProgress = null) }
            }
        }
    }

    /** Stops the review; what it had found is kept. */
    fun stopReview() {
        viewModelScope.launch { runCatching { engine().cancel() } }
    }

    fun closeImportedReplay() {
        reviewJob?.cancel()
        replayJob?.cancel()
        updateImport { com.ygosandbox.app.play.ReplayImportUi(reviewPlayers = it.reviewPlayers) }
    }

    fun dismissMessage() = _ui.update { it.copy(message = null) }
}

/** Training by itself: idle this many minutes before a session starts; the night from / to these hours. */
private const val AUTO_IDLE_MINUTES = 10
private const val AUTO_NIGHT_START = 1
private const val AUTO_NIGHT_END = 7
