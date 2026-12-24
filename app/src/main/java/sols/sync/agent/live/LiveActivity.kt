package sols.sync.agent.live

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import sols.sync.R
import sols.sync.agent.session.LiveEvent
import sols.sync.agent.session.LiveState
import sols.sync.agent.session.Phase
import sols.sync.agent.session.words
import sols.sync.agent.speech.AndroidSpeechInput

/** Hands-free control of the computer, full screen: it listens, acts, answers and listens again. */
class LiveActivity : AppCompatActivity() {

    private val live: LiveViewModel by viewModels()

    private lateinit var gel: GelView
    private lateinit var status: TextView
    private lateinit var caption: TextView
    private lateinit var headline: TextView
    private lateinit var approve: View
    private lateinit var settings: View
    private lateinit var allow: MaterialButton
    private lateinit var mic: MaterialButton
    private lateinit var type: View

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Android no longer shows its question after two refusals.
        refused = !granted && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
        val state = live.session.state.value
        live.send(if (state.log.isEmpty() && state.phase == Phase.PAUSED) LiveEvent.Opened else LiveEvent.MicTapped)
    }
    private var refused = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        setContentView(R.layout.activity_live)
        live.start(intent.getStringExtra(DEVICE) ?: run { finish(); return })

        val root = findViewById<View>(R.id.live_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val edges = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(edges.left, edges.top, edges.right, edges.bottom)
            insets
        }
        gel = findViewById(R.id.gel)
        status = findViewById(R.id.status)
        caption = findViewById(R.id.caption)
        headline = findViewById(R.id.headline)
        approve = findViewById(R.id.approve)
        settings = findViewById(R.id.btn_settings)
        mic = findViewById(R.id.btn_mic)
        type = findViewById(R.id.btn_type)

        findViewById<TextView>(R.id.title).text = live.computer
        findViewById<View>(R.id.btn_close).setOnClickListener { finish() }
        allow = findViewById(R.id.btn_allow)
        allow.setOnClickListener { live.send(LiveEvent.Decided(true)) }
        findViewById<View>(R.id.btn_deny).setOnClickListener { live.send(LiveEvent.Decided(false)) }
        findViewById<View>(R.id.btn_steps).setOnClickListener { StepsSheet().showOnce(supportFragmentManager) }
        type.setOnClickListener { TypeSheet().showOnce(supportFragmentManager) }
        gel.setOnClickListener { live.send(LiveEvent.OrbTapped) }
        mic.setOnClickListener { if (allowed() || !live.session.state.value.wantsToListen) live.send(LiveEvent.MicTapped) else ask() }
        settings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { live.session.state.collect(::render) }
                launch { combine(live.input.level, live.output.level) { a, b -> maxOf(a, b) }.collect { gel.level = it } }
            }
        }
        if (savedInstanceState == null) lifecycleScope.launch {
            if (!live.modelReady()) {
                LiveSetupActivity.again(this@LiveActivity, live.deviceId)
                finish()
            } else if (allowed()) live.send(LiveEvent.Opened) else ask()
        }
    }

    private fun allowed() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun ask() = permission.launch(Manifest.permission.RECORD_AUDIO)

    /** Whether the main button would turn the microphone on. */
    private val LiveState.wantsToListen get() = !working && (phase == Phase.PAUSED || phase == Phase.PROBLEM)

    private var shown: LiveState? = null

    private fun render(s: LiveState) {
        val before = shown
        shown = s
        val mood = GelMood.of(s.phase)
        gel.show(mood, s.pulses)
        paint(mood, animate = before != null && before.phase != s.phase)
        gel.contentDescription = when (s.phase) {
            Phase.THINKING, Phase.ACTING -> "Stop the task"
            Phase.SPEAKING -> "Interrupt"
            Phase.APPROVING -> "Answer by voice"
            Phase.LISTENING -> "Pause listening"
            Phase.PAUSED, Phase.PROBLEM -> "Go on"
        }

        val words = s.words()
        status.text = words.state
        caption.text = words.caption
        caption.isVisible = words.caption.isNotEmpty()
        headline.text = words.headline
        if (before != null && before.phase != s.phase) arrive(headline)
        headline.typeface = if (s.phase == Phase.APPROVING) Typeface.MONOSPACE else Typeface.DEFAULT
        // Announced when something happened, not on every word heard.
        ViewCompat.setAccessibilityLiveRegion(
            headline, if (s.phase == Phase.LISTENING) ViewCompat.ACCESSIBILITY_LIVE_REGION_NONE else ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE
        )

        approve.isVisible = s.approval != null
        if (s.approval != null && before?.approval == null) headline.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        settings.isVisible = s.phase == Phase.PROBLEM && refused && s.headline == AndroidSpeechInput.NO_PERMISSION
        type.isEnabled = s.canType
        // Antigravity can't pause between steps; tapping the gel still stops it.
        mic.isEnabled = s.pausable || !s.working || s.approval != null
        mic.alpha = if (mic.isEnabled) 1f else .38f

        val on = if (s.phase == Phase.APPROVING) s.hearing else s.phase != Phase.PAUSED && s.phase != Phase.PROBLEM
        mic.contentDescription = when {
            !on && s.working && s.approval == null -> "Go on with the task"
            !on -> "Start listening"
            s.working && s.approval == null -> "Pause the task"
            else -> "Pause listening"
        }
        mic.setIconResource(if (on) R.drawable.ic_pause else if (s.working && s.approval == null) R.drawable.ic_play else R.drawable.ic_mic)
        shape(on, animate = before != null)

        // The model only runs while this screen is visible.
        if (s.phase == Phase.PAUSED || s.phase == Phase.PROBLEM) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private var tint = 0
    private var painting: ValueAnimator? = null

    /** The controls take on the gel's colour. */
    private fun paint(mood: GelMood, animate: Boolean) {
        val to = mood.accent
        if (to == tint) return
        val from = tint
        fun set(color: Int) {
            tint = color
            status.setTextColor(color)
            mic.backgroundTintList = ColorStateList.valueOf(color)
            allow.backgroundTintList = ColorStateList.valueOf(color)
        }
        painting?.cancel()
        if (!animate) return set(to)
        painting = ValueAnimator.ofArgb(from, to).apply {
            duration = 350
            addUpdateListener { set(it.animatedValue as Int) }
            start()
        }
    }

    /** New words rise into place. */
    private fun arrive(view: View) {
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = 10 * resources.displayMetrics.density
        view.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(DecelerateInterpolator(2f)).start()
    }

    private var wide: Boolean? = null
    private var shaping: ValueAnimator? = null

    /** The main button is a circle while paused and a wide pill while on. */
    private fun shape(on: Boolean, animate: Boolean) {
        if (wide == on) return
        val from = if (wide == true) 1f else 0f
        wide = on
        val to = if (on) 1f else 0f
        shaping?.cancel()
        val dp = resources.displayMetrics.density
        fun set(t: Float) {
            mic.cornerRadius = ((44 - 12 * t) * dp).toInt()
            mic.updateLayoutParams { width = ((88 + 24 * t) * dp).toInt() }
        }
        if (!animate) return set(to)
        shaping = ValueAnimator.ofFloat(from, to).apply {
            duration = 280
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener { set(it.animatedValue as Float) }
            start()
        }
    }

    override fun onStart() {
        super.onStart()
        live.send(LiveEvent.Returned)
    }

    override fun onStop() {
        if (!isChangingConfigurations && !isFinishing) live.send(LiveEvent.Left)
        super.onStop()
    }

    companion object {
        const val DEVICE = "device_id"

        fun intent(context: Context, deviceId: String): Intent = Intent(context, LiveActivity::class.java)
            .putExtra(DEVICE, deviceId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
