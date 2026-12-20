package pl.familylocator.child

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Bridges offline-upload requests from the isolated :geo process. */
class LocationSyncRequestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        LocationSyncWorker.enqueue(context)
    }
}
