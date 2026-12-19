package sols.sync.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.google.android.material.progressindicator.LinearProgressIndicator
import sols.sync.R
import sols.sync.SyncApp
import sols.sync.system.SyncService
import sols.sync.system.TransferStatus

/** Keeps one progress card per running transfer inside [container]. */
class TransferViews(
    private val activity: Activity,
    private val container: ViewGroup,
    private val deviceId: () -> String? = { null }
) {
    private val cards = mutableMapOf<String, View>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = render()
    }

    fun start() {
        LocalBroadcastManager.getInstance(activity)
            .registerReceiver(receiver, IntentFilter(SyncService.ACTION_TRANSFER_PROGRESS))
        render()
    }

    fun stop() {
        LocalBroadcastManager.getInstance(activity).unregisterReceiver(receiver)
    }

    private fun render() {
        val wanted = deviceId()
        val transfers = (activity.application as SyncApp).transfers.values
            .filter { wanted == null || it.deviceId == wanted }
            .associateBy { it.key }

        (cards.keys - transfers.keys).forEach { key ->
            cards.remove(key)?.let { container.removeView(it) }
        }
        transfers.forEach { (key, status) ->
            val card = cards.getOrPut(key) {
                activity.layoutInflater.inflate(R.layout.item_transfer, container, false)
                    .also { container.addView(it) }
            }
            bind(card, status)
        }
    }

    private fun bind(card: View, status: TransferStatus) {
        card.findViewById<TextView>(R.id.transfer_title).text = status.title
        card.findViewById<TextView>(R.id.transfer_summary).text = status.summary()
        card.findViewById<TextView>(R.id.transfer_detail).text = status.detail()

        val bar = card.findViewById<LinearProgressIndicator>(R.id.transfer_progress)
        // Material only allows switching to indeterminate while the bar is hidden.
        if (bar.isIndeterminate != status.preparing) {
            bar.visibility = View.INVISIBLE
            bar.isIndeterminate = status.preparing
            bar.visibility = View.VISIBLE
        }
        if (!status.preparing) bar.progress = status.percent

        val cancel = card.findViewById<View>(R.id.transfer_cancel)
        cancel.visibility = if (status.isUpload) View.VISIBLE else View.GONE
        cancel.setOnClickListener {
            activity.startService(
                Intent(activity, SyncService::class.java).setAction(SyncService.ACTION_CANCEL_SEND)
            )
        }
    }
}
