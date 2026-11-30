package com.pos.kiosk.data.repository

import com.pos.kiosk.BuildConfig
import com.pos.kiosk.core.common.AppError
import com.pos.kiosk.core.common.AppResult
import com.pos.kiosk.core.common.map
import com.pos.kiosk.core.network.apiCall
import com.pos.kiosk.core.storage.KioskCredentialStore
import com.pos.kiosk.core.storage.KioskCredentials
import com.pos.kiosk.data.remote.AuthApi
import com.pos.kiosk.data.remote.KioskApi
import com.pos.kiosk.data.remote.dto.AdminUnlockRequestDto
import com.pos.kiosk.data.remote.dto.PairRequestDto
import com.pos.kiosk.data.remote.dto.StaffLoginRequestDto
import com.pos.kiosk.data.remote.parseIsoMillis
import com.pos.kiosk.domain.model.KioskAccess
import com.pos.kiosk.domain.model.KioskBranch
import com.pos.kiosk.domain.model.KioskTerminalOption
import com.pos.kiosk.domain.model.PairedTerminal
import com.pos.kiosk.domain.model.StaffSession
import com.pos.kiosk.domain.repository.AuthRepository
import com.pos.kiosk.domain.repository.TokenLifetime
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

@Singleton
class AuthRepositoryImpl @Inject constructor(
    private val authApi: AuthApi,
    private val kioskApi: KioskApi,
    private val credentialStore: KioskCredentialStore,
    private val json: Json,
) : AuthRepository {

    override suspend fun staffLogin(email: String, password: String): AppResult<StaffSession> = try {
        val response = authApi.login(StaffLoginRequestDto(email.trim(), password))
        AppResult.Success(StaffSession(accessToken = response.accessToken, email = email.trim()))
    } catch (e: CancellationException) {
        throw e
    } catch (e: HttpException) {
        AppResult.Failure(if (e.code() == 401 || e.code() == 400) AppError.InvalidCredentials else AppError.Server(null, e.message()))
    } catch (e: IOException) {
        AppResult.Failure(AppError.Network)
    } catch (e: Exception) {
        // A 200 that isn't ours (a captive portal's page, say) fails to parse.
        AppResult.Failure(AppError.Server(null, e.message))
    }

    override suspend fun kioskAccess(staff: StaffSession): AppResult<KioskAccess> =
        apiCall(json) { authApi.accessSnapshot(staff.bearer()) }.map { snapshot ->
            val activeBranchIds = snapshot.assignments.filter { it.isActive != false }.map { it.branchId.lowercase() }.toSet()
            val businesses = snapshot.businesses.associateBy { it.id }
            val branches = snapshot.branches
                .filter { it.id.lowercase() in activeBranchIds }
                .map {
                    val business = businesses[it.businessId]
                    KioskBranch(
                        id = it.id,
                        name = it.branchName ?: it.id,
                        businessName = business?.businessName,
                        imageUrl = it.heroImageUrl?.takeIf(String::isNotBlank) ?: business?.logoUrl?.takeIf(String::isNotBlank),
                    )
                }
                .sortedWith(compareBy({ it.businessName.orEmpty() }, { it.name }))
            KioskAccess(branches = branches, deniedByPermission = snapshot.platformFiltered)
        }

    override suspend fun kioskTerminals(staff: StaffSession, branchId: String): AppResult<List<KioskTerminalOption>> =
        apiCall(json) { authApi.kioskTerminals(staff.bearer(), branchId, credentialStore.deviceInstallId()) }.map { terminals ->
            terminals.map {
                KioskTerminalOption(
                    id = it.terminalId,
                    code = it.terminalCode,
                    name = it.terminalName,
                    isPaired = it.isPaired,
                    pairedDeviceName = it.deviceName,
                    assignedToMe = it.assignedToMe,
                    isThisDevice = it.isThisDevice,
                )
            }
        }

    override suspend fun pair(
        staff: StaffSession,
        branchId: String,
        terminalId: String?,
        deviceName: String,
        allowTakeover: Boolean,
    ): AppResult<PairedTerminal> = reportingStorageErrors {
        val request = PairRequestDto(
            branchId = branchId,
            deviceInstallId = credentialStore.deviceInstallId(),
            deviceName = deviceName.trim(),
            appVersion = BuildConfig.VERSION_NAME,
            terminalId = terminalId,
            allowTakeover = allowTakeover,
        )
        val result = apiCall(json) { authApi.pair(staff.bearer(), request) }
        if (result !is AppResult.Success) return result as AppResult.Failure
        val paired = result.data
        credentialStore.save(
            KioskCredentials(
                token = paired.kioskToken,
                tokenExpiresAtMillis = parseIsoMillis(paired.kioskTokenExpiresAt),
                tokenIssuedAtMillis = System.currentTimeMillis(),
                terminalId = paired.terminalId,
                terminalCode = paired.terminalCode,
                terminalName = paired.terminalName,
                businessId = paired.businessId,
                branchId = paired.branchId,
            ),
        )
        return AppResult.Success(
            PairedTerminal(paired.terminalId, paired.terminalCode, paired.terminalName, paired.businessId, paired.branchId),
        )
    }

    override suspend fun pairedTerminal(): PairedTerminal? = credentialStore.load()?.let {
        PairedTerminal(it.terminalId, it.terminalCode, it.terminalName, it.businessId, it.branchId)
    }

    override suspend fun tokenLifetime(): TokenLifetime? =
        credentialStore.load()?.let { TokenLifetime(it.tokenIssuedAtMillis, it.tokenExpiresAtMillis) }

    override suspend fun refreshToken(): AppResult<Unit> = reportingStorageErrors {
        val current = credentialStore.load() ?: return AppResult.Failure(AppError.TerminalRevoked)
        return apiCall(json) { kioskApi.refreshToken() }.map { refreshed ->
            credentialStore.replace(
                expectedToken = current.token,
                credentials = current.copy(
                    token = refreshed.kioskToken,
                    tokenExpiresAtMillis = parseIsoMillis(refreshed.kioskTokenExpiresAt),
                    tokenIssuedAtMillis = System.currentTimeMillis(),
                ),
            )
        }
    }

    override suspend fun unpair() {
        // Sent first, while the token is still there to authorise it. A failure doesn't keep the kiosk paired: the
        // terminal then stays taken until pos-web frees it, or this device (its install id is kept) pairs again.
        try {
            apiCall(json) { kioskApi.unpair() }
        } finally {
            // Also when staff leave the admin menu while the request is still out.
            withContext(NonCancellable) { forgetPairing() }
        }
    }

    override suspend fun forgetPairing() = credentialStore.clear()

    override suspend fun unlockAdmin(pin: String): AppResult<String> =
        apiCall(json) { kioskApi.unlockAdmin(AdminUnlockRequestDto(pin)) }.map { it.staffName }

    /** The credential store can fail (full disk, a broken Keystore): report that rather than crash the kiosk. */
    private inline fun <T> reportingStorageErrors(block: () -> AppResult<T>): AppResult<T> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppResult.Failure(AppError.Server(null, e.message))
    }

    private fun StaffSession.bearer() = "Bearer $accessToken"
}
