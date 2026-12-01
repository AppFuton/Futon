package io.github.landwarderer.futon.sync.ui

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.credentials.CreatePasswordRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPasswordOption
import androidx.credentials.PasswordCredential
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialException
import androidx.fragment.app.FragmentActivity
import io.github.landwarderer.futon.core.util.ext.printStackTraceDebug
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Integrates Android Credential Manager (Passkey / Password Manager autofill & save)
 * and BiometricPrompt (Fingerprint, Face, and Device PIN/Pattern/Passkey unlock).
 */
object CredentialUnlockHelper {

	data class SavedCredential(
		val email: String,
		val password: String,
	)

	suspend fun savePasswordCredential(
		activity: FragmentActivity,
		email: String,
		password: String,
	) {
		val credentialManager = CredentialManager.create(activity)
		val request = CreatePasswordRequest(id = email, password = password)
		try {
			credentialManager.createCredential(activity, request)
		} catch (e: CreateCredentialException) {
			e.printStackTraceDebug()
		}
	}

	suspend fun requestSavedCredential(activity: FragmentActivity): SavedCredential? {
		val credentialManager = CredentialManager.create(activity)
		val request = GetCredentialRequest(
			credentialOptions = listOf(GetPasswordOption()),
		)
		return try {
			val result = credentialManager.getCredential(activity, request)
			val passwordCred = result.credential as? PasswordCredential ?: return null
			SavedCredential(
				email = passwordCred.id,
				password = passwordCred.password,
			)
		} catch (e: GetCredentialException) {
			e.printStackTraceDebug()
			null
		}
	}

	fun canAuthenticateWithBiometricOrDevice(context: Context): Boolean {
		val manager = BiometricManager.from(context)
		if (manager.canAuthenticate(BIOMETRIC_WEAK or DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS) {
			return true
		}
		val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
		return keyguard?.isDeviceSecure == true
	}

	suspend fun authenticate(
		activity: FragmentActivity,
		title: String,
		subtitle: String,
	): Boolean = suspendCancellableCoroutine { cont ->
		if (!canAuthenticateWithBiometricOrDevice(activity)) {
			cont.resume(true)
			return@suspendCancellableCoroutine
		}
		val executor = ContextCompat.getMainExecutor(activity)
		val prompt = BiometricPrompt(
			activity,
			executor,
			object : BiometricPrompt.AuthenticationCallback() {
				override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
					if (cont.isActive) cont.resume(true)
				}

				override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
					if (cont.isActive) cont.resume(false)
				}
			},
		)
		val infoBuilder = BiometricPrompt.PromptInfo.Builder()
			.setTitle(title)
			.setSubtitle(subtitle)
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
			infoBuilder.setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL)
		} else {
			@Suppress("DEPRECATION")
			infoBuilder.setDeviceCredentialAllowed(true)
		}
		prompt.authenticate(infoBuilder.build())
		cont.invokeOnCancellation { prompt.cancelAuthentication() }
	}
}
