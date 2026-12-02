package io.github.landwarderer.futon.core.network

import android.os.Build
import io.github.landwarderer.futon.core.exceptions.CloudFlareBlockedException
import io.github.landwarderer.futon.core.exceptions.CloudFlareProtectedException
import io.github.landwarderer.futon.core.util.ext.printStackTraceDebug
import okhttp3.Interceptor
import okhttp3.Response
import okio.IOException
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.network.CloudFlareHelper

class CloudFlareInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)

        // Android 6 (SDK 23) has a bug in the implementation of the
        // "International Components for Unicode (ICU)" charset decoder used by "java.nio".
        // The error occurs when reading a stream into a String if the byte sequence
        // is interpreted in a way that causes the ICU decoder to flush its buffer incorrectly,
        // resulting in a negative position in the underlying "ByteBuffer".
        //
        // As a workaround, we need to manually decode the bytes to avoid the ICU "Bad position" bug
        // when running on Android 6.
        val protectionType = if (Build.VERSION.SDK_INT == 23) {
            val legacyDetected = try {
                // Peek up to 512 bytes safely.
                val bodyBytes = response.peekBody(512).bytes()
                val bodyString = String(bodyBytes, Charsets.UTF_8)

                when {
                    // Check for common Cloudflare challenge indicators
                    bodyString.contains("cf-challenge") ||
                        bodyString.contains("ray_id") ||
                        bodyString.contains("jschl_vc") -> {
                        CloudFlareHelper.PROTECTION_CAPTCHA
                    }
                    // Check for access denied/blocked
                    bodyString.contains("cf-error-details") -> {
                        CloudFlareHelper.PROTECTION_BLOCKED
                    }

                    else -> CloudFlareHelper.PROTECTION_NOT_DETECTED
                }
            } catch (e: Exception) {
                e.printStackTraceDebug("CloudFlareInterceptor")
                CloudFlareHelper.PROTECTION_NOT_DETECTED
            }
            if (legacyDetected != CloudFlareHelper.PROTECTION_NOT_DETECTED) {
                legacyDetected
            } else {
                detectErrorChallenge(response)
            }
        } else {
            // Standard path for Android 7.0+
            val detected = try {
                CloudFlareHelper.checkResponseForProtection(response)
            } catch (e: IllegalArgumentException) {
                if (e.message?.contains("Bad position") == true) {
                    CloudFlareHelper.PROTECTION_NOT_DETECTED
                } else {
                    e.printStackTraceDebug("CloudFlareInterceptor")
                    CloudFlareHelper.PROTECTION_NOT_DETECTED
                }
            }
            if (detected != CloudFlareHelper.PROTECTION_NOT_DETECTED) {
                detected
            } else {
                detectErrorChallenge(response)
            }
        }

        return when (protectionType) {
            CloudFlareHelper.PROTECTION_BLOCKED -> response.closeThrowing(
                CloudFlareBlockedException(
                    url = request.url.toString(),
                    source = request.tag(MangaSource::class.java),
                ),
            )

            CloudFlareHelper.PROTECTION_CAPTCHA -> response.closeThrowing(
                CloudFlareProtectedException(
                    url = request.url.toString(),
                    source = request.tag(MangaSource::class.java),
                    headers = request.headers,
                ),
            )

            else -> response
        }
    }

    private fun detectErrorChallenge(response: Response): Int {
        if (response.code != 403 && response.code != 503) {
            return CloudFlareHelper.PROTECTION_NOT_DETECTED
        }
        val cfMitigated = response.header("cf-mitigated")
        val server = response.header("server").orEmpty()
        val isCf = response.header("cf-ray") != null || server.contains("cloudflare", ignoreCase = true)
        val isDdosGuard = server.contains("ddos-guard", ignoreCase = true)

        if (isDdosGuard || (isCf && cfMitigated?.contains("challenge", ignoreCase = true) == true)) {
            return CloudFlareHelper.PROTECTION_CAPTCHA
        }

        val peekString = try {
            val bodyBytes = response.peekBody(2048).bytes()
            String(bodyBytes, Charsets.UTF_8)
        } catch (e: Exception) {
            null
        } ?: return CloudFlareHelper.PROTECTION_NOT_DETECTED

        return when {
            peekString.contains("blocked_why_headline", ignoreCase = true) ||
                peekString.contains("cf-error-details", ignoreCase = true) -> {
                CloudFlareHelper.PROTECTION_BLOCKED
            }
            peekString.contains("Just a moment", ignoreCase = true) ||
                peekString.contains("cf-challenge", ignoreCase = true) ||
                peekString.contains("browser_check", ignoreCase = true) ||
                peekString.contains("vb_challenge", ignoreCase = true) ||
                peekString.contains("custom_captcha", ignoreCase = true) ||
                peekString.contains("challenge-platform", ignoreCase = true) ||
                peekString.contains("__cf_chl", ignoreCase = true) ||
                peekString.contains("turnstile", ignoreCase = true) -> {
                CloudFlareHelper.PROTECTION_CAPTCHA
            }
            else -> CloudFlareHelper.PROTECTION_NOT_DETECTED
        }
    }

    private fun Response.closeThrowing(error: IOException): Nothing {
        try {
            close()
        } catch (e: Exception) {
            error.addSuppressed(e)
        }
        throw error
    }
}
