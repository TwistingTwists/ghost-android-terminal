package dev.local.ghostterm.link

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.annotation.RequiresApi
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/** Only the foreground Link UI owns an unlocked identity. Each call gets its own copy. */
internal class LinkAccess(private val seed: ByteArray, val biometric: Boolean = false) : AutoCloseable {
    val recorder = LinkRecorder()
    private var closed = false
    private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val lifetime = LinkLifetime(
        open = { LinkNative.call(seed, "", "open", "", -1, -1).toLong() },
        release = { LinkNative.call(ByteArray(32), "", "close", "", -1, -1, it) },
        schedule = { task, delay -> handler.postDelayed(task, delay) },
        cancel = { handler.removeCallbacks(it) },
    )
    private val route = kotlinx.coroutines.flow.MutableStateFlow<Long?>(0L)
    fun observeRoute(): kotlinx.coroutines.flow.StateFlow<Long?> = route
    fun networkKind(kind: NetworkKind) = recorder.network(kind)
    fun addressesChanged() {
        recorder.event(LinkEvent.AddressChanged)
        networkChanged()
    }

    fun updateRoute(handle: Long?) {
        if (route.value == handle) return
        recorder.event(LinkEvent.RouteChanged)
        recorder.network(if (handle == null) NetworkKind.Offline else NetworkKind.Unknown)
        route.value = handle
        networkChanged()
    }
    init { require(seed.size == 32) }

    fun call(ticket: String, operation: String, argument: String, data: Int = -1, control: Int = -1): String {
        return lifetime.useConnection { owner ->
            val copy = synchronized(this) {
                check(!closed)
                seed.copyOf()
            }
            val transferring = operation in listOf("upload", "file-image", "file-put", "file-get")
            if (transferring) recorder.transfer(true)
            try {
                LinkNative.call(copy, ticket, operation, argument, data, control, owner)
            } finally {
                if (transferring) recorder.transfer(false)
                copy.fill(0)
            }
        }
    }

    fun networkChanged() = lifetime.ifOpen {
        LinkNative.call(ByteArray(32), "", "network", "", -1, -1, it)
    }

    @Synchronized override fun close() {
        closed = true
        recorder.clear()
        lifetime.close()
        seed.fill(0)
    }
}

internal enum class LockAction { Open, Enable, Disable }

internal fun biometricAvailable(context: Context) = Build.VERSION.SDK_INT >= 30 &&
    context.getSystemService(BiometricManager::class.java)
        .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS

@RequiresApi(30)
private fun biometricKey(create: Boolean): SecretKey {
    val alias = "ghost.biometric.v1"
    if (!create) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: throw KeyPermanentlyInvalidatedException()
    }
    val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setUserAuthenticationRequired(true)
        .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        .setInvalidatedByBiometricEnrollment(true)
        .build()
    return KeyGenerator.getInstance("AES", "AndroidKeyStore").run { init(spec); generateKey() }
}

@RequiresApi(30)
internal suspend fun authorize(context: Context, vault: Vault, action: LockAction): LinkAccess {
    val enabling = action == LockAction.Enable
    val current = if (enabling) vault.secret() else vault.envelope()
    try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        if (enabling) cipher.init(Cipher.ENCRYPT_MODE, biometricKey(true))
        else cipher.init(Cipher.DECRYPT_MODE, biometricKey(false), GCMParameterSpec(128, current, 0, 12))
        val approved = prompt(context, cipher, when (action) {
            LockAction.Enable -> "Protect Ghost Link"
            LockAction.Disable -> "Turn off biometric lock"
            LockAction.Open -> "Unlock Ghost Link"
        })
        check(approved === cipher)
        if (enabling) {
            val wrapped = approved.iv + approved.doFinal(current)
            vault.replaceDevice(current, wrapped)
            return LinkAccess(current.copyOf(), biometric = true)
        }
        val seed = approved.doFinal(current, 12, current.size - 12)
        if (action == LockAction.Disable) vault.replaceDevice(current, seed)
        return LinkAccess(seed, biometric = action != LockAction.Disable)
    } finally {
        current.fill(0)
    }
}

@RequiresApi(30)
private suspend fun prompt(context: Context, cipher: Cipher, title: String): Cipher =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        val prompt = BiometricPrompt.Builder(context)
            .setTitle(title)
            .setSubtitle("Approve access to paired computers")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton("Cancel", context.mainExecutor) { _, _ ->
                if (continuation.isActive) continuation.resumeWithException(AccessDenied("Cancelled"))
            }.build()
        prompt.authenticate(BiometricPrompt.CryptoObject(cipher), signal, context.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (!continuation.isActive) return
                    val approved = result.cryptoObject?.cipher
                    if (approved == null) continuation.resumeWithException(AccessDenied("Approval failed"))
                    else continuation.resume(approved)
                }
                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    if (continuation.isActive) continuation.resumeWithException(AccessDenied(message.toString()))
                }
            })
    }

internal class AccessDenied(message: String) : Exception(message)
