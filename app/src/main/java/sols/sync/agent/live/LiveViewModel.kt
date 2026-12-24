package sols.sync.agent.live

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import sols.sync.R
import sols.sync.SyncApp
import sols.sync.agent.AssistantChoice
import sols.sync.agent.antigravity.Antigravity
import sols.sync.agent.antigravity.AntigravityAssistant
import sols.sync.agent.brain.NanoBrain
import sols.sync.agent.core.Supervisor
import sols.sync.agent.desktop.DesktopLink
import sols.sync.agent.desktop.DesktopTools
import sols.sync.agent.session.Assistant
import sols.sync.agent.session.LiveEvent
import sols.sync.agent.session.LiveSession
import sols.sync.agent.speech.AndroidSpeechInput
import sols.sync.agent.speech.AndroidSpeechOutput
import sols.sync.agent.speech.NanoSpeechInput
import sols.sync.agent.brain.GeminiNano
import sols.sync.agent.brain.NanoModel
import sols.sync.agent.desktop.ScreenPointer
import sols.sync.agent.desktop.ScreenReader

/** Puts the parts of the agent together and keeps them while the screen is rotated. */
class LiveViewModel(app: Application) : AndroidViewModel(app) {
    val nano = GeminiNano(app)
    val input = NanoSpeechInput(app, AndroidSpeechInput(app))
    val output = AndroidSpeechOutput(app)
    lateinit var session: LiveSession
        private set
    lateinit var deviceId: String
        private set
    private var desktop: DesktopTools? = null
    private var antigravity: Antigravity? = null

    /** Whether requests go to Antigravity on the computer instead of Gemini Nano. */
    val usesAntigravity = AssistantChoice.get(app) == AssistantChoice.ANTIGRAVITY

    /** The computer's name, for the title. */
    val computer get() = getApplication<SyncApp>().discoveredCache[deviceId]?.name.orEmpty().ifBlank { "Computer" }

    private val _model = MutableStateFlow(if (usesAntigravity) "Antigravity" else nano.selected.title)

    /** The model in use, or how far a download is. */
    val model: StateFlow<String> = _model
    private var download: Job? = null

    fun start(deviceId: String) {
        if (::session.isInitialized) return
        this.deviceId = deviceId
        val link = DesktopLink(getApplication(), deviceId)
        if (usesAntigravity) {
            val computer = Antigravity(link::open).also { antigravity = it }
            session = LiveSession(viewModelScope, input, output, ::notify, pausable = false) { approver, emit, _ ->
                AntigravityAssistant(computer, approver, emit)
            }
            return
        }
        val tools = DesktopTools(link, ScreenReader(), ScreenPointer(nano))
        desktop = tools
        session = LiveSession(viewModelScope, input, output, ::notify) { approver, emit, gate ->
            Supervisor(NanoBrain(nano), tools, approver, emit, gate).let { s -> Assistant { s.handle(it) } }
        }
    }

    fun send(event: LiveEvent) = session.dispatch(event)

    /** False when the model has to be set up again, as after AICore was reset. */
    suspend fun modelReady(): Boolean {
        if (usesAntigravity) return true
        if (nano.availability() !is GeminiNano.Availability.Ready) return false
        if (download?.isActive != true) _model.value = nano.selected.title
        viewModelScope.launch { nano.warmup() }
        return true
    }

    /** Switches to [variant], downloading it first when needed. [onError] gets a message for the user. */
    fun chooseModel(variant: NanoModel, ready: Boolean, onError: (String) -> Unit) {
        if (session.state.value.working) return onError("Stop the current task before changing the model.")
        if (ready) {
            nano.select(variant)
            _model.value = variant.title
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
                        is GeminiNano.Download.Progress -> _model.value =
                            if (total > 0) "Downloading ${variant.title}: ${(d.bytes * 100 / total).coerceIn(0, 100)}%"
                            else "Downloading ${variant.title}…"
                        GeminiNano.Download.Done -> {}
                        is GeminiNano.Download.Failed -> failure = d.message
                    }
                }
                // A task may have started meanwhile; don't swap its model.
                session.state.first { !it.working }
                if (failure == null) nano.select(variant)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.localizedMessage ?: "Download failed"
            }
            _model.value = nano.selected.title
            failure?.let { onError("Couldn't download ${variant.title}: $it") }
        }
    }

    /** Leads back to a task that waits because the user left. */
    private fun notify(show: Boolean) {
        val app = getApplication<SyncApp>()
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!show) return manager.cancel(NOTIFICATION)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Live mode", NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null) }
        )
        val state = session.state.value
        val (title, text) = when {
            state.approval != null -> "Your OK is needed" to state.approval.title
            state.working && !state.pausable -> "Working on your computer" to "You’ll hear when it’s done"
            state.working -> "Paused while you’re away" to "Open SockLink to go on"
            else -> "Finished" to state.headline
        }
        manager.notify(
            NOTIFICATION, NotificationCompat.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic).setContentTitle(title).setContentText(text).setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getActivity(
                        app, 0, LiveActivity.intent(app, deviceId), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                ).build()
        )
    }

    override fun onCleared() {
        input.close()
        output.close()
        desktop?.close()
        antigravity?.close()
        if (::session.isInitialized) notify(false)
    }

    private companion object {
        const val CHANNEL = "live_agent"
        const val NOTIFICATION = 4210
    }
}
