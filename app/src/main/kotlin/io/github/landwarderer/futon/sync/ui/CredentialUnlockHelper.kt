package io.github.landwarderer.futon.sync.ui

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Integrates BiometricPrompt (Fingerprint, Face, and Device PIN/Pattern/Password)
 * for app-level confirmation of sensitive vault actions.
 */
object CredentialUnlockHelper {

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
			cont.resume(false)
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
