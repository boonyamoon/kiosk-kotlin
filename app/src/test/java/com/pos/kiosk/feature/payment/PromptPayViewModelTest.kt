package com.pos.kiosk.feature.payment

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.pos.kiosk.core.common.AppError
import com.pos.kiosk.core.common.AppResult
import com.pos.kiosk.data.repository.InMemoryOrderSessionRepository
import com.pos.kiosk.domain.model.KioskConfig
import com.pos.kiosk.domain.model.PaymentMethod
import com.pos.kiosk.domain.model.PaymentState
import com.pos.kiosk.domain.model.PlacedOrder
import com.pos.kiosk.domain.model.PromptPayCharge
import com.pos.kiosk.domain.repository.ConfigRepository
import com.pos.kiosk.domain.repository.OrderRepository
import com.pos.kiosk.domain.repository.PaymentRepository
import com.pos.kiosk.domain.usecase.ObservePaymentStatusUseCase
import com.pos.kiosk.navigation.KioskRoute
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import kotlin.reflect.KClass

@OptIn(ExperimentalCoroutinesApi::class)
class PromptPayViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val payments = mockk<PaymentRepository>()
    private val orders = mockk<OrderRepository>()
    private val configState = MutableStateFlow<KioskConfig?>(null)
    private val configRepository = mockk<ConfigRepository> { every { config } returns configState }
    private val session = InMemoryOrderSessionRepository()
    private val created = mutableListOf<PromptPayViewModel>()

    /** What GET payment/status answers right now. */
    private var status: AppResult<PaymentState> = held

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        // toRoute() decodes through an android Bundle, which is only a stub in JVM unit tests.
        mockkStatic(NAV_ROUTE_FACADE)
        every { any<SavedStateHandle>().toRoute(any<KClass<KioskRoute.PromptPay>>(), any()) } returns KioskRoute.PromptPay("order-1")
        coEvery { payments.status("order-1") } answers { status }
        coEvery { payments.cancelPending("order-1") } returns AppResult.Success(Unit)
        coEvery { orders.cancel("order-1") } returns AppResult.Success(Unit)
        session.setPlacedOrder(PlacedOrder("order-1", "KS-1", "Q001", 50.0, PaymentMethod.PROMPTPAY, false))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkStatic(NAV_ROUTE_FACADE)
    }

    /** The screen's timers can repeat for as long as it is up: close it before runTest drains the scheduler. */
    private fun promptPayTest(body: suspend TestScope.() -> Unit) = runTest(dispatcher) {
        try {
            body()
        } finally {
            created.forEach { it.viewModelScope.cancel() }
        }
    }

    private fun TestScope.viewModel() = PromptPayViewModel(
        savedStateHandle = SavedStateHandle(),
        payments = payments,
        orders = orders,
        session = session,
        observePayment = ObservePaymentStatusUseCase(payments) { testScheduler.currentTime },
        clock = { testScheduler.currentTime },
        qrDecoder = { null },
        configRepository = configRepository,
    ).also { created += it }

    private fun TestScope.effectsOf(viewModel: PromptPayViewModel): List<PromptPayEffect> {
        val effects = mutableListOf<PromptPayEffect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.effects.collect { effects += it } }
        return effects
    }

    private fun qrExpiresAt(millis: Long) {
        coEvery { payments.createPromptPay("order-1") } returns AppResult.Success(PromptPayCharge("order-1", 50.0, "qr", millis))
    }

    @Test
    fun `taps while a QR is being created never create a second charge`() = promptPayTest {
        // The gateway is slow and then fails, so the screen ends in EXPIRED (no polling loop left running).
        coEvery { payments.createPromptPay("order-1") } coAnswers {
            delay(1_000)
            AppResult.Failure(AppError.Network)
        }
        val viewModel = viewModel()
        runCurrent() // init starts creating the first QR

        viewModel.newQr()
        viewModel.newQr()
        viewModel.payAtCounter()
        advanceTimeBy(1_100)

        coVerify(exactly = 1) { payments.createPromptPay("order-1") }
        coVerify(exactly = 0) { orders.payAtCounter(any()) }
        assertEquals(PromptPayPhase.EXPIRED, viewModel.state.value.phase)

        // Once the first attempt has finished, "new QR" works again.
        viewModel.newQr()
        advanceTimeBy(1_100)
        coVerify(exactly = 2) { payments.createPromptPay("order-1") }
    }

    @Test
    fun `no pay-at-counter fallback when the branch turned cash off`() = promptPayTest {
        configState.value = mockk<KioskConfig> { every { cashEnabled } returns false }
        coEvery { payments.createPromptPay("order-1") } returns AppResult.Failure(AppError.Network)
        val viewModel = viewModel()
        runCurrent()

        assertFalse(viewModel.state.value.payAtCounterAllowed)
        viewModel.payAtCounter()
        runCurrent()

        coVerify(exactly = 0) { orders.payAtCounter(any()) }
    }

    @Test
    fun `a QR that could not be created still lets the kiosk move on`() = promptPayTest {
        coEvery { payments.createPromptPay("order-1") } returns AppResult.Failure(AppError.Network)
        val viewModel = viewModel()
        val effects = effectsOf(viewModel)

        advanceTimeBy(61_000)

        assertEquals(listOf(PromptPayEffect.Abandoned), effects)
    }

    @Test
    fun `an order cancelled on the server returns the customer to the cart`() = promptPayTest {
        coEvery { payments.createPromptPay("order-1") } returns AppResult.Failure(AppError.Server("ORDER_NOT_PAYABLE", null))
        status = cancelled
        session.checkoutAttemptFor("cart")
        val viewModel = viewModel()
        val effects = effectsOf(viewModel)

        runCurrent()

        assertEquals(listOf(PromptPayEffect.BackToCart), effects)
        assertNull(session.session.value.checkout)
    }

    @Test
    fun `cancelling an order that was just paid completes it`() = promptPayTest {
        qrExpiresAt(600_000)
        coEvery { orders.cancel("order-1") } returns AppResult.Failure(AppError.OrderInKitchen)
        val viewModel = viewModel()
        val effects = effectsOf(viewModel)
        runCurrent()

        status = paid
        viewModel.cancelOrder()
        runCurrent()

        assertEquals(listOf(PromptPayEffect.Completed("order-1")), effects)
    }

    @Test
    fun `an order paid just as the QR expired is not thrown away`() = promptPayTest {
        qrExpiresAt(10_000)
        status = AppResult.Failure(AppError.Network)
        coEvery { payments.cancelPending("order-1") } answers {
            status = paid // the network is back, and the payment had gone through
            AppResult.Success(Unit)
        }
        val viewModel = viewModel()
        val effects = effectsOf(viewModel)

        advanceTimeBy(80_000)

        assertEquals(listOf(PromptPayEffect.Completed("order-1")), effects)
    }

    @Test
    fun `a paid order is completed when giving it up is refused`() = promptPayTest {
        coEvery { payments.createPromptPay("order-1") } returns AppResult.Failure(AppError.Network)
        status = AppResult.Failure(AppError.Network)
        coEvery { orders.cancel("order-1") } returns AppResult.Failure(AppError.Server("ORDER_NOT_CANCELLABLE", null))
        val viewModel = viewModel()
        val effects = effectsOf(viewModel)
        runCurrent()

        status = paid
        advanceTimeBy(61_000)

        assertEquals(listOf(PromptPayEffect.Completed("order-1")), effects)
    }

    @Test
    fun `the QR is not waited on for longer than the kiosk limit`() = promptPayTest {
        qrExpiresAt(15 * 60_000L)
        val viewModel = viewModel()

        advanceTimeBy(5 * 60_000L + 5_000)

        assertEquals(PromptPayPhase.EXPIRED, viewModel.state.value.phase)
        coVerify { payments.cancelPending("order-1") }
    }

    @Test
    fun `choosing to pay at the counter marks the order as cash`() = promptPayTest {
        qrExpiresAt(600_000)
        coEvery { orders.payAtCounter("order-1") } returns AppResult.Success(Unit)
        val viewModel = viewModel()
        val effects = effectsOf(viewModel)
        runCurrent()

        viewModel.payAtCounter()
        runCurrent()

        assertEquals(listOf(PromptPayEffect.Completed("order-1")), effects)
        assertEquals(PaymentMethod.CASH, session.session.value.placedOrder?.paymentMethod)
    }

    /** Offline from the start: no QR, and neither cancelling nor asking about the order gets through. */
    private fun offline() {
        coEvery { payments.createPromptPay("order-1") } returns AppResult.Failure(AppError.Network)
        coEvery { orders.cancel("order-1") } returns AppResult.Failure(AppError.Network)
        status = AppResult.Failure(AppError.Network)
    }

    @Test
    fun `when nothing can be confirmed the screen says so instead of resetting`() = promptPayTest {
        offline()
        val viewModel = viewModel()
        val effects = effectsOf(viewModel)

        advanceTimeBy(61_000)

        assertEquals(PromptPayPhase.UNCONFIRMED, viewModel.state.value.phase)
        assertEquals("Q001", viewModel.state.value.orderNumber)
        assertEquals(emptyList<PromptPayEffect>(), effects)

        status = paid
        viewModel.checkAgain()
        runCurrent()

        assertEquals(listOf(PromptPayEffect.Completed("order-1")), effects)
    }

    @Test
    fun `the unconfirmed screen keeps trying on its own`() = promptPayTest {
        offline()
        val viewModel = viewModel()
        val effects = effectsOf(viewModel)
        advanceTimeBy(61_000)

        status = cancelled
        advanceTimeBy(61_000)

        assertEquals(listOf(PromptPayEffect.Abandoned), effects)
    }

    @Test
    fun `staff can leave the unconfirmed screen`() = promptPayTest {
        offline()
        val viewModel = viewModel()
        val effects = effectsOf(viewModel)
        advanceTimeBy(61_000)

        viewModel.leave()
        runCurrent()

        assertEquals(listOf(PromptPayEffect.Abandoned), effects)
    }

    private companion object {
        val held: AppResult<PaymentState> = AppResult.Success(PaymentState(paid = false, orderStatus = "HELD", paymentStatus = "PENDING"))
        val paid: AppResult<PaymentState> = AppResult.Success(PaymentState(paid = true, orderStatus = "COMPLETED", paymentStatus = "COMPLETED"))
        val cancelled: AppResult<PaymentState> = AppResult.Success(PaymentState(paid = false, orderStatus = "CANCELLED", paymentStatus = null))
    }
}

private const val NAV_ROUTE_FACADE = "androidx.navigation.SavedStateHandleKt"
