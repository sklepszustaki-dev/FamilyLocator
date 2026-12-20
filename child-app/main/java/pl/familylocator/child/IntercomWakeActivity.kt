package pl.familylocator.child

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/** Visible, dismissible intercom screen; does not unlock the device. */
class IntercomWakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
            addView(TextView(context).apply {
                text = "Interkom: próba połączenia. Mikrofon może być używany."
                textSize = 20f
                gravity = Gravity.CENTER
            })
            addView(Button(context).apply {
                text = "Zatrzymaj interkom"
                setOnClickListener {
                    ContextCompat.startForegroundService(context,
                        Intent(context, AudioMonitorService::class.java)
                            .setAction(AudioMonitorService.ACTION_DISARM))
                    finish()
                }
            })
        }
        setContentView(layout)
    }
}
