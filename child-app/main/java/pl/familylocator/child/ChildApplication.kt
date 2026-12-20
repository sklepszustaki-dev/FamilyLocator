package pl.familylocator.child

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.Process
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import androidx.work.Configuration
import androidx.work.WorkManager

/**
 * Application entry point shared by the default and the isolated :geo process.
 *
 * AndroidX Startup initializes WorkManager in the default process, but the
 * location service deliberately lives in :geo so that closing the UI does not
 * take tracking down with it.  The secondary process therefore needs the same
 * WorkManager configuration explicitly before it schedules an upload.
 */
class ChildApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        if (isGeoProcess()) {
            // Firebase's content provider is initialized only in the default
            // process on these Android builds. The isolated location process
            // still needs Firestore/Auth for the explicit intercom request.
            FirebaseApp.initializeApp(this)
            FirebaseFirestore.getInstance().firestoreSettings =
                FirebaseFirestoreSettings.Builder()
                    .setPersistenceEnabled(false)
                    .build()
        } else if (!WorkManager.isInitialized()) {
            WorkManager.initialize(
                this,
                Configuration.Builder().setMinimumLoggingLevel(android.util.Log.INFO).build()
            )
        }
    }

    private fun isGeoProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            val activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            activityManager.runningAppProcesses
                ?.firstOrNull { it.pid == Process.myPid() }
                ?.processName
        }

        return processName == "$packageName:geo"
    }
}
