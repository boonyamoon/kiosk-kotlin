package com.pos.kiosk.core.storage

import android.content.Context
import com.pos.kiosk.core.common.AppResult
import com.pos.kiosk.data.remote.KioskApi
import com.pos.kiosk.data.remote.dto.TokenRefreshDto
import com.pos.kiosk.core.network.ApiEnvelope
import com.pos.kiosk.data.repository.AuthRepositoryImpl
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

/** The store on a real DataStore file; only the Android Keystore is faked. */
class KioskCredentialStoreTest {
    private val cipher = mockk<TokenCipher> {
        every { encrypt(any()) } answers { "sealed:" + firstArg<String>() }
        every { decrypt(any()) } answers { firstArg<String>().removePrefix("sealed:") }
    }
    private val store = KioskCredentialStore(context, cipher)

    private fun credentials(token: String) = KioskCredentials(token, 2_000, 1_000, "t-1", "K01", "Kiosk 1", "biz-1", "branch-1")

    @Before
    fun setUp() = runBlocking { store.clear() }

    @Test
    fun `a saved pairing is read back`() = runBlocking {
        store.save(credentials("first"))

        assertEquals(credentials("first"), KioskCredentialStore(context, cipher).load())
    }

    @Test
    fun `a token that can't be decrypted once is tried again`() = runBlocking {
        store.save(credentials("first"))
        val flaky = mockk<TokenCipher> { every { decrypt(any()) } returnsMany listOf(null, "first") }
        val restarted = KioskCredentialStore(context, flaky)

        assertNull(restarted.load())
        assertEquals(credentials("first"), restarted.load())
    }

    @Test
    fun `a token refresh that finishes after an unpair does not pair the kiosk again`() = runBlocking {
        store.save(credentials("old"))
        val answer = CompletableDeferred<ApiEnvelope<TokenRefreshDto>>()
        val asked = CompletableDeferred<Unit>()
        val api = mockk<KioskApi> {
            coEvery { refreshToken() } coAnswers {
                asked.complete(Unit)
                answer.await()
            }
        }
        val auth = AuthRepositoryImpl(mockk(), api, store, Json)
        val refresh = async { auth.refreshToken() }
        asked.await()

        auth.forgetPairing()
        answer.complete(ApiEnvelope(data = TokenRefreshDto(kioskToken = "new", kioskTokenExpiresAt = "2027-01-01T00:00:00Z")))

        assertEquals(AppResult.Success(Unit), refresh.await())
        assertNull(store.load())
        assertNull(store.cachedToken)
        assertNull(KioskCredentialStore(context, cipher).load())
    }

    @Test
    fun `a refresh replaces the token it was made with`() = runBlocking {
        store.save(credentials("old"))
        val api = mockk<KioskApi> {
            coEvery { refreshToken() } returns ApiEnvelope(data = TokenRefreshDto(kioskToken = "new", kioskTokenExpiresAt = "2027-01-01T00:00:00Z"))
        }

        AuthRepositoryImpl(mockk(), api, store, Json).refreshToken()

        assertEquals("new", store.cachedToken)
    }

    private companion object {
        // One directory for the whole class: the DataStore delegate keeps the first file it was given.
        val directory = Files.createTempDirectory("kiosk-store").toFile().apply { deleteOnExit() }
        val context: Context = mockk {
            every { applicationContext } returns this@mockk
            every { filesDir } returns directory
        }
    }
}
