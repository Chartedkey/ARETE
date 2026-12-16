package io.github.chartedkey.arete.research

import android.accounts.Account
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.AccountRef
import java.io.IOException
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal val googleHealthDataScopes = setOf(HealthScope.METRICS, HealthScope.SLEEP, HealthScope.ACTIVITY)

internal enum class GoogleAccess {
    NO_SELECTION, RESTORING, ACTIVE, DIAGNOSTIC, CONSENT_REQUIRED, ACCOUNT_CHANGED,
    TEMPORARY_FAILURE, PLAY_SERVICES_UNAVAILABLE, STORAGE_ERROR,
}

// Only these categories may reach the report. Never include provider messages or account details.
internal enum class GoogleAccessIssue(val label: String) {
    PLAY_UNAVAILABLE("Google Play services недоступны"),
    PLAY_NETWORK("Нет связи с Google Play services"),
    PLAY_AUTH("Ошибка получения доступа через Google Play services"),
    PLAY_TIMEOUT("Google Play services не ответили вовремя"),
    IDENTITY_NETWORK("Нет связи с сервисом проверки владельца Google Health"),
    IDENTITY_TIMEOUT("Истекло время проверки владельца Google Health"),
    IDENTITY_LIMIT("Лимит запросов проверки владельца Google Health"),
    IDENTITY_SERVICE("Сервис проверки владельца Google Health недоступен"),
    IDENTITY_RESPONSE("Не удалось проверить ответ Google Health"),
    STORAGE("Не удалось сохранить состояние подключения"),
    UNKNOWN("Не удалось восстановить доступ Google Health"),
}

internal class GoogleAuthorization(val account: Account, val scopes: Set<HealthScope>, val expected: GoogleHealthAccount? = null) {
    init { require(account.type == "com.google" && account.name.isNotBlank()) }
}

internal interface GoogleAuthorizationClient {
    val available: Boolean
    /** null means that a user interaction is needed. */
    suspend fun silent(account: Account, scopes: Set<HealthScope>): HealthGrant?
    suspend fun clear(grant: HealthGrant)
    suspend fun revoke(binding: GoogleHealthAccount)
}

private class PlayGoogleAuthorization(private val context: Context) : GoogleAuthorizationClient {
    private val client get() = Identity.getAuthorizationClient(context)
    override val available get() = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

    override suspend fun silent(account: Account, scopes: Set<HealthScope>): HealthGrant? {
        val result = client.authorize(googleAuthorizationRequest(account, scopes)).awaitTask()
        return if (result.hasResolution()) null else result.healthGrant(account)
    }

    override suspend fun clear(grant: HealthGrant) {
        client.clearToken(ClearTokenRequest.builder().setToken(grant.bearer).build()).awaitTask()
    }

    override suspend fun revoke(binding: GoogleHealthAccount) {
        client.revokeAccess(RevokeAccessRequest.builder().setAccount(binding.account)
            .setScopes(binding.scopes.map { Scope(it.wire) }).build()).awaitTask()
    }
}

internal fun googleAuthorizationRequest(account: Account, scopes: Set<HealthScope>): AuthorizationRequest =
    AuthorizationRequest.builder().setAccount(account).setRequestedScopes(scopes.map { Scope(it.wire) })
        .setOptOutIncludingGrantedScopes(true).build()

internal fun AuthorizationResult.healthGrant(requested: Account): HealthGrant {
    val returned = toGoogleSignInAccount()?.account
    if (returned != null && returned != requested) throw GoogleOwnerMismatch()
    val scopes = HealthScope.entries.filter { it.wire in grantedScopes.orEmpty() }.toSet()
    if (scopes.none { it != HealthScope.SETTINGS }) throw HealthFailure(401, reason = HealthReason.AUTH_REQUIRED)
    return HealthGrant(accessToken ?: throw HealthFailure(401, reason = HealthReason.AUTH_REQUIRED), scopes)
}

internal class GoogleOwnerMismatch : IllegalStateException("Google Health identity mismatch")

