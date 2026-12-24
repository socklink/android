package sols.sync.agent.live

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/** Grows with its text up to a third of the screen and scrolls from there, so the orb keeps its place. */
class LimitedScrollView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ScrollView(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val most = resources.displayMetrics.heightPixels / 3
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(most, MeasureSpec.AT_MOST))
    }
}
