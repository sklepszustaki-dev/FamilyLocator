package pl.familylocator.parent

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.FirebaseApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import pl.familylocator.shared.ChildAccount
import pl.familylocator.shared.FirebaseRepository
import pl.familylocator.shared.LocationPoint
import pl.familylocator.shared.LocationProfile
import pl.familylocator.shared.PlaceFlag
import pl.familylocator.shared.SafetyEvent

data class ParentUiState(
    val loading: Boolean = true,
    val pairingCode: String? = null,
    val familyId: String? = null,
    val children: List<ChildAccount> = emptyList(),
    val selectedChildUid: String? = null,
    val latest: LocationPoint? = null,
    val history: List<LocationPoint> = emptyList(),
    val flags: List<PlaceFlag> = emptyList(),
    val safetyEvents: List<SafetyEvent> = emptyList(),
    val locationProfile: LocationProfile = LocationProfile.BALANCED,
    val error: String? = null
)

class ParentViewModel(
    private val repository: FirebaseRepository = FirebaseRepository()
) : ViewModel() {
    private val _state = MutableStateFlow(ParentUiState())
    val state = _state.asStateFlow()
    private val listeners = mutableListOf<com.google.firebase.firestore.ListenerRegistration>()
    private val locationListeners = mutableListOf<com.google.firebase.firestore.ListenerRegistration>()
    private var locationSubscriptionKey: String? = null
    private var latestRecordedAtMillis = Long.MIN_VALUE
    private val appContext = FirebaseApp.getInstance().applicationContext

    init {
        viewModelScope.launch {
            runCatching {
                var familyId: String? = null
                repeat(2) { attempt ->
                    familyId = repository.currentFamilyIdWithoutCreatingSession()
                    if (familyId != null || attempt == 1) return@repeat
                    kotlinx.coroutines.delay(1_000)
                }
                familyId
            }.onSuccess { familyId ->
                val cachedSession = ParentHistoryCache.lastSession(appContext)
                val recoveredFamilyId = familyId ?: cachedSession?.first
                val cachedChildUid = cachedSession
                    ?.takeIf { it.first == recoveredFamilyId }
                    ?.second
                if (recoveredFamilyId != null) {
                    if (familyId == null && cachedChildUid != null) {
                        _state.value = ParentUiState(
                            loading = false,
                            familyId = recoveredFamilyId,
                            children = listOf(ChildAccount(cachedChildUid, "Dziecko")),
                            selectedChildUid = cachedChildUid,
                            history = ParentHistoryCache.read(appContext, recoveredFamilyId, cachedChildUid)
                        )
                    } else if (cachedChildUid != null) {
                        _state.value = _state.value.copy(
                            familyId = recoveredFamilyId,
                            selectedChildUid = cachedChildUid,
                            history = ParentHistoryCache.read(appContext, recoveredFamilyId, cachedChildUid)
                        )
                    }
                    attach(recoveredFamilyId)
                } else _state.value = ParentUiState(loading = false)
                registerMessagingToken()
            }.onFailure(::setError)
        }
    }

    fun createFamily(phone: String) = viewModelScope.launch {
        _state.value = _state.value.copy(loading = true, error = null)
        runCatching { repository.createFamily(phone) }
            .onSuccess { code ->
                val familyId = repository.currentFamilyId()
                familyId?.let { ParentHistoryCache.rememberSession(appContext, it, _state.value.selectedChildUid) }
                _state.value = _state.value.copy(
                    loading = false,
                    pairingCode = code,
                    familyId = familyId
                )
                if (familyId != null) attach(familyId)
            }
            .onFailure(::setError)
    }

    fun signInParent(email: String, password: String) = viewModelScope.launch {
        _state.value = _state.value.copy(loading = true, error = null)
        runCatching {
            repository.linkOrSignInParent(email, password)
            repository.currentFamilyId()
        }.onSuccess { familyId ->
            val recoveredFamilyId = familyId ?: ParentHistoryCache.lastSession(appContext)?.first
            if (recoveredFamilyId != null) {
                ParentHistoryCache.rememberSession(
                    appContext,
                    recoveredFamilyId,
                    ParentHistoryCache.lastSession(appContext)?.second
                )
                attach(recoveredFamilyId)
            }
            else _state.value = _state.value.copy(loading = false)
        }.onFailure(::setError)
    }

    fun registerParent(email: String, password: String) = viewModelScope.launch {
        _state.value = _state.value.copy(loading = true, error = null)
        runCatching {
            repository.registerParent(email, password)
            repository.currentFamilyId()
        }.onSuccess { familyId ->
            if (familyId != null) {
                ParentHistoryCache.rememberSession(appContext, familyId, _state.value.selectedChildUid)
                attach(familyId)
            }
            else _state.value = _state.value.copy(loading = false)
        }.onFailure(::setError)
    }

    fun createPairingCode() = viewModelScope.launch {
        _state.value = _state.value.copy(error = null)
        runCatching { repository.createPairingCode() }
            .onSuccess { code ->
                _state.value = _state.value.copy(pairingCode = code)
            }
            .onFailure(::setError)
    }

    fun requestCall() = viewModelScope.launch {
        val target = _state.value.selectedChildUid ?: return@launch
        runCatching { repository.sendCallRequest(target) }
            .onFailure(::setError)
    }

    suspend fun requestLocationBurst() {
        val target = _state.value.selectedChildUid ?: return
        runCatching { repository.requestLocationBurst(target) }
            .onFailure { Log.w("ParentViewModel", "Nie udało się wymusić częstej lokalizacji", it) }
    }

    fun adjustCallVolume(delta: Int) = viewModelScope.launch {
        val target = _state.value.selectedChildUid ?: return@launch
        runCatching { repository.requestCallVolume(target, delta) }
            .onFailure { Log.w("ParentViewModel", "Nie udało się zmienić głośności rozmowy", it) }
    }

    fun startAudioMonitor(onSessionCreated: (String) -> Unit) = viewModelScope.launch {
        val target = _state.value.selectedChildUid ?: return@launch
        runCatching { repository.requestAudioMonitor(target) }
            .onSuccess(onSessionCreated)
            .onFailure { Log.w("ParentViewModel", "Nie udało się uruchomić interkomu danych", it) }
    }

    fun stopAudioMonitor(sessionId: String) = viewModelScope.launch {
        runCatching { repository.stopAudioMonitor(sessionId) }
            .onFailure { Log.w("ParentViewModel", "Nie udało się zatrzymać interkomu danych", it) }
    }

    fun addFlag(name: String, latitude: Double, longitude: Double, radius: Double) =
        viewModelScope.launch {
            val familyId = _state.value.familyId ?: return@launch
            runCatching {
                repository.addFlag(familyId, name, latitude, longitude, radius)
            }.onFailure(::setError)
        }

    fun updateFlag(flag: PlaceFlag, name: String, radius: Double) = viewModelScope.launch {
        val familyId = _state.value.familyId ?: return@launch
        runCatching {
            repository.updateFlag(familyId, flag.id, name, flag.latitude, flag.longitude, radius)
        }.onFailure(::setError)
    }

    fun deleteFlag(flag: PlaceFlag) = viewModelScope.launch {
        val familyId = _state.value.familyId ?: return@launch
        runCatching { repository.deleteFlag(familyId, flag.id) }.onFailure(::setError)
    }

    fun moveFlag(flag: PlaceFlag, latitude: Double, longitude: Double) = viewModelScope.launch {
        val familyId = _state.value.familyId ?: return@launch
        runCatching { repository.updateFlagLocation(familyId, flag.id, latitude, longitude) }
            .onFailure(::setError)
    }

    fun selectChild(childUid: String) {
        val familyId = _state.value.familyId ?: return
        _state.value = _state.value.copy(selectedChildUid = childUid)
        ParentHistoryCache.rememberSession(appContext, familyId, childUid)
        attachLocation(familyId, childUid)
    }

    private fun attach(familyId: String) {
        listeners.forEach { it.remove() }
        listeners.clear()
        locationListeners.forEach { it.remove() }
        locationListeners.clear()
        locationSubscriptionKey = null
        _state.value = _state.value.copy(loading = false, familyId = familyId)
        listeners += repository.observeChildren(familyId) { children ->
            val visibleChildren = children.filterNot { it.name.equals("auto", true) }
            if (visibleChildren.isEmpty()) {
                // Firestore can briefly emit an empty children snapshot while
                // the session is reconnecting. Do not destroy the cached
                // route/history in that window; the next snapshot will attach
                // the selected device again.
                if (_state.value.history.isEmpty()) {
                    locationListeners.forEach { it.remove() }
                    locationListeners.clear()
                    locationSubscriptionKey = null
                    latestRecordedAtMillis = Long.MIN_VALUE
                    _state.value = _state.value.copy(
                        children = emptyList(),
                        selectedChildUid = null,
                        latest = null
                    )
                }
                return@observeChildren
            }
            val selected = _state.value.selectedChildUid
            val nextSelected = when {
                visibleChildren.isEmpty() -> null
                selected != null && visibleChildren.any { it.uid == selected } -> selected
                else -> visibleChildren.first().uid
            }
            _state.value = _state.value.copy(
                children = visibleChildren,
                selectedChildUid = nextSelected
            )
            ParentHistoryCache.rememberSession(appContext, familyId, nextSelected)
            attachLocation(familyId, nextSelected)
        }
        listeners += repository.observeFlags(familyId) {
            _state.value = _state.value.copy(flags = it)
        }
        listeners += repository.observeSafetyEvents(familyId) {
            _state.value = _state.value.copy(safetyEvents = it)
        }
        listeners += repository.observeLocationProfile(familyId) {
            _state.value = _state.value.copy(locationProfile = it)
        }
    }

    /** Called from the battery/accuracy slider in the parent settings screen. */
    fun setLocationProfile(profile: LocationProfile) = viewModelScope.launch {
        val familyId = _state.value.familyId ?: return@launch
        // Reflect the choice immediately; the Firestore listener above will
        // confirm it once the write round-trips.
        _state.value = _state.value.copy(locationProfile = profile)
        runCatching { repository.setLocationProfile(familyId, profile) }
            .onFailure { Log.w("ParentViewModel", "Nie udało się zmienić profilu lokalizacji", it) }
    }

    private fun attachLocation(familyId: String, childUid: String?) {
        val subscriptionKey = "$familyId:${childUid.orEmpty()}"
        if (subscriptionKey == locationSubscriptionKey && locationListeners.isNotEmpty()) return

        locationListeners.forEach { it.remove() }
        locationListeners.clear()
        locationSubscriptionKey = subscriptionKey
        latestRecordedAtMillis = Long.MIN_VALUE
        val cachedHistory = ParentHistoryCache.read(appContext, familyId, childUid)
        val historyToShow = cachedHistory.ifEmpty { _state.value.history }
        _state.value = _state.value.copy(latest = null, history = historyToShow)
        locationListeners += repository.observeLatest(familyId, childUid) {
            if (it == null) return@observeLatest
            val receivedAt = it.recordedAt.toDate().time
            if (receivedAt < latestRecordedAtMillis) return@observeLatest
            latestRecordedAtMillis = receivedAt
            _state.value = _state.value.copy(latest = it)
        }
        locationListeners += repository.observeHistory(familyId, childUid) {
            if (it.isEmpty() && _state.value.history.isNotEmpty()) return@observeHistory
            ParentHistoryCache.write(appContext, familyId, childUid, it)
            val persistedHistory = ParentHistoryCache.read(appContext, familyId, childUid)
            _state.value = _state.value.copy(history = persistedHistory)
        }
    }

    private fun registerMessagingToken() = viewModelScope.launch {
        runCatching {
            val token = withTimeoutOrNull(10_000) {
                FirebaseMessaging.getInstance().token.await()
            } ?: return@runCatching
            repository.registerFcmToken(token, "parent")
        }
    }

    private fun setError(error: Throwable) {
        _state.value = _state.value.copy(
            loading = false,
            error = error.message ?: "Nieznany błąd"
        )
    }

    override fun onCleared() {
        listeners.forEach { it.remove() }
        locationListeners.forEach { it.remove() }
    }
}
