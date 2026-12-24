package sols.sync

import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.filters.SdkSuppress
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.button.MaterialButton
import com.google.android.material.radiobutton.MaterialRadioButton
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import sols.sync.agent.antigravity.Antigravity
import sols.sync.agent.desktop.DesktopLink
import sols.sync.system.SyncService
import sols.sync.system.TrustedPeersStore
import java.io.File

/** The settings screen on a display nobody sees, and what a paired computer says about Antigravity. */
@SdkSuppress(minSdkVersion = 33)
@RunWith(AndroidJUnit4::class)
class SettingsPictures {
    private val tool = InstrumentationRegistry.getInstrumentation()
    private val app = tool.targetContext.applicationContext as SyncApp

    private class Row(val name: String, val text: String, val action: String? = null, val ready: Boolean = false, val busy: Boolean = false)

    private fun screen(night: Boolean, large: Boolean): Pair<Context, View> {
        val c = Configuration(app.resources.configuration).apply {
            fontScale = if (large) 2f else 1f
            uiMode = if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        val context = ContextThemeWrapper(app.createConfigurationContext(c), app.applicationInfo.theme)
        val view = LayoutInflater.from(context).inflate(R.layout.activity_settings, null)
        view.findViewById<MaterialRadioButton>(R.id.rb_antigravity).isChecked = true
        view.findViewById<View>(R.id.no_computers).isVisible = false
        val rows = view.findViewById<LinearLayout>(R.id.computers)
        listOf(
            Row("My-PC", "Signed in · 1.6.4", ready = true),
            Row("Laptop", "Signed out", "Sign in"),
            Row("Office", "Finish signing in with Google in the browser that opened on your computer.", "Cancel", busy = true),
        ).forEach { row ->
            val v = LayoutInflater.from(context).inflate(R.layout.item_antigravity, rows, false)
            v.findViewById<TextView>(R.id.name).text = row.name
            v.findViewById<TextView>(R.id.status).text = row.text
            v.findViewById<View>(R.id.ready).isVisible = row.ready
            v.findViewById<View>(R.id.busy).isVisible = row.busy
            v.findViewById<MaterialButton>(R.id.action).apply { isVisible = row.action != null; text = row.action }
            rows.addView(v)
        }
        return context to view
    }

    @Test
    fun pictures() {
        val (w, h) = 1080 to 2250
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        val display = app.getSystemService(DisplayManager::class.java)
            .createVirtualDisplay("settings", w, h, app.resources.configuration.densityDpi, reader.surface, 0)
        val all = Bitmap.createBitmap(w / 2 * 3, h / 2, Bitmap.Config.ARGB_8888)
        listOf(false to false, true to false, false to true).forEachIndexed { i, (night, large) ->
            lateinit var shown: Presentation
            tool.runOnMainSync {
                val (context, view) = screen(night, large)
                shown = Presentation(context, display.display, app.applicationInfo.theme).apply { setContentView(view); show() }
            }
            var last: Bitmap? = null
            val until = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < until) {
                reader.acquireLatestImage()?.use { image ->
                    val plane = image.planes[0]
                    last = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(plane.buffer) }
                }
                Thread.sleep(20)
            }
            last?.let { Canvas(all).drawBitmap(Bitmap.createScaledBitmap(it, w / 2, h / 2, true), (i * w / 2).toFloat(), 0f, null) }
            tool.runOnMainSync { shown.dismiss() }
        }
        display.release()
        reader.close()
        val folder = File(app.getExternalFilesDir(null), "gel").apply { mkdirs() }
        File(folder, "settings.png").outputStream().use { all.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    /** Needs a paired computer that is switched on. Changes nothing there. */
    @Test
    fun computerAnswers() {
        ContextCompat.startForegroundService(app, Intent(app, SyncService::class.java))
        val until = System.currentTimeMillis() + 25_000
        while (System.currentTimeMillis() < until && app.terminalInfos.keys.none { app.discoveredCache.containsKey(it) }) Thread.sleep(200)
        val answers = TrustedPeersStore(app).all().map { peer ->
            runCatching {
                runBlocking { withTimeout(25_000) { Antigravity { DesktopLink(app, peer.deviceId).open() }.use { it.status() } } }
            }
        }
        answers.forEach { Log.i("GelPictures", "antigravity: $it") }
        assertTrue("no computer answered: $answers", answers.any { it.isSuccess })
    }
}
