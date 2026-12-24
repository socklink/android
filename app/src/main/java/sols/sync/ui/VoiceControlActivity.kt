package sols.sync.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.PermissionChecker
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import sols.sync.R
import sols.sync.voice.GeminiNano
import sols.sync.voice.NanoModel

/** Chat with the desktop agent by voice or text. */
class VoiceControlActivity : AppCompatActivity() {

    private val chat: VoiceChatViewModel by viewModels()

    private lateinit var input: EditText
    private lateinit var mic: MaterialButton
    private lateinit var send: MaterialButton
    private lateinit var stop: MaterialButton
    private var recognizer: SpeechRecognizer? = null
    private var listening = false

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListening() else notify("Allow the microphone to speak, or type instead.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_voice_control)
        val deviceId = intent.getStringExtra("device_id") ?: run { finish(); return }
        chat.start(deviceId)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.voice_root)) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            setNavigationOnClickListener { finish() }
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_new_chat -> chat.newChat()
                    R.id.action_model -> pickModel()
                    else -> return@setOnMenuItemClickListener false
                }
                true
            }
            setSubtitleTextAppearance(context, com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            lifecycleScope.launch { chat.modelLabel.collect { subtitle = it } }
        }

        input = findViewById(R.id.et_message)
        mic = findViewById(R.id.btn_mic)
        send = findViewById(R.id.btn_send)
        stop = findViewById(R.id.btn_stop)
        send.setOnClickListener { submit() }
        stop.setOnClickListener { chat.stop() }
        mic.setOnClickListener { toggleListening() }
        input.doAfterTextChanged { updateComposer() }
        input.setOnEditorActionListener { _, id, _ ->
            (id == EditorInfo.IME_ACTION_SEND).also { if (it) submit() }
        }

        setUpMessages()
        lifecycleScope.launch {
            chat.running.collect { running ->
                updateComposer()
                // The model only runs while this screen is visible.
                if (running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        lifecycleScope.launch { checkModel(deviceId) }
    }

    private fun setUpMessages() {
        val list = findViewById<RecyclerView>(R.id.messages)
        val empty = findViewById<View>(R.id.empty_state)
        val adapter = ChatAdapter(chat::answerConfirmation)
        list.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        list.adapter = adapter
        // Keep the newest message visible when the keyboard opens.
        list.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (bottom < oldBottom && adapter.itemCount > 0) list.scrollToPosition(adapter.itemCount - 1)
        }
        val suggestions = findViewById<ChipGroup>(R.id.suggestions)
        for (text in listOf("Take a screenshot", "Open Files", "How much disk space is left?")) {
            suggestions.addView(Chip(this).apply {
                this.text = text
                setOnClickListener { chat.send(text) }
            })
        }
        lifecycleScope.launch {
            chat.items.collect { items ->
                empty.isVisible = items.isEmpty()
                val follow = !list.canScrollVertically(1) || items.lastOrNull() is ChatItem.User
                adapter.submitList(items) { if (follow && items.isNotEmpty()) list.scrollToPosition(items.size - 1) }
            }
        }
    }

    private fun pickModel() {
        lifecycleScope.launch {
            val offered = chat.nano.offered()
            if (offered.isEmpty()) return@launch notify("No model is available right now. Try again in a moment.")
            val labels = offered.map { (model, state) ->
                val about = when (state) {
                    is GeminiNano.Availability.Ready -> model.description
                    is GeminiNano.Availability.Downloading -> "Downloading now. ${model.description}"
                    else -> "Needs a download. ${model.description}"
                }
                SpannableString("${model.title}\n$about").apply {
                    setSpan(RelativeSizeSpan(0.8f), model.title.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }.toTypedArray<CharSequence>()
            MaterialAlertDialogBuilder(this@VoiceControlActivity)
                .setTitle("Select a model")
                .setSingleChoiceItems(labels, offered.indexOfFirst { it.first == chat.nano.selected }) { dialog, i ->
                    dialog.dismiss()
                    val (model, state) = offered[i]
                    when {
                        state is GeminiNano.Availability.Ready -> chat.chooseModel(model, true, ::notify)
                        else -> confirmDownload(model)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun confirmDownload(model: NanoModel) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Download ${model.title}?")
            .setMessage("The model is large, so use Wi-Fi if you can. You can keep using the current one meanwhile.")
            .setPositiveButton("Download") { _, _ -> chat.chooseModel(model, false, ::notify) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private suspend fun checkModel(deviceId: String) {
        if (chat.nano.availability() is GeminiNano.Availability.Ready) {
            chat.refreshModelLabel()
            chat.nano.warmup()
            return
        }
        // Model was removed (AICore reset, storage cleanup): run setup again.
        getSharedPreferences(VoiceSetupActivity.PREFS, MODE_PRIVATE).edit()
            .putBoolean(VoiceSetupActivity.KEY_READY, false).apply()
        startActivity(Intent(this, VoiceSetupActivity::class.java).putExtra("device_id", deviceId))
        finish()
    }

    private fun submit() {
        val text = input.text.toString()
        if (text.isBlank() || chat.running.value) return
        input.text.clear()
        chat.send(text)
    }

    private fun updateComposer() {
        val running = chat.running.value
        stop.isVisible = running
        mic.isVisible = !running
        send.isVisible = !running && input.text.isNotBlank()
    }

    // ── Speech ───────────────────────────────────────────────────────────────

    private fun toggleListening() {
        when {
            listening -> recognizer?.stopListening()
            !SpeechRecognizer.isRecognitionAvailable(this) -> notify("Speech recognition isn't available on this phone.")
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PermissionChecker.PERMISSION_GRANTED ->
                micPermission.launch(Manifest.permission.RECORD_AUDIO)
            else -> startListening()
        }
    }

    private fun startListening() {
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(speech)
            recognizer = it
        }
        setListening(true)
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        )
    }

    private fun setListening(on: Boolean) {
        listening = on
        mic.isChecked = on
        mic.contentDescription = if (on) "Stop listening" else "Speak"
        input.hint = if (on) "Listening…" else getString(R.string.agent_hint)
    }

    private val speech = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults.text()?.let { input.setText(it); input.setSelection(it.length) }
        }

        override fun onResults(results: Bundle?) {
            setListening(false)
            val text = results.text()
            if (text == null) notify("I didn't catch that. Try again.")
            else {
                input.text.clear()
                chat.send(text)
            }
        }

        override fun onError(error: Int) {
            setListening(false)
            notify(
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn't catch that. Try again."
                    else -> "Speech recognition stopped (error $error). Try again or type."
                }
            )
        }

        private fun Bundle?.text() =
            this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun notify(text: String) =
        Snackbar.make(findViewById(R.id.voice_root), text, Snackbar.LENGTH_LONG).setAnchorView(R.id.composer).show()

    override fun onStop() {
        // Don't act on the computer while the user can't see it, and the model can't run then.
        if (!isChangingConfigurations) chat.stop()
        super.onStop()
    }

    override fun onDestroy() {
        recognizer?.destroy()
        super.onDestroy()
    }
}
