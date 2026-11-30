package com.pos.kiosk.feature.setup

import com.pos.kiosk.core.common.AppError
import com.pos.kiosk.core.common.AppResult
import com.pos.kiosk.domain.model.KioskAccess
import com.pos.kiosk.domain.model.KioskBranch
import com.pos.kiosk.domain.model.KioskTerminalOption
import com.pos.kiosk.domain.model.PairedTerminal
import com.pos.kiosk.domain.model.StaffSession
import com.pos.kiosk.domain.repository.AuthRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SetupViewModelTest {
    private val auth = mockk<AuthRepository>()

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `sign in with empty fields shows a hint and never calls the backend`() = runTest {
        val viewModel = SetupViewModel(auth)

        viewModel.onEvent(SetupEvent.Login)

        assertTrue(viewModel.state.value.missingCredentials)
        coVerify(exactly = 0) { auth.staffLogin(any(), any()) }

        viewModel.onEvent(SetupEvent.EmailChanged("staff@meedee.co"))
        assertFalse(viewModel.state.value.missingCredentials)
    }

    @Test
    fun `successful sign in moves to branch selection and clears the password`() = runTest {
        val staff = StaffSession("staff-token", "staff@meedee.co")
        coEvery { auth.staffLogin("staff@meedee.co", "secret") } returns AppResult.Success(staff)
        coEvery { auth.kioskAccess(staff) } returns AppResult.Success(KioskAccess(listOf(KioskBranch("b-1", "สาขาสยาม", "Mee Dee Cafe")), deniedByPermission = false))
        val viewModel = SetupViewModel(auth)

        viewModel.onEvent(SetupEvent.EmailChanged("staff@meedee.co"))
        viewModel.onEvent(SetupEvent.PasswordChanged("secret"))
        viewModel.onEvent(SetupEvent.Login)

        val state = viewModel.state.value
        assertEquals(SetupStep.BRANCH, state.step)
        assertEquals("", state.password)
        assertEquals(1, state.branches.size)
    }

    @Test
    fun `tapping a branch only selects it and Continue loads its kiosk terminals`() = runTest {
        val staff = StaffSession("staff-token", "staff@meedee.co")
        val rama9 = KioskBranch("b-1", "พระราม 9", "MeeD Cafe")
        val hq = KioskBranch("b-2", "Headquarters", "Salon")
        coEvery { auth.staffLogin(any(), any()) } returns AppResult.Success(staff)
        coEvery { auth.kioskAccess(staff) } returns AppResult.Success(KioskAccess(listOf(rama9, hq), deniedByPermission = false))
        coEvery { auth.kioskTerminals(staff, "b-2") } returns AppResult.Success(emptyList())
        val viewModel = SetupViewModel(auth)
        viewModel.onEvent(SetupEvent.EmailChanged("staff@meedee.co"))
        viewModel.onEvent(SetupEvent.PasswordChanged("secret"))
        viewModel.onEvent(SetupEvent.Login)

        assertEquals(null, viewModel.state.value.selectedBranch)
        viewModel.onEvent(SetupEvent.ConfirmBranch)
        assertEquals(SetupStep.BRANCH, viewModel.state.value.step)

        viewModel.onEvent(SetupEvent.SelectBranch(hq))
        assertEquals(SetupStep.BRANCH, viewModel.state.value.step)
        coVerify(exactly = 0) { auth.kioskTerminals(any(), any()) }

        viewModel.onEvent(SetupEvent.ConfirmBranch)
        assertEquals(SetupStep.TERMINAL, viewModel.state.value.step)
        assertEquals(hq, viewModel.state.value.selectedBranch)
    }

    @Test
    fun `a single branch is preselected`() = runTest {
        val staff = StaffSession("staff-token", "staff@meedee.co")
        val only = KioskBranch("b-1", "พระราม 9", "MeeD Cafe")
        coEvery { auth.staffLogin(any(), any()) } returns AppResult.Success(staff)
        coEvery { auth.kioskAccess(staff) } returns AppResult.Success(KioskAccess(listOf(only), deniedByPermission = false))
        val viewModel = SetupViewModel(auth)

        viewModel.onEvent(SetupEvent.EmailChanged("staff@meedee.co"))
        viewModel.onEvent(SetupEvent.PasswordChanged("secret"))
        viewModel.onEvent(SetupEvent.Login)

        assertEquals(only, viewModel.state.value.selectedBranch)
    }

    @Test
    fun `account without any store goes to the no-business screen`() = runTest {
        val staff = StaffSession("staff-token", "nobody@meedee.co")
        coEvery { auth.staffLogin(any(), any()) } returns AppResult.Success(staff)
        coEvery { auth.kioskAccess(staff) } returns AppResult.Success(KioskAccess(emptyList(), deniedByPermission = false))
        val viewModel = SetupViewModel(auth)

        viewModel.onEvent(SetupEvent.EmailChanged("nobody@meedee.co"))
        viewModel.onEvent(SetupEvent.PasswordChanged("secret"))
        viewModel.onEvent(SetupEvent.Login)

        assertEquals(SetupStep.NO_BUSINESS, viewModel.state.value.step)
        assertEquals("", viewModel.state.value.password)
    }

    @Test
    fun `store without kiosk permission goes to the no-permission screen`() = runTest {
        val staff = StaffSession("staff-token", "cashier@meedee.co")
        coEvery { auth.staffLogin(any(), any()) } returns AppResult.Success(staff)
        coEvery { auth.kioskAccess(staff) } returns AppResult.Success(KioskAccess(emptyList(), deniedByPermission = true))
        val viewModel = SetupViewModel(auth)

        viewModel.onEvent(SetupEvent.EmailChanged("cashier@meedee.co"))
        viewModel.onEvent(SetupEvent.PasswordChanged("secret"))
        viewModel.onEvent(SetupEvent.Login)

        assertEquals(SetupStep.NO_KIOSK_PERMISSION, viewModel.state.value.step)
    }

    @Test
    fun `sign out returns to the login form keeping the email`() = runTest {
        val staff = StaffSession("staff-token", "nobody@meedee.co")
        coEvery { auth.staffLogin(any(), any()) } returns AppResult.Success(staff)
        coEvery { auth.kioskAccess(staff) } returns AppResult.Success(KioskAccess(emptyList(), deniedByPermission = false))
        val viewModel = SetupViewModel(auth)
        viewModel.onEvent(SetupEvent.EmailChanged("nobody@meedee.co"))
        viewModel.onEvent(SetupEvent.PasswordChanged("secret"))
        viewModel.onEvent(SetupEvent.Login)

        viewModel.onEvent(SetupEvent.SignOut)

        assertEquals(SetupStep.LOGIN, viewModel.state.value.step)
        assertEquals("nobody@meedee.co", viewModel.state.value.email)
        assertEquals("", viewModel.state.value.password)
    }

    private val staff = StaffSession("staff-token", "staff@meedee.co")
    private val branch = KioskBranch("b-1", "พระราม 9", "MeeD Cafe")

    private fun terminal(id: String, isPaired: Boolean = false, assignedToMe: Boolean = false, isThisDevice: Boolean = false) =
        KioskTerminalOption(id, id.uppercase(), id, isPaired, if (isPaired) "Tab" else null, assignedToMe, isThisDevice)

    /** Signed in and on the terminal step, with the server answering [lists] in turn. */
    private fun onTerminalStep(vararg lists: List<KioskTerminalOption>): SetupViewModel {
        coEvery { auth.staffLogin(any(), any()) } returns AppResult.Success(staff)
        coEvery { auth.kioskAccess(staff) } returns AppResult.Success(KioskAccess(listOf(branch), deniedByPermission = false))
        coEvery { auth.kioskTerminals(staff, "b-1") } returnsMany lists.map { AppResult.Success(it) }
        return SetupViewModel(auth).apply {
            onEvent(SetupEvent.EmailChanged("staff@meedee.co"))
            onEvent(SetupEvent.PasswordChanged("secret"))
            onEvent(SetupEvent.Login)
            onEvent(SetupEvent.ConfirmBranch)
            onEvent(SetupEvent.DeviceNameChanged("Lobby"))
        }
    }

    private val paired = PairedTerminal("t-1", "K1", "Kiosk", "biz-1", "b-1")

    @Test
    fun `a terminal reserved for the account is picked already`() = runTest {
        coEvery { auth.pair(any(), any(), any(), any(), any()) } returns AppResult.Success(paired)
        val viewModel = onTerminalStep(listOf(terminal("mine", assignedToMe = true)))

        assertEquals("mine", viewModel.state.value.selectedTerminalId)
        assertTrue(viewModel.state.value.hasReservedTerminal)
        viewModel.onEvent(SetupEvent.Pair)

        coVerify { auth.pair(staff, "b-1", "mine", "Lobby", false) }
    }

    @Test
    fun `automatic asks to take a terminal over only when the screen shows that none is free`() = runTest {
        coEvery { auth.pair(any(), any(), any(), any(), any()) } returns AppResult.Success(paired)
        val viewModel = onTerminalStep(listOf(terminal("a", isPaired = true), terminal("b", isPaired = true)))

        assertTrue(viewModel.state.value.takesOver)
        viewModel.onEvent(SetupEvent.Pair)

        coVerify { auth.pair(staff, "b-1", null, "Lobby", true) }
    }

    @Test
    fun `nothing is taken over while a terminal is free or already this device's`() = runTest {
        coEvery { auth.pair(any(), any(), any(), any(), any()) } returns AppResult.Success(paired)

        listOf(terminal("free"), terminal("own", isPaired = true, isThisDevice = true)).forEach { available ->
            val viewModel = onTerminalStep(listOf(terminal("busy", isPaired = true), available))
            assertFalse(viewModel.state.value.takesOver)
            viewModel.onEvent(SetupEvent.Pair)
        }

        coVerify(exactly = 2) { auth.pair(staff, "b-1", null, "Lobby", false) }
    }

    @Test
    fun `when the last free terminal goes, the list reloads and warns before a second try takes one over`() = runTest {
        coEvery { auth.pair(any(), any(), any(), any(), false) } returns AppResult.Failure(AppError.NoKioskTerminal)
        coEvery { auth.pair(any(), any(), any(), any(), true) } returns AppResult.Success(paired)
        val viewModel = onTerminalStep(listOf(terminal("a")), listOf(terminal("a", isPaired = true)))

        viewModel.onEvent(SetupEvent.Pair)

        assertTrue(viewModel.state.value.takesOver)
        assertNull(viewModel.state.value.error)

        viewModel.onEvent(SetupEvent.Pair)

        coVerify(exactly = 1) { auth.pair(staff, "b-1", null, "Lobby", true) }
    }

    @Test
    fun `a refused takeover keeps its error`() = runTest {
        coEvery { auth.pair(any(), any(), any(), any(), any()) } returns AppResult.Failure(AppError.NoKioskTerminal)
        val busy = listOf(terminal("a", isPaired = true))
        val viewModel = onTerminalStep(busy, busy)

        viewModel.onEvent(SetupEvent.Pair)

        assertEquals(AppError.NoKioskTerminal, viewModel.state.value.error)
    }

    @Test
    fun `a terminal taken meanwhile reloads the list and says why`() = runTest {
        coEvery { auth.pair(any(), any(), any(), any(), any()) } returns AppResult.Failure(AppError.TerminalTaken)
        val viewModel = onTerminalStep(listOf(terminal("a"), terminal("b")), listOf(terminal("a", isPaired = true), terminal("b")))
        viewModel.onEvent(SetupEvent.SelectTerminal("a"))

        viewModel.onEvent(SetupEvent.Pair)

        val state = viewModel.state.value
        assertEquals(AppError.TerminalTaken, state.error)
        assertEquals(null, state.selectedTerminalId)
        assertFalse(state.terminals.first { it.id == "a" }.isAvailable)
    }

    @Test
    fun `setup shown again after pairing starts from an empty sign-in`() = runTest {
        coEvery { auth.pair(any(), any(), any(), any(), any()) } returns AppResult.Success(paired)
        val viewModel = onTerminalStep(listOf(terminal("a")))
        viewModel.onEvent(SetupEvent.Pair)

        viewModel.onEvent(SetupEvent.Shown)

        val state = viewModel.state.value
        assertEquals(SetupStep.LOGIN, state.step)
        assertEquals("", state.email)
        assertTrue(state.terminals.isEmpty())
    }

    @Test
    fun `the screen coming back in the middle of setup changes nothing`() = runTest {
        val viewModel = onTerminalStep(listOf(terminal("a")))

        viewModel.onEvent(SetupEvent.Shown)

        assertEquals(SetupStep.TERMINAL, viewModel.state.value.step)
    }

    @Test
    fun `wrong password stays on the login step with an error`() = runTest {
        coEvery { auth.staffLogin(any(), any()) } returns AppResult.Failure(AppError.InvalidCredentials)
        val viewModel = SetupViewModel(auth)

        viewModel.onEvent(SetupEvent.EmailChanged("staff@meedee.co"))
        viewModel.onEvent(SetupEvent.PasswordChanged("wrong"))
        viewModel.onEvent(SetupEvent.Login)

        assertEquals(SetupStep.LOGIN, viewModel.state.value.step)
        assertEquals(AppError.InvalidCredentials, viewModel.state.value.error)
    }
}
