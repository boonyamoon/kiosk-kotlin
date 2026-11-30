package com.pos.kiosk.feature.attract

import com.pos.kiosk.core.common.AppError
import com.pos.kiosk.core.common.AppResult
import com.pos.kiosk.core.session.IdleTimeoutController
import com.pos.kiosk.domain.model.KioskConfig
import com.pos.kiosk.domain.repository.ConfigRepository
import com.pos.kiosk.domain.repository.MenuRepository
import com.pos.kiosk.domain.usecase.RefreshKioskTokenUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AttractViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val config = mockk<ConfigRepository> {
        every { config } returns MutableStateFlow<KioskConfig?>(null)
        coEvery { refresh() } returns AppResult.Failure(AppError.Network)
    }
    private val menu = mockk<MenuRepository> {
        every { isStale() } returns true
        coEvery { categories(any()) } returns AppResult.Success(emptyList())
        coEvery { products(any()) } returns AppResult.Success(emptyList())
    }
    private val refreshToken = mockk<RefreshKioskTokenUseCase> { coEvery { this@mockk.invoke(any()) } returns AppResult.Success(Unit) }

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel() = AttractViewModel(
        config, menu, mockk(relaxed = true), refreshToken, IdleTimeoutController(), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
    )

    @Test
    fun `an idle first screen keeps reloading what is stale`() = runTest(dispatcher) {
        val viewModel = viewModel()
        val screen = launch { viewModel.keepFresh() }

        advanceTimeBy(3 * 60_000L + 1_000)
        screen.cancel()

        coVerify(atLeast = 3) { config.refresh() }
    }

    @Test
    fun `a reload still running is not started again`() = runTest(dispatcher) {
        coEvery { refreshToken.invoke(any()) } coAnswers {
            delay(30_000)
            AppResult.Success(Unit)
        }
        val viewModel = viewModel()

        viewModel.refreshIfStale()
        viewModel.refreshIfStale()
        runCurrent()

        coVerify(exactly = 1) { refreshToken.invoke(any()) }
    }
}
