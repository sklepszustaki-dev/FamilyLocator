package pl.familylocator.child

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import pl.familylocator.shared.FirebaseRepository

data class ChildUiState(
    val loading: Boolean = true,
    val paired: Boolean = false,
    val childName: String = "",
    val showPairingForm: Boolean = false,
    val error: String? = null,
    val safetyStatus: String? = null
)

class ChildViewModel(
    private val repository: FirebaseRepository = FirebaseRepository()
) : ViewModel() {
    private val _state = MutableStateFlow(ChildUiState())
    val state = _state.asStateFlow()

    init {
        viewModelScope.launch {
            runCatching {
                repository.ensureSignedIn()
                repository.currentFamilyId()
            }.onSuccess { familyId ->
                _state.value = ChildUiState(loading = false, paired = familyId != null)
                registerMessagingToken()
            }.onFailure(::setError)
        }
    }

    fun pair(code: String, name: String) = viewModelScope.launch {
        _state.value = _state.value.copy(loading = true, error = null)
        runCatching { repository.pairChild(code, name) }
            .onSuccess {
                _state.value = ChildUiState(
                    loading = false,
                    paired = true,
                    childName = name,
                    showPairingForm = false
                )
                registerMessagingToken()
            }
            .onFailure(::setError)
    }

    fun showPairingForm() {
        _state.value = _state.value.copy(showPairingForm = true, error = null)
    }

    fun hidePairingForm() {
        _state.value = _state.value.copy(showPairingForm = false, error = null)
    }

    fun sendCheckIn() = viewModelScope.launch {
        _state.value = _state.value.copy(safetyStatus = "Wysyłanie meldunku…", error = null)
        runCatching { repository.sendSafetyEvent("CHECK_IN") }
            .onSuccess { _state.value = _state.value.copy(safetyStatus = "Meldunek wysłany do rodzica.") }
            .onFailure {
                _state.value = _state.value.copy(
                    safetyStatus = null,
                    error = it.message ?: "Nie udało się wysłać meldunku."
                )
            }
    }

    private fun registerMessagingToken() = viewModelScope.launch {
        runCatching {
            val token = withTimeoutOrNull(10_000) {
                FirebaseMessaging.getInstance().token.await()
            } ?: return@runCatching
            repository.registerFcmToken(token, "child")
        }
    }

    private fun setError(error: Throwable) {
        _state.value = _state.value.copy(
            loading = false,
            error = error.message ?: "Nieznany błąd"
        )
    }
}
