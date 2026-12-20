package pl.familylocator.child

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

@Composable
fun ChildApp(
    onStartTracking: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onDisableBatteryOptimization: () -> Unit,
    trackingStatus: String,
    batteryStatus: String,
    intercomStatus: String,
    intercomConsentEnabled: Boolean,
    microphonePermissionGranted: Boolean,
    callStatus: String,
    accessibilityStatus: String,
    onRequestDefaultPhone: () -> Unit,
    onIntercomConsentChanged: (Boolean) -> Unit,
    onOpenMicrophoneSettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    systemManagementStatus: String,
    onOpenWriteSettings: () -> Unit,
    onRequestDeviceManagement: () -> Unit,
    viewModel: ChildViewModel = viewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    MaterialTheme {
        when {
            state.loading -> CircularProgressIndicator(Modifier.padding(24.dp))
            state.paired && state.showPairingForm -> PairScreen(
                error = state.error,
                onPair = viewModel::pair,
                onCancel = viewModel::hidePairingForm
            )
            state.paired -> Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    "Udostępnianie lokalizacji",
                    style = MaterialTheme.typography.headlineSmall
                )
                Text(
                    "Każda lokalizacja jest najpierw zapisywana w telefonie. " +
                        "Po utracie Internetu zostanie wysłana automatycznie po odzyskaniu sieci."
                )
                Button(
                    onClick = onStartTracking,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Uruchom lub wznów śledzenie")
                }
                Text(trackingStatus)
                OutlinedButton(
                    onClick = onOpenLocationSettings,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Ustaw lokalizację: zawsze")
                }
                OutlinedButton(
                    onClick = onDisableBatteryOptimization,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Wyłącz oszczędzanie baterii (interkom w uśpieniu)")
                }
                Text(batteryStatus)
                OutlinedButton(
                    onClick = onOpenAccessibilitySettings,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Utrzymanie interkomu: ułatwienia dostępu")
                }
                Text(accessibilityStatus)
                OutlinedButton(
                    onClick = onOpenWriteSettings,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Zezwól na modyfikowanie ustawień systemu")
                }
                OutlinedButton(
                    onClick = onRequestDeviceManagement,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Włącz zarządzanie urządzeniem")
                }
                Text(systemManagementStatus)
                OutlinedButton(
                    onClick = viewModel::sendCheckIn,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Meldunek: jestem bezpieczny") }
                state.safetyStatus?.let { Text(it) }
                OutlinedButton(onClick = onRequestDefaultPhone, modifier = Modifier.fillMaxWidth()) {
                    Text("Włącz odbieranie połączeń")
                }
                Text(
                    "To dotyczy zwykłych połączeń telefonicznych. Interkom danych ma osobną zgodę poniżej."
                )
                Text(callStatus)
                val context = androidx.compose.ui.platform.LocalContext.current
                val speakerPrefs = context.getSharedPreferences("child_call_settings", android.content.Context.MODE_PRIVATE)
                var speakerphone by remember { mutableStateOf(speakerPrefs.getBoolean("speakerphone", false)) }
                var autoAnswerPhone by remember {
                    mutableStateOf(speakerPrefs.getBoolean("auto_answer_phone", false))
                }
                androidx.compose.foundation.layout.Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Automatyczny odbiór zwykłych połączeń")
                        Text("Wymaga ustawienia FamilyLocator jako domyślnego telefonu.")
                    }
                    Switch(
                        checked = autoAnswerPhone,
                        onCheckedChange = {
                            autoAnswerPhone = it
                            speakerPrefs.edit().putBoolean("auto_answer_phone", it).commit()
                        }
                    )
                }
                androidx.compose.foundation.layout.Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Głośnomówiący przy odebraniu")
                    Switch(
                        checked = speakerphone,
                        onCheckedChange = {
                            speakerphone = it
                            speakerPrefs.edit().putBoolean("speakerphone", it).apply()
                        }
                    )
                }
                var intercomConsent by remember {
                    mutableStateOf(intercomConsentEnabled)
                }
                androidx.compose.runtime.LaunchedEffect(intercomConsentEnabled) {
                    intercomConsent = intercomConsentEnabled
                }
                var autoAnswerIntercom by remember {
                    mutableStateOf(
                        context.getSharedPreferences("child_privacy", android.content.Context.MODE_PRIVATE)
                            .getBoolean("auto_answer_intercom", true)
                    )
                }
                androidx.compose.foundation.layout.Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Automatyczny odbiór interkomu danych")
                        Text("Działa tylko po udzieleniu zgody na jawny nasłuch.")
                    }
                    Switch(
                        checked = autoAnswerIntercom,
                        enabled = intercomConsent,
                        onCheckedChange = {
                            autoAnswerIntercom = it
                            context.getSharedPreferences("child_privacy", android.content.Context.MODE_PRIVATE)
                                .edit().putBoolean("auto_answer_intercom", it).apply()
                        }
                    )
                }
                androidx.compose.foundation.layout.Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Zgoda na interkom danych")
                        Text("Rodzic może rozpocząć jawne połączenie głosowe bez nagrywania. Zgodę można odwołać.")
                    }
                    Switch(
                        checked = intercomConsent,
                        onCheckedChange = {
                            intercomConsent = it
                            context.getSharedPreferences("child_privacy", android.content.Context.MODE_PRIVATE)
                                .edit().putBoolean("intercom_consent", it).apply()
                            onIntercomConsentChanged(it)
                        }
                    )
                }
                Text(intercomStatus)
                Text(
                    "Mikrofon: " + if (microphonePermissionGranted) {
                        "zgoda udzielona"
                    } else {
                        "brak zgody"
                    }
                )
                if (!microphonePermissionGranted) {
                    OutlinedButton(
                        onClick = onOpenMicrophoneSettings,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Nadaj dostęp do mikrofonu w ustawieniach")
                    }
                }
                Text(
                    "Android nie oferuje zgody „zawsze” dla mikrofonu. Po udzieleniu zgody " +
                        "interkom działa jako jawna usługa pierwszoplanowa z trwałym powiadomieniem; " +
                        "mikrofon uruchamia się dopiero po żądaniu rodzica."
                )
                OutlinedButton(
                    onClick = viewModel::showPairingForm,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Sparuj ponownie z nowym kodem")
                }
                Text(
                    "Android nadal pozwala użytkownikowi wyłączyć GPS lub zatrzymać aplikację. " +
                        "Nie można tego zablokować bez firmowego zarządzania urządzeniem."
                )
            }
            else -> PairScreen(state.error, viewModel::pair)
        }
    }
}

@Composable
private fun PairScreen(
    error: String?,
    onPair: (String, String) -> Unit,
    onCancel: (() -> Unit)? = null
) {
    var code by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Połącz z rodzicem", style = MaterialTheme.typography.headlineMedium)
        OutlinedTextField(name, { name = it }, label = { Text("Imię dziecka") })
        OutlinedTextField(
            code,
            { code = it.uppercase() },
            label = { Text("Kod parowania") }
        )
        Button(
            onClick = { onPair(code, name) },
            enabled = code.length == 6 && name.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Połącz")
        }
        onCancel?.let {
            OutlinedButton(
                onClick = it,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Anuluj")
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
