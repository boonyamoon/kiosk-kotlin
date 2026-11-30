package com.pos.kiosk.feature.payment

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.pos.kiosk.core.common.AppError
import com.pos.kiosk.core.common.AppResult
import com.pos.kiosk.core.common.Clock
import com.pos.kiosk.core.common.getOrNull
import com.pos.kiosk.domain.model.PaymentMethod
import com.pos.kiosk.domain.repository.ConfigRepository
import com.pos.kiosk.domain.repository.OrderRepository
import com.pos.kiosk.domain.repository.OrderSessionRepository
import com.pos.kiosk.domain.repository.PaymentRepository
import com.pos.kiosk.domain.usecase.ObservePaymentStatusUseCase
import com.pos.kiosk.domain.usecase.PromptPayProgress
import com.pos.kiosk.navigation.KioskRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/** UNCONFIRMED: the order can't be confirmed as paid or cancelled, so the customer is told to see staff. */
enum class PromptPayPhase { CREATING, SHOWING, EXPIRED, WORKING, UNCONFIRMED }

data class PromptPayUiState(
    val phase: PromptPayPhase = PromptPayPhase.CREATING,
    val qr: ImageBitmap? = null,
    val amount: Double = 0.0,
    val error: AppError? = null,
    /** "Pay at the counter instead" is paying cash: not offered when the branch turned cash off for its kiosks. */
    val payAtCounterAllowed: Boolean = true,
    /** The queue number (or order number) staff can find this order by. */
    val orderNumber: String? = null,
)

sealed interface PromptPayEffect {
    data class Completed(val orderId: String) : PromptPayEffect
    data object BackToCart : PromptPayEffect
    data object Abandoned : PromptPayEffect
}

