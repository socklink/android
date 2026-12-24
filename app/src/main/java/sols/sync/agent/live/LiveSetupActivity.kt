package sols.sync.agent.live

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import sols.sync.R
import sols.sync.agent.AssistantChoice
import sols.sync.agent.brain.GeminiNano
import sols.sync.agent.brain.GeminiNano.Availability

/**
 * First-run screen for Live mode: checks the device, asks for the microphone and
 * downloads Gemini Nano through AICore. Opens [LiveActivity] once everything is ready.
 */
class LiveSetupActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_DEVICE_ID = "device_id"
        const val PREFS = "voice_prefs"
        const val KEY_READY = "setup_done"

        /** Opens setup the first time, Live mode afterwards. Antigravity needs no model on the phone. */
        fun open(context: Context, deviceId: String) {
            val done = AssistantChoice.get(context) == AssistantChoice.ANTIGRAVITY ||
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_READY, false)
            context.startActivity(if (done) LiveActivity.intent(context, deviceId) else setup(context, deviceId))
        }

        /** Runs setup once more, for when the model has gone missing. */
        fun again(context: Context, deviceId: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_READY, false).apply()
            context.startActivity(setup(context, deviceId))
        }

        private fun setup(context: Context, deviceId: String) =
            Intent(context, LiveSetupActivity::class.java).putExtra(EXTRA_DEVICE_ID, deviceId)
    }

    private class Step(val root: View) {
        val num: TextView = root.findViewById(R.id.step_num)
        val check: ImageView = root.findViewById(R.id.step_check)
        val title: TextView = root.findViewById(R.id.step_title)
        val body: TextView = root.findViewById(R.id.step_body)

        fun set(index: Int, title: String, body: String, done: Boolean) {
            num.text = index.toString()
            num.visibility = if (done) View.GONE else View.VISIBLE
            check.visibility = if (done) View.VISIBLE else View.GONE
            this.title.text = title
            this.body.text = body
            root.alpha = if (done) 0.7f else 1f
        }
    }

    private lateinit var deviceId: String
    private lateinit var nano: GeminiNano
    private lateinit var stepDevice: Step
    private lateinit var stepMic: Step
    private lateinit var stepModel: Step
    private lateinit var btn: MaterialButton
    private lateinit var downloadBlock: View
    private lateinit var progress: LinearProgressIndicator
    private lateinit var tvProgress: TextView
    private lateinit var tvFootnote: TextView

    private var availability: Availability? = null
    private var downloadJob: Job? = null
    private var downloadError: String? = null
    private var totalBytes = 0L

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        setContentView(R.layout.activity_live_setup)
        deviceId = intent.getStringExtra(EXTRA_DEVICE_ID) ?: run { finish(); return }
        nano = GeminiNano(this)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.setup_root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        val steps = findViewById<android.widget.LinearLayout>(R.id.steps)
        fun addStep() = Step(layoutInflater.inflate(R.layout.item_setup_step, steps, false)).also { steps.addView(it.root) }
        stepDevice = addStep(); stepMic = addStep(); stepModel = addStep()

        btn = findViewById(R.id.btn_primary)
        downloadBlock = findViewById(R.id.download_block)
        progress = findViewById(R.id.progress)
        tvProgress = findViewById(R.id.tv_progress)
        tvFootnote = findViewById(R.id.tv_footnote)
        btn.setOnClickListener { onPrimary() }

        val chip = GeminiNano.chipName()
        findViewById<TextView>(R.id.tv_chip_title).text = chip ?: android.os.Build.MODEL
        findViewById<TextView>(R.id.tv_chip_body).text = if (GeminiNano.isPixel()) {
            "On Pixel, the Android AICore service runs Gemini Nano on the chip's TPU automatically, so it's fast and easy on the battery."
        } else {
            "Gemini Nano runs through the Android AICore service, using this phone's AI hardware when it has any."
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        lifecycleScope.launch {
            availability = nano.availability()
            render()
        }
    }

    private fun micGranted() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun render() {
        val a = availability ?: return
        val unsupported = a as? Availability.Unsupported
        val ready = a is Availability.Ready
        val downloading = a is Availability.Downloading || downloadJob?.isActive == true
        val mic = micGranted()

        stepDevice.set(
            1, "Check this phone",
            unsupported?.reason ?: "Gemini Nano is supported here.",
            done = unsupported == null
        )
        stepMic.set(2, "Microphone", if (mic) "Allowed." else "Needed to hear your commands. Speech is recognized on the phone.", mic)
        stepModel.set(
            3, "Gemini Nano",
            when {
                ready -> "Downloaded and ready."
                downloading -> "Downloading. You can leave this screen open or come back later."
                downloadError != null -> "Download failed: $downloadError"
                else -> "One-time download. Use Wi-Fi if you can; the model is large."
            },
            ready
        )

        downloadBlock.visibility = if (downloading) View.VISIBLE else View.GONE
        tvFootnote.text = if (unsupported != null) "Live mode needs Gemini Nano, so it can't be turned on for this phone." else ""
        tvFootnote.visibility = if (tvFootnote.text.isEmpty()) View.GONE else View.VISIBLE

        btn.isEnabled = unsupported == null && !downloading
        btn.text = when {
            unsupported != null -> "Not supported on this phone"
            !mic -> "Allow microphone"
            ready -> "Start Live mode"
            downloading -> "Downloading…"
            downloadError != null -> "Retry download"
            else -> "Download Gemini Nano"
        }
    }

    private fun onPrimary() {
        val a = availability ?: return
        when {
            !micGranted() -> micPermission.launch(Manifest.permission.RECORD_AUDIO)
            a is Availability.Ready -> finishSetup()
            a is Availability.Downloadable -> startDownload()
        }
    }

    private fun startDownload() {
        downloadError = null
        progress.isIndeterminate = true
        tvProgress.text = "Starting download…"
        downloadJob = lifecycleScope.launch {
            try {
                nano.download().collect { s ->
                    when (s) {
                        is GeminiNano.Download.Started -> {
                            totalBytes = s.totalBytes
                            tvProgress.text = "Starting download…"
                        }
                        is GeminiNano.Download.Progress -> showProgress(s.bytes)
                        GeminiNano.Download.Done -> {}
                        is GeminiNano.Download.Failed -> downloadError = s.message
                    }
                    render()
                }
            } catch (e: Exception) {
                downloadError = e.localizedMessage ?: "Download failed"
            }
            availability = nano.availability()
            if (availability is Availability.Ready) nano.warmup()
            render()
        }
        render()
    }

    private fun showProgress(bytes: Long) {
        val done = Formatter.formatShortFileSize(this, bytes)
        if (totalBytes > 0) {
            progress.isIndeterminate = false
            progress.max = 1000
            progress.setProgressCompat((bytes * 1000 / totalBytes).toInt().coerceIn(0, 1000), true)
            tvProgress.text = "$done of ${Formatter.formatShortFileSize(this, totalBytes)}"
        } else {
            tvProgress.text = "$done downloaded"
        }
    }

    private fun finishSetup() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_READY, true).apply()
        startActivity(LiveActivity.intent(this, deviceId))
        finish()
    }
}
