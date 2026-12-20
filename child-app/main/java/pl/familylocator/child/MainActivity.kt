package pl.familylocator.child

import android.Manifest
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.app.role.RoleManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private var trackingStatus by mutableStateOf("Sprawdzanie sledzenia...")
    private var batteryStatus by mutableStateOf("Sprawdzanie baterii...")
    private var callStatus by mutableStateOf("Obsługa połączeń nieaktywna.")
    private var intercomStatus by mutableStateOf("Interkom wymaga jawnej zgody dziecka.")
    private var accessibilityStatus by mutableStateOf("Ułatwienia dostępu nieaktywne.")
    private var systemManagementStatus by mutableStateOf("Zgody zarządzania systemem nieaktywne.")
    private var intercomConsent by mutableStateOf(false)
    private var microphonePermissionGranted by mutableStateOf(false)

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { startTrackingIfPermitted() }

    private val intercomPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        microphonePermissionGranted = granted || ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            armIntercomIfReady()
        } else {
            intercomConsent = false
            getSharedPreferences("child_privacy", MODE_PRIVATE)
                .edit().putBoolean("intercom_consent", false).commit()
            intercomStatus = "Brak zgody na mikrofon — interkom pozostaje wyłączony."
        }
    }

    private val intercomNotificationsPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            continueIntercomConsent()
        } else {
            intercomConsent = false
            getSharedPreferences("child_privacy", MODE_PRIVATE)
                .edit().putBoolean("intercom_consent", false).commit()
            intercomStatus = "Zezwól na powiadomienia, aby interkom działał w tle."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshStatus()
        intercomConsent = getSharedPreferences("child_privacy", MODE_PRIVATE)
            .getBoolean("intercom_consent", false)
        setContent {
            ChildApp(
                onStartTracking = ::requestRequiredPermissions,
                onOpenLocationSettings = ::openLocationSettings,
                onDisableBatteryOptimization = ::requestBatteryOptimizationExemption,
                trackingStatus = trackingStatus,
                batteryStatus = batteryStatus,
                intercomStatus = intercomStatus,
                intercomConsentEnabled = intercomConsent,
                microphonePermissionGranted = microphonePermissionGranted,
                callStatus = callStatus,
                accessibilityStatus = accessibilityStatus,
                onRequestDefaultPhone = ::requestDefaultPhone,
                onIntercomConsentChanged = ::onIntercomConsentChanged,
                onOpenMicrophoneSettings = ::openMicrophoneSettings,
                onOpenAccessibilitySettings = ::openAccessibilitySettings,
                systemManagementStatus = systemManagementStatus,
                onOpenWriteSettings = ::openWriteSettings,
                onRequestDeviceManagement = ::requestDeviceManagement
            )
        }
    }

    private fun requestDefaultPhone() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (roleManager.isRoleAvailable(RoleManager.ROLE_DIALER) &&
                !roleManager.isRoleHeld(RoleManager.ROLE_DIALER)
            ) {
                startActivityForResult(roleManager.createRequestRoleIntent(RoleManager.ROLE_DIALER), 900)
            } else {
                refreshCallStatus()
            }
        } else {
            callStatus = "Ten Android nie obsługuje roli domyślnego telefonu."
        }
    }

    @Deprecated("Role result is delivered through onActivityResult on Android 10")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 900) refreshCallStatus()
    }

    override fun onResume() {
        super.onResume()
        intercomConsent = getSharedPreferences("child_privacy", MODE_PRIVATE)
            .getBoolean("intercom_consent", false)
        refreshStatus()
        refreshAccessibilityStatus()
        refreshSystemManagementStatus()
        startTrackingIfPermitted(appVisible = true)
        armIntercomIfReady()
    }

    override fun onPause() {
        if (hasFineLocation() && hasBackgroundLocation()) {
            runCatching {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, LocationTrackingService::class.java).setAction(
                        LocationTrackingService.ACTION_APP_HIDDEN
                    )
                )
            }
        }
        super.onPause()
    }

    private fun requestRequiredPermissions() {
        val requestedPermissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CALL_PHONE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            requestedPermissions += Manifest.permission.ACTIVITY_RECOGNITION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestedPermissions += Manifest.permission.POST_NOTIFICATIONS
        }
        val missingPermissions = requestedPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missingPermissions.isEmpty()) {
            startTrackingIfPermitted()
        } else {
            trackingStatus = "Czekam na zgody systemowe..."
            permissions.launch(missingPermissions.toTypedArray())
        }
    }

    private fun startTrackingIfPermitted(appVisible: Boolean = false) {
        if (!hasFineLocation()) {
            trackingStatus = "Brak zgody na lokalizacje."
            return
        }
        if (!hasBackgroundLocation()) {
            trackingStatus = "Ustaw lokalizację aplikacji na: Zawsze."
            return
        }
        trackingStatus = "Uruchamiam sledzenie..."
        ContextCompat.startForegroundService(
            this,
            Intent(this, LocationTrackingService::class.java).apply {
                if (appVisible) action = LocationTrackingService.ACTION_APP_VISIBLE
            }
        )
        refreshStatus()
    }

    private fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasBackgroundLocation(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun openLocationSettings() {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun requestBatteryOptimizationExemption() {
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
            refreshStatus()
            return
        }

        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }.getOrElse {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        batteryStatus = "Otworzono ustawienia baterii."
    }

    private fun onIntercomConsentChanged(enabled: Boolean) {
        intercomConsent = enabled
        if (enabled) {
            getSharedPreferences("child_privacy", MODE_PRIVATE)
                .edit().putBoolean("intercom_consent", true).commit()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                intercomStatus = "Zezwól na powiadomienia, aby uruchomić interkom w tle."
                intercomNotificationsPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
            continueIntercomConsent()
        } else {
            startService(Intent(this, AudioMonitorService::class.java).setAction(AudioMonitorService.ACTION_DISARM))
            getSharedPreferences("child_privacy", MODE_PRIVATE)
                .edit().putBoolean("intercom_consent", false).commit()
            intercomStatus = "Interkom wyłączony przez użytkownika telefonu."
        }
    }

    private fun continueIntercomConsent() {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                intercomStatus = "Zezwól na mikrofon w następnym oknie systemowym."
                intercomPermission.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                armIntercomIfReady()
            }
    }

    private fun openMicrophoneSettings() {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun openWriteSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            systemManagementStatus = "Ten Android nie wymaga osobnej zgody na modyfikowanie ustawień."
            return
        }
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun requestDeviceManagement() {
        val admin = ComponentName(this, DeviceManagementReceiver::class.java)
        val manager = getSystemService(DevicePolicyManager::class.java)
        if (manager.isAdminActive(admin)) {
            refreshSystemManagementStatus()
            return
        }
        startActivity(
            Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
                .putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "FamilyLocator może utrzymać uzgodnione działanie usług lokalizacji i interkomu. " +
                        "Android pokaże zgodę, którą użytkownik telefonu zatwierdza samodzielnie."
                )
        )
    }

    private fun armIntercomIfReady() {
        val consent = getSharedPreferences("child_privacy", MODE_PRIVATE)
            .getBoolean("intercom_consent", false)
        if (!consent) {
            intercomStatus = "Interkom wymaga jawnej zgody dziecka."
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            intercomStatus = "Udziel zgody na mikrofon, aby interkom działał po wygaszeniu ekranu."
            return
        }
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, AudioMonitorService::class.java).setAction(AudioMonitorService.ACTION_ARM)
            )
            intercomStatus = "Interkom uzbrojony — ekran może być wygaszony. Mikrofon uruchamia się dopiero na żądanie rodzica."
        }.onFailure {
            intercomStatus = "Nie udało się uzbroić interkomu: ${it.message ?: "błąd systemu"}"
        }
    }

    private fun refreshStatus() {
        microphonePermissionGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        trackingStatus = if (isTrackingServiceRunning()) {
            "Sledzenie aktywne."
        } else {
            "Sledzenie nieaktywne."
        }

        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        batteryStatus = if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
            "Oszczedzanie baterii wylaczone dla aplikacji."
        } else {
            "Oszczedzanie baterii nadal moze ograniczac aplikacje."
        }
        refreshCallStatus()
        refreshAccessibilityStatus()
        refreshSystemManagementStatus()
    }

    private fun refreshSystemManagementStatus() {
        val writeGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(this)
        val admin = ComponentName(this, DeviceManagementReceiver::class.java)
        val adminGranted = getSystemService(DevicePolicyManager::class.java).isAdminActive(admin)
        systemManagementStatus = when {
            writeGranted && adminGranted -> "Modyfikowanie ustawień i zarządzanie urządzeniem aktywne."
            writeGranted -> "Modyfikowanie ustawień aktywne; zarządzanie urządzeniem wymaga osobnej zgody."
            adminGranted -> "Zarządzanie urządzeniem aktywne; włącz także modyfikowanie ustawień."
            else -> "Wymagana jawna zgoda użytkownika w ustawieniach Androida."
        }
    }

    private fun refreshAccessibilityStatus() {
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        val componentName = ComponentName(this, IntercomAccessibilityService::class.java)
            .flattenToString()
        val shortComponentName = "$packageName/.${IntercomAccessibilityService::class.java.simpleName}"
        val enabled = enabledServices.split(':').any {
            it.equals(componentName, ignoreCase = true) ||
                it.equals(shortComponentName, ignoreCase = true)
        }
        accessibilityStatus = if (enabled) {
            "Ułatwienia dostępu aktywne — interkom może zostać uzbrojony po wygaszeniu ekranu."
        } else {
            "Włącz ułatwienia dostępu dla FamilyLocator, aby utrzymać interkom po wygaszeniu ekranu."
        }
    }

    private fun refreshCallStatus() {
        callStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (roleManager.isRoleHeld(RoleManager.ROLE_DIALER)) {
                "Obsługa połączeń aktywna."
            } else {
                "Obsługa połączeń nieaktywna — ustaw aplikację jako domyślny telefon."
            }
        } else {
            "Obsługa połączeń wymaga Androida 10 lub nowszego."
        }
    }

    @Suppress("DEPRECATION")
    private fun isTrackingServiceRunning(): Boolean {
        val activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        return activityManager.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == LocationTrackingService::class.java.name
        }
    }
}