@HiltViewModel
class PromptPayViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val payments: PaymentRepository,
    private val orders: OrderRepository,
    private val session: OrderSessionRepository,
    private val observePayment: ObservePaymentStatusUseCase,
    private val clock: Clock,
    private val qrDecoder: QrDecoder,
    configRepository: ConfigRepository,
) : ViewModel() {

    private val orderId = savedStateHandle.toRoute<KioskRoute.PromptPay>().orderId

    private val _state = MutableStateFlow(
        PromptPayUiState(
            payAtCounterAllowed = configRepository.config.value?.cashEnabled ?: true,
            orderNumber = session.session.value.placedOrder?.takeIf { it.orderId == orderId }?.let { it.queueNumber ?: it.orderNumber },
        ),
    )
    val state: StateFlow<PromptPayUiState> = _state.asStateFlow()

    /** Ticks every second while a QR is shown; kept apart from [state] so only the countdown text recomposes. */
    private val _secondsLeft = MutableStateFlow(0L)
    val secondsLeft: StateFlow<Long> = _secondsLeft.asStateFlow()

    private val _effects = Channel<PromptPayEffect>(Channel.BUFFERED)
    val effects = _effects.receiveAsFlow()

    private var watchJob: Job? = null
    private var abandonJob: Job? = null
    private var actionJob: Job? = null

    init {
        createQr()
    }

    fun newQr() = createQr()

    fun payAtCounter() {
        if (!_state.value.payAtCounterAllowed) return
        runAction {
            when (val result = orders.payAtCounter(orderId)) {
                is AppResult.Success -> {
                    markPayingAtCounter()
                    complete()
                }
                is AppResult.Failure -> settle(result.error)
            }
        }
    }

    /** Customer backs out: cancel the QR and the HELD order, keep the cart so they can change it. */
    fun cancelOrder() = runAction {
        payments.cancelPending(orderId)
        when (val result = orders.cancel(orderId)) {
            is AppResult.Success -> backToCart()
            is AppResult.Failure -> settle(result.error)
        }
    }

    /** From the "can't confirm" screen: ask again now instead of waiting for the next try. */
    fun checkAgain() = runAction { release() }

    /** From the "can't confirm" screen: staff have taken over, the kiosk goes back to its first screen. */
    fun leave() {
        if (_state.value.phase != PromptPayPhase.UNCONFIRMED || actionJob?.isActive == true) return
        abandonJob?.cancel()
        _effects.trySend(PromptPayEffect.Abandoned)
    }

    private fun createQr() = runAction(PromptPayPhase.CREATING) {
        when (val result = payments.createPromptPay(orderId)) {
            is AppResult.Success -> {
                val charge = result.data
                val bitmap = qrDecoder.decode(charge.qrImageBase64)
                // The gateway keeps a QR valid for a long time; a shared kiosk waits only so long for it. A payment
                // arriving after the pending charge was cancelled is refunded by the server.
                val waitUntil = minOf(charge.expiresAtMillis, clock.nowMillis() + QR_WAIT_LIMIT_MS)
                _secondsLeft.value = secondsUntil(waitUntil)
                _state.update { it.copy(phase = PromptPayPhase.SHOWING, qr = bitmap, amount = charge.amount, error = null) }
                watch(waitUntil)
            }
            is AppResult.Failure -> settle(result.error)
        }
    }

    private fun watch(expiresAtMillis: Long) {
        watchJob?.cancel()
        abandonJob?.cancel()
        watchJob = viewModelScope.launch {
            val countdown = launch {
                while (isActive) {
                    _secondsLeft.value = secondsUntil(expiresAtMillis)
                    delay(1_000)
                }
            }
            observePayment(orderId, expiresAtMillis).collect { progress ->
                when (progress) {
                    PromptPayProgress.Waiting -> Unit
                    PromptPayProgress.Paid -> {
                        complete()
                        countdown.cancel()
                    }
                    PromptPayProgress.Expired -> {
                        countdown.cancel()
                        // No buttons until it is known whether the money arrived at the last moment.
                        _state.update { it.copy(phase = PromptPayPhase.WORKING, qr = null) }
                        payments.cancelPending(orderId)
                        settle(error = null)
                    }
                }
            }
        }
    }

    /**
     * The QR ran out, or something the kiosk asked for didn't happen. The error alone can't say where the order
     * stands (a refusal can mean "already paid" or "already cancelled", and a lost response means it may have
     * worked), so ask: paid completes, closed goes back to the cart, anything else offers the choices again.
     */
    private suspend fun settle(error: AppError?) {
        if (error == AppError.AlreadyPaid) return complete()
        when (orderStanding()) {
            OrderStanding.PAID -> complete()
            OrderStanding.CLOSED -> backToCart()
            OrderStanding.OPEN, OrderStanding.UNKNOWN -> showExpired(error)
        }
    }

    /**
     * Gives the order up and frees the kiosk, but only once the order is cancelled or known to be closed. A paid one
     * is completed instead; when neither can be established the customer is told, rather than silently reset.
     */
    private suspend fun release() {
        val result = orders.cancel(orderId)
        if (result !is AppResult.Failure) return abandon()
        if (result.error == AppError.AlreadyPaid) return complete()
        when (orderStanding()) {
            OrderStanding.PAID -> complete()
            OrderStanding.CLOSED -> abandon()
            OrderStanding.OPEN, OrderStanding.UNKNOWN -> showUnconfirmed(result.error)
        }
    }

    private suspend fun orderStanding(): OrderStanding {
        val payment = payments.status(orderId).getOrNull() ?: return OrderStanding.UNKNOWN
        return when {
            payment.paid -> OrderStanding.PAID
            payment.isHeld -> OrderStanding.OPEN
            else -> OrderStanding.CLOSED
        }
    }

    private suspend fun complete() = _effects.send(PromptPayEffect.Completed(orderId))

    private suspend fun abandon() = _effects.send(PromptPayEffect.Abandoned)

    private suspend fun backToCart() {
        session.clearCheckout()
        _effects.send(PromptPayEffect.BackToCart)
    }

    /** Cash is now due: the success screen must say so even before (or without) the receipt. */
    private fun markPayingAtCounter() {
        val order = session.session.value.placedOrder?.takeIf { it.orderId == orderId } ?: return
        session.setPlacedOrder(order.copy(paymentMethod = PaymentMethod.CASH))
    }

    private fun showExpired(error: AppError?) {
        _state.update { it.copy(phase = PromptPayPhase.EXPIRED, qr = null, error = error) }
        startAbandonTimer()
    }

    private fun showUnconfirmed(error: AppError) {
        _state.update { it.copy(phase = PromptPayPhase.UNCONFIRMED, qr = null, error = error) }
        startAbandonTimer()
    }

    /** Nobody pressed anything for a minute: release the order. Every button cancels this. */
    private fun startAbandonTimer() {
        abandonJob?.cancel()
        abandonJob = viewModelScope.launch {
            delay(ABANDON_AFTER_MS)
            runAction { release() }
        }
    }

    /**
     * One server action at a time: a double tap on "new QR" (or a tap while the first QR is still
     * being created) must not create a second charge for the same order.
     */
    private fun runAction(phase: PromptPayPhase = PromptPayPhase.WORKING, block: suspend () -> Unit) {
        if (actionJob?.isActive == true) return
        watchJob?.cancel()
        abandonJob?.cancel()
        actionJob = viewModelScope.launch {
            _state.update { it.copy(phase = phase, error = null) }
            block()
        }
    }

    private fun secondsUntil(millis: Long): Long = ((millis - clock.nowMillis()) / 1000).coerceAtLeast(0)

    private enum class OrderStanding { PAID, OPEN, CLOSED, UNKNOWN }

    private companion object {
        const val ABANDON_AFTER_MS = 60_000L
        const val QR_WAIT_LIMIT_MS = 5 * 60_000L
    }
}
