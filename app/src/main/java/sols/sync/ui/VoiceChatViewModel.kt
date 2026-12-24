package sols.sync.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import sols.sync.SyncApp
import sols.sync.voice.DesktopAgent
import sols.sync.voice.DesktopSession
import sols.sync.voice.GeminiNano
import sols.sync.voice.NanoModel
import sols.sync.voice.Route
import sols.sync.voice.ScreenReader

sealed interface ChatItem {
    val id: Long

    data class User(override val id: Long, val text: String) : ChatItem
    data class Assistant(override val id: Long, val text: String) : ChatItem
    data class Step(
        override val id: Long,
        val title: String,
        val detail: String,
        val state: State,
        val image: Bitmap? = null,
    ) : ChatItem {
        enum class State { WAITING, RUNNING, DONE, FAILED, SKIPPED }

        val active get() = state == State.WAITING || state == State.RUNNING
    }

    data object Thinking : ChatItem {
        override val id = -1L
    }
}

/** Conversation with the desktop agent. Survives rotation; one task runs at a time. */
class VoiceChatViewModel(app: Application) : AndroidViewModel(app), DesktopAgent.Ui {

    private val _items = MutableStateFlow<List<ChatItem>>(emptyList())
    val items: StateFlow<List<ChatItem>> = _items

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    val nano = GeminiNano(app)
    private val _modelLabel = MutableStateFlow(nano.selected.title)

    /** Model in use, or download progress, for the toolbar. */
    val modelLabel: StateFlow<String> = _modelLabel
    private var download: Job? = null
    private val reader = ScreenReader()
    private var desktop: DesktopSession? = null
    private var agent: DesktopAgent? = null
    private var job: Job? = null
    private var nextId = 0L
    private var confirmation: Pair<Long, CompletableDeferred<Boolean>>? = null

    /** Goal waiting for the user's answer to a question. */
    private var openGoal: String? = null
    private val earlier = ArrayDeque<String>()

    fun start(deviceId: String) {
        if (desktop != null) return
        val session = DesktopSession(getApplication<SyncApp>(), deviceId)
        desktop = session
        agent = DesktopAgent(nano, session, reader, this)
    }

    fun refreshModelLabel() {
        if (download?.isActive != true) _modelLabel.value = nano.selected.title
    }

    /** Switches to [variant], downloading it first when needed. [onError] gets a readable message. */
    fun chooseModel(variant: NanoModel, ready: Boolean, onError: (String) -> Unit) {
        if (_running.value) return onError("Stop the current task before changing the model.")
        if (ready) {
            nano.select(variant)
            _modelLabel.value = variant.title
            viewModelScope.launch { nano.warmup() }
            return
        }
        if (download?.isActive == true) return onError("A model is already downloading.")
        download = viewModelScope.launch {
            var total = 0L
            var failure: String? = null
            try {
                nano.download(variant).collect { d ->
                    when (d) {
                        is GeminiNano.Download.Started -> total = d.totalBytes
                        is GeminiNano.Download.Progress -> _modelLabel.value =
                            if (total > 0) "Downloading ${variant.title}: ${(d.bytes * 100 / total).coerceIn(0, 100)}%"
                            else "Downloading ${variant.title}…"
                        GeminiNano.Download.Done -> {}
                        is GeminiNano.Download.Failed -> failure = d.message
                    }
                }
                // A task may have started meanwhile; don't swap its model.
                _running.first { !it }
                if (failure == null) nano.select(variant)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.localizedMessage ?: "Download failed"
            }
            _modelLabel.value = nano.selected.title
            failure?.let { onError("Couldn't download ${variant.title}: $it") }
        }
    }

    fun send(text: String) {
        val message = text.trim()
        val agent = agent ?: return
        if (message.isEmpty() || _running.value) return
        add(ChatItem.User(nextId++, message))
        val continuing = openGoal?.takeUnless { Route.isNewRequest(message) }
        val goal = if (continuing != null) Route.withAnswer(continuing, message) else message
        openGoal = null
        _running.value = true
        job = viewModelScope.launch {
            try {
                val outcome = agent.run(goal, earlier.joinToString("\n"), keepHistory = continuing != null)
                // Only a question waits for an answer, and only once: asking again means it didn't help.
                if (outcome is DesktopAgent.Outcome.NeedsUser && continuing == null) openGoal = goal
                if (outcome is DesktopAgent.Outcome.Done) remember(goal, outcome.message)
                say(outcome.message)
            } catch (e: CancellationException) {
                say("Stopped.")
                throw e
            } catch (e: Exception) {
                say(e.localizedMessage ?: "Something went wrong.")
            } finally {
                settle()
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    fun newChat() {
        val previous = job
        job = null
        previous?.cancel()
        viewModelScope.launch {
            previous?.join()
            openGoal = null
            earlier.clear()
            agent?.reset()
            _items.value = emptyList()
        }
    }

    fun answerConfirmation(stepId: Long, allow: Boolean) {
        confirmation?.takeIf { it.first == stepId }?.second?.complete(allow)
    }

    private fun remember(goal: String, result: String) {
        earlier.addLast("User: ${goal.take(100)} → ${result.take(90)}")
        while (earlier.size > 2) earlier.removeFirst()
    }

    private fun say(text: String) {
        thinking(false)
        add(ChatItem.Assistant(nextId++, text))
    }

    /** Nothing may look busy once the task has ended. */
    private fun settle() {
        confirmation = null
        _items.update { list ->
            list.filter { it != ChatItem.Thinking }.map {
                if (it is ChatItem.Step && it.active) it.copy(state = ChatItem.Step.State.SKIPPED) else it
            }
        }
        _running.value = false
    }

    private fun add(item: ChatItem) = _items.update { list ->
        // "Thinking" always stays last.
        if (list.lastOrNull() == ChatItem.Thinking) list.dropLast(1) + item + ChatItem.Thinking else list + item
    }

    private fun updateStep(id: Long, change: (ChatItem.Step) -> ChatItem.Step) = _items.update { list ->
        list.map { if (it is ChatItem.Step && it.id == id) change(it) else it }
    }

    // ── DesktopAgent.Ui ──────────────────────────────────────────────────────

    override fun thinking(on: Boolean) = _items.update { list ->
        val rest = list.filter { it != ChatItem.Thinking }
        if (on) rest + ChatItem.Thinking else rest
    }

    override fun stepStarted(title: String, detail: String): Long {
        thinking(false)
        val id = nextId++
        add(ChatItem.Step(id, title, detail, ChatItem.Step.State.RUNNING))
        return id
    }

    override fun stepImage(id: Long, image: Bitmap) = updateStep(id) { it.copy(image = image) }

    override fun stepFinished(id: Long, ok: Boolean, detail: String, image: Bitmap?) = updateStep(id) {
        it.copy(
            state = if (ok) ChatItem.Step.State.DONE else ChatItem.Step.State.FAILED,
            detail = detail.take(1500),
            image = image
        )
    }

    override fun stepSkipped(id: Long) = updateStep(id) { it.copy(state = ChatItem.Step.State.SKIPPED) }

    override suspend fun confirm(id: Long): Boolean {
        val answer = CompletableDeferred<Boolean>()
        confirmation = id to answer
        updateStep(id) { it.copy(state = ChatItem.Step.State.WAITING) }
        val allowed = answer.await()
        confirmation = null
        if (allowed) updateStep(id) { it.copy(state = ChatItem.Step.State.RUNNING) }
        return allowed
    }

    override fun onCleared() {
        desktop?.close()
        reader.close()
    }
}
