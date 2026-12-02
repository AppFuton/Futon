package io.github.landwarderer.futon.core.network

import io.github.landwarderer.futon.core.exceptions.CloudFlareBlockedException
import io.github.landwarderer.futon.core.exceptions.CloudFlareProtectedException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CloudFlareInterceptorTest {

	private fun createClient(mockResponse: (Request) -> Response): OkHttpClient {
		return OkHttpClient.Builder()
			.addInterceptor(CloudFlareInterceptor())
			.addInterceptor { chain -> mockResponse(chain.request()) }
			.build()
	}

	@Test
	fun testDdosGuard503ThrowsCaptchaException() {
		val client = createClient { request ->
			Response.Builder()
				.request(request)
				.protocol(Protocol.HTTP_1_1)
				.code(503)
				.message("Service Unavailable")
				.header("server", "ddos-guard")
				.body(
					"""
					<script>document.cookie = "browser_check=v1:...";</script>
					<html><head><title>Just a moment...</title></head><body><form></form></body></html>
					""".trimIndent().toResponseBody("text/html; charset=utf-8".toMediaType())
				)
				.build()
		}

		assertThrows(CloudFlareProtectedException::class.java) {
			client.newCall(Request.Builder().url("https://ranobes.net/").build()).execute()
		}
	}

	@Test
	fun testJustAMoment503ThrowsCaptchaException() {
		val client = createClient { request ->
			Response.Builder()
				.request(request)
				.protocol(Protocol.HTTP_1_1)
				.code(503)
				.message("Service Unavailable")
				.header("server", "cloudflare")
				.header("cf-ray", "123456789")
				.body(
					"""
					<!DOCTYPE html><html><head><title>Just a moment...</title></head><body></body></html>
					""".trimIndent().toResponseBody("text/html; charset=utf-8".toMediaType())
				)
				.build()
		}

		assertThrows(CloudFlareProtectedException::class.java) {
			client.newCall(Request.Builder().url("https://ranobes.top/").build()).execute()
		}
	}

	@Test
	fun testBlockedHeadlineThrowsBlockedException() {
		val client = createClient { request ->
			Response.Builder()
				.request(request)
				.protocol(Protocol.HTTP_1_1)
				.code(403)
				.message("Forbidden")
				.header("server", "cloudflare")
				.header("cf-ray", "123456789")
				.body(
					"""
					<html><body><h2 data-translate="blocked_why_headline">Access denied</h2></body></html>
					""".trimIndent().toResponseBody("text/html; charset=utf-8".toMediaType())
				)
				.build()
		}

		assertThrows(CloudFlareBlockedException::class.java) {
			client.newCall(Request.Builder().url("https://example.com/").build()).execute()
		}
	}

	@Test
	fun testSuccessfulResponsePassesThrough() {
		val client = createClient { request ->
			Response.Builder()
				.request(request)
				.protocol(Protocol.HTTP_1_1)
				.code(200)
				.message("OK")
				.body("Hello World".toResponseBody("text/plain".toMediaType()))
				.build()
		}

		val response = client.newCall(Request.Builder().url("https://example.com/").build()).execute()
		assertEquals(200, response.code)
		assertEquals("Hello World", response.body?.string())
	}

	@Test
	fun test200OkWithChallengeMarkersPassesThrough() {
		val bodyText = """{"text":"Just a moment, the turnstile and challenge-platform browser_check were mentioned."}"""
		val client = createClient { request ->
			Response.Builder()
				.request(request)
				.protocol(Protocol.HTTP_1_1)
				.code(200)
				.message("OK")
				.body(bodyText.toResponseBody("application/json".toMediaType()))
				.build()
		}

		val response = client.newCall(Request.Builder().url("https://example.com/api").build()).execute()
		assertEquals(200, response.code)
		assertEquals(bodyText, response.body?.string())
	}
}
