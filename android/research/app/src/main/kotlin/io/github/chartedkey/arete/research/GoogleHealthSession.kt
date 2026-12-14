package io.github.chartedkey.arete.research

import android.accounts.Account
import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.AccountRef
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Play services manages its own consent and token cache. ARETE keeps only the current grant in memory. */
internal class GoogleHealthSession(private val context: Context) : HealthCredentials {
    private class Session(val owner: AccountRef, val grant: HealthGrant, val account: Account?, val manual: Boolean)
    private var active: Session? = null
    val owner get() = active?.owner
    val scopes get() = active?.grant?.scopes.orEmpty()
    val diagnostic get() = active?.manual == true
    val available get() = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

    override fun current(): HealthGrant? = active?.grant

    fun request(scopes: Set<HealthScope>, account: Account? = null): AuthorizationRequest =
        AuthorizationRequest.builder().setRequestedScopes(scopes.map { Scope(it.wire) })
            .setOptOutIncludingGrantedScopes(true)
            .apply { account?.let(::setAccount) }
            .build()

    suspend fun install(result: AuthorizationResult, selected: Account?): AccountRef {
        val token = result.accessToken ?: throw HealthFailure(401)
        val permissions = HealthScope.entries.filter { it.wire in result.grantedScopes.orEmpty() }.toSet()
        require(permissions.any { it != HealthScope.SETTINGS })
        return install(HealthGrant(token, permissions), result.toGoogleSignInAccount()?.account ?: selected, false)
    }

    suspend fun installDiagnostic(token: String): AccountRef =
        install(HealthGrant(token.trim(), emptySet(), diagnostic = true), null, true)

    private suspend fun install(grant: HealthGrant, account: Account?, manual: Boolean): AccountRef {
        val owner = resolve(grant)
        active = Session(owner, grant, account, manual)
        return owner
    }

    private suspend fun resolve(grant: HealthGrant): AccountRef {
        val id = GoogleHealthApi(this).identity(grant)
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

    override suspend fun refresh(rejected: HealthGrant): HealthGrant? {
        val previous = active ?: return null
        if (previous.grant !== rejected) return null
        active = null
        if (previous.manual || !available) return null
        val client = Identity.getAuthorizationClient(context)
        return try {
            client.clearToken(ClearTokenRequest.builder().setToken(rejected.bearer).build()).awaitTask()
            val result = client.authorize(request(rejected.scopes, previous.account)).awaitTask()
            if (result.hasResolution()) return null
            val scopes = HealthScope.entries.filter { it.wire in result.grantedScopes.orEmpty() }.toSet()
            val renewed = HealthGrant(result.accessToken ?: return null, scopes)
            if (resolve(renewed) != previous.owner) return null
            if (active != null) return null
            active = Session(previous.owner, renewed, result.toGoogleSignInAccount()?.account ?: previous.account, false)
            renewed
        } catch (_: com.google.android.gms.common.api.ApiException) {
            null
        } catch (_: java.io.IOException) {
            null
        }
    }

    fun clear(owner: AccountRef?) {
        if (active?.owner == owner) active = null
    }

    suspend fun revoke(owner: AccountRef?) {
        val current = active?.takeIf { it.owner == owner && !it.manual } ?: throw HealthFailure(401)
        val account = current.account ?: throw HealthFailure(409)
        Identity.getAuthorizationClient(context).revokeAccess(RevokeAccessRequest.builder()
            .setAccount(account).setScopes(current.grant.scopes.map { Scope(it.wire) }).build()).awaitTask()
        clear(owner)
    }
}

internal suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        if (task.isCanceled) continuation.cancel()
        else if (task.isSuccessful) continuation.resume(task.result)
        else continuation.resumeWithException(task.exception ?: IllegalStateException("Android authorization failed"))
    }
}
