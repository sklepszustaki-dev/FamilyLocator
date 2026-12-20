package pl.familylocator.child

import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.VideoProfile
import android.os.Handler
import android.os.Looper

class FamilyInCallService : InCallService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingAnswers = mutableMapOf<Call, Runnable>()

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        val prefs = getSharedPreferences("child_call_settings", MODE_PRIVATE)
        val autoAnswerPhone = prefs.getBoolean("auto_answer_phone", false)
        if (!autoAnswerPhone || call.details.callDirection != Call.Details.DIRECTION_INCOMING) {
            return
        }

        // Some devices deliver onCallAdded before the call reaches RINGING.
        // A single short retry avoids dropping the automatic answer without
        // repeatedly changing the audio route during the call.
        val answer = Runnable {
            pendingAnswers.remove(call)
            if (call.state == Call.STATE_RINGING) {
                call.answer(VideoProfile.STATE_AUDIO_ONLY)
                if (prefs.getBoolean("speakerphone", false)) {
                    setAudioRoute(CallAudioState.ROUTE_SPEAKER)
                }
            }
        }
        pendingAnswers[call] = answer
        mainHandler.postDelayed(answer, 250L)
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        pendingAnswers.remove(call)?.let(mainHandler::removeCallbacks)
        setAudioRoute(CallAudioState.ROUTE_WIRED_OR_EARPIECE)
    }

    override fun onDestroy() {
        pendingAnswers.values.forEach(mainHandler::removeCallbacks)
        pendingAnswers.clear()
        super.onDestroy()
    }
}
