package com.rjnr.pocketnode.ui.screens.auth

import com.rjnr.pocketnode.ui.util.UiMessage
import com.rjnr.pocketnode.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rjnr.pocketnode.data.auth.AuthManager
import com.rjnr.pocketnode.data.auth.PinManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

internal enum class PinChangeStep { CURRENT, NEW, CONFIRM }
internal data class PinChangeState(
    val step: PinChangeStep = PinChangeStep.CURRENT,
    val digits: String = "",
    val busy: Boolean = false,
    val message: UiMessage? = null,
    val needsUnlock: Boolean = false,
)

@HiltViewModel
class PinChangeViewModel @Inject constructor(private val pins: PinManager, private val auth: AuthManager) : ViewModel() {
    private val state = MutableStateFlow(PinChangeState())
    internal val uiState = state.asStateFlow()
    private var authorization: PinManager.ChangeAuthorization? = null
    private var candidate: CharArray? = null

    init {
        viewModelScope.onEachReauthLock {
            clearCandidate()
            state.value = PinChangeState(busy = state.value.busy,
                message = UiMessage.Resource(R.string.pin_change_unlock_and_enter_your_current))
        }
    }

    internal fun digit(digit: Char) {
        val current = state.value
        if (current.busy || current.needsUnlock || digit !in '0'..'9' || current.digits.length >= PinManager.PIN_LENGTH) return
        val digits = current.digits + digit
        state.value = current.copy(digits = digits, message = null)
        if (digits.length == PinManager.PIN_LENGTH) submit(digits)
    }

    internal fun deleteDigit() {
        if (!state.value.busy && !state.value.needsUnlock) state.update { it.copy(digits = it.digits.dropLast(1)) }
    }

    private fun submit(digits: String) {
        val lock = ReauthLockEvents.locks.value
        val generation = auth.sessionGeneration()
        when (state.value.step) {
            PinChangeStep.CURRENT -> {
                state.update { it.copy(busy = true, digits = "") }
                viewModelScope.launch {
                    val pin = digits.toCharArray()
                    val proof = try { withContext(Dispatchers.Default) { pins.authorizeChange(pin, auth, generation) } }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                    finally { pin.fill('\u0000') }
                    if (lock != ReauthLockEvents.locks.value ||
                        (proof != null && !auth.isSessionCurrent(proof.generation)) ||
                        (proof == null && auth.sessionGeneration() != generation)
                    ) {
                        clearCandidate()
                        state.value = PinChangeState(message = UiMessage.Resource(R.string.pin_change_unlock_and_start_again))
                    } else if (proof == null) {
                        state.value = PinChangeState(message = if (pins.isLockedOut())
                            UiMessage.Resource(R.string.pin_change_pin_attempts_are_locked_wait)
                            else UiMessage.Plural(R.plurals.pin_change_current_pin_could_not_be, pins.getRemainingAttempts()))
                    } else {
                        authorization = proof
                        state.value = PinChangeState(step = PinChangeStep.NEW)
                    }
                }
            }
            PinChangeStep.NEW -> {
                candidate?.fill('\u0000')
                candidate = digits.toCharArray()
                state.value = PinChangeState(step = PinChangeStep.CONFIRM)
            }
            PinChangeStep.CONFIRM -> {
                val proof = authorization
                val pin = digits.toCharArray()
                if (proof == null || candidate?.contentEquals(pin) != true) {
                    pin.fill('\u0000')
                    state.update { it.copy(digits = "", message = UiMessage.Resource(R.string.pin_change_pins_do_not_match_try)) }
                    return
                }
                state.update { it.copy(busy = true, digits = "") }
                viewModelScope.launch {
                    val result = try { withContext(Dispatchers.Default) { pins.changePin(proof, pin) } }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { PinManager.ChangeResult.REJECTED }
                    finally { pin.fill('\u0000') }
                    clearCandidate()
                    // The claim advances generation once. Any further revocation invalidates UI
                    // completion too, even if it did not emit a navigation lock event.
                    if (lock != ReauthLockEvents.locks.value ||
                        (result != PinManager.ChangeResult.REJECTED && auth.sessionGeneration() != proof.generation + 1)
                    ) {
                        state.value = PinChangeState(message = UiMessage.Resource(R.string.pin_change_change_interrupted_unlock_and_start))
                        return@launch
                    }
                    state.value = when (result) {
                        PinManager.ChangeResult.CHANGED -> PinChangeState(needsUnlock = true,
                            message = UiMessage.Resource(R.string.pin_change_pin_changed_unlock_with_your))
                        PinManager.ChangeResult.FAILED_RESTORED -> PinChangeState(needsUnlock = true,
                            message = UiMessage.Resource(R.string.pin_change_pin_change_could_not_be))
                        PinManager.ChangeResult.FAILED_UNCERTAIN -> PinChangeState(needsUnlock = true,
                            message = UiMessage.Resource(R.string.pin_change_pin_storage_could_not_be))
                        PinManager.ChangeResult.REJECTED -> PinChangeState(message = UiMessage.Resource(R.string.pin_change_change_was_not_authorized_unlock))
                    }
                }
            }
        }
    }

    private fun clearCandidate() {
        candidate?.fill('\u0000')
        candidate = null
        authorization = null
    }

    override fun onCleared() { clearCandidate() }
}