/** The sync lock serializes account changes, restore, and API work. Grants live only in this process. */
internal class GoogleHealthSession(
    context: Context,
    private val google: GoogleAuthorizationClient = PlayGoogleAuthorization(context),
    private val resolveOwner: suspend (HealthGrant) -> AccountRef = ::googleHealthOwner,
) : HealthCredentials {
    private class Session(val owner: AccountRef, val grant: HealthGrant, val binding: GoogleHealthAccount?)
    @Volatile private var active: Session? = null
    private val status = MutableStateFlow(GoogleAccess.NO_SELECTION)
    val access = status.asStateFlow()
    @Volatile var issue: GoogleAccessIssue? = null
        private set
    val owner get() = active?.owner
    val scopes get() = active?.grant?.scopes.orEmpty()
    val diagnostic get() = active?.grant?.diagnostic == true
    val available get() = google.available

    override fun current(): HealthGrant? = active?.grant
    suspend fun verify(grant: HealthGrant): AccountRef = resolveOwner(grant)

    fun activate(owner: AccountRef, grant: HealthGrant, binding: GoogleHealthAccount?) {
        check(if (grant.diagnostic) binding == null else binding?.owner == owner)
        active = Session(owner, grant, binding)
        issue = null
        status.value = if (grant.diagnostic) GoogleAccess.DIAGNOSTIC else GoogleAccess.ACTIVE
    }

    fun report(result: GoogleAccess, problem: GoogleAccessIssue? = null): GoogleAccess {
        issue = problem
        status.value = result
        return result
    }

    suspend fun restore(binding: GoogleHealthAccount, commit: suspend () -> Unit): GoogleAccess {
        report(GoogleAccess.RESTORING)
        return authorize(binding, commit = commit)?.let { GoogleAccess.ACTIVE } ?: access.value
    }

    override suspend fun refresh(rejected: HealthGrant): HealthGrant? {
        val previous = active ?: return null
        if (previous.grant !== rejected) return null
        active = null
        val binding = previous.binding ?: run {
            report(GoogleAccess.NO_SELECTION)
            return null
        }
        report(GoogleAccess.RESTORING)
        val renewed = authorize(binding, rejected)
        if (renewed == null && access.value in setOf(GoogleAccess.TEMPORARY_FAILURE, GoogleAccess.PLAY_SERVICES_UNAVAILABLE)) {
            throw HealthFailure(503, reason = HealthReason.NETWORK)
        }
        return renewed
    }

    private suspend fun authorize(binding: GoogleHealthAccount, rejected: HealthGrant? = null,
                                  commit: suspend () -> Unit = {}): HealthGrant? {
        if (!available) {
            report(GoogleAccess.PLAY_SERVICES_UNAVAILABLE, GoogleAccessIssue.PLAY_UNAVAILABLE)
            return null
        }
        var checkingIdentity = false
        return try {
            val renewed = withTimeoutOrNull(25_000) {
                if (rejected != null) google.clear(rejected)
                val first = requestGrant(binding) ?: return@withTimeoutOrNull null
                try {
                    checkingIdentity = true
                    verifyOwner(binding, first)
                    first
                } catch (failure: HealthFailure) {
                    if (failure.status != 401 || rejected != null) throw failure
                    // A cached token can already be invalid when the process starts.
                    checkingIdentity = false
                    google.clear(first)
                    val retry = requestGrant(binding) ?: return@withTimeoutOrNull null
                    checkingIdentity = true
                    verifyOwner(binding, retry)
                    retry
                }
            }
            if (renewed == null) {
                if (access.value != GoogleAccess.CONSENT_REQUIRED) report(GoogleAccess.TEMPORARY_FAILURE,
                    if (checkingIdentity) GoogleAccessIssue.IDENTITY_TIMEOUT else GoogleAccessIssue.PLAY_TIMEOUT)
                return null
            }
            commit()
            activate(binding.owner, renewed, binding)
            renewed
        } catch (_: GoogleOwnerMismatch) {
            report(GoogleAccess.ACCOUNT_CHANGED)
            null
        } catch (failure: ApiException) {
            when (failure.statusCode) {
                CommonStatusCodes.SIGN_IN_REQUIRED, CommonStatusCodes.RESOLUTION_REQUIRED -> report(GoogleAccess.CONSENT_REQUIRED)
                CommonStatusCodes.INVALID_ACCOUNT -> report(GoogleAccess.ACCOUNT_CHANGED)
                CommonStatusCodes.NETWORK_ERROR -> report(GoogleAccess.TEMPORARY_FAILURE, GoogleAccessIssue.PLAY_NETWORK)
                CommonStatusCodes.TIMEOUT -> report(GoogleAccess.TEMPORARY_FAILURE, GoogleAccessIssue.PLAY_TIMEOUT)
                else -> report(GoogleAccess.TEMPORARY_FAILURE, GoogleAccessIssue.PLAY_AUTH)
            }
            null
        } catch (failure: HealthFailure) {
            val requiresConsent = failure.status in setOf(401, 403)
            if (requiresConsent) report(GoogleAccess.CONSENT_REQUIRED)
            else report(GoogleAccess.TEMPORARY_FAILURE, when {
                !checkingIdentity -> GoogleAccessIssue.PLAY_AUTH
                failure.reason == HealthReason.NETWORK -> GoogleAccessIssue.IDENTITY_NETWORK
                failure.status == 429 -> GoogleAccessIssue.IDENTITY_LIMIT
                failure.status in 500..599 -> GoogleAccessIssue.IDENTITY_SERVICE
                else -> GoogleAccessIssue.IDENTITY_RESPONSE
            })
            if (rejected != null && !requiresConsent) throw failure
            null
        } catch (_: IOException) {
            report(GoogleAccess.TEMPORARY_FAILURE,
                if (checkingIdentity) GoogleAccessIssue.IDENTITY_NETWORK else GoogleAccessIssue.PLAY_NETWORK)
            if (rejected != null) throw HealthFailure(503, reason = HealthReason.NETWORK)
            null
        }
    }

    private suspend fun requestGrant(binding: GoogleHealthAccount): HealthGrant? {
        val grant = google.silent(binding.account, binding.scopes)
        if (grant == null || !grant.scopes.containsAll(binding.scopes)) {
            report(GoogleAccess.CONSENT_REQUIRED)
            return null
        }
        return grant
    }

    private suspend fun verifyOwner(binding: GoogleHealthAccount, grant: HealthGrant) {
        if (grant.diagnostic || resolveOwner(grant) != binding.owner) throw GoogleOwnerMismatch()
    }

    fun requireConsent() {
        if (active == null) return
        val binding = active?.binding
        active = null
        report(if (binding == null) GoogleAccess.NO_SELECTION else GoogleAccess.CONSENT_REQUIRED)
    }

    fun clear(owner: AccountRef?) {
        if (active?.owner == owner) {
            active = null
            report(GoogleAccess.NO_SELECTION)
        }
    }

    suspend fun revoke(binding: GoogleHealthAccount) = google.revoke(binding)
}

private suspend fun googleHealthOwner(grant: HealthGrant): AccountRef {
    val id = GoogleHealthApi(object : HealthCredentials {
        override fun current() = grant
        override suspend fun refresh(rejected: HealthGrant): HealthGrant? = null
    }).identity(grant)
    return withContext(Dispatchers.IO) {
        val alias = "arete.google-health.account"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey(alias, null) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256,
            "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).build())
        }.generateKey()
        val digest = Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(id.encodeToByteArray())
        AccountRef(digest.joinToString("") { "%02x".format(it) })
    }
}

internal suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        if (task.isCanceled) continuation.cancel()
        else if (task.isSuccessful) continuation.resume(task.result)
        else continuation.resumeWithException(task.exception ?: IllegalStateException("Android authorization failed"))
    }
}
