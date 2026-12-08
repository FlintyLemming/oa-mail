package moe.flinty.oamail.connection

import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.time.DateTimeException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Response

object ApiClientFactory {
    fun create(
        base: HttpUrl,
        token: () -> String,
        tls: TlsIdentity?,
        callTimeoutSeconds: Long? = 60L,
    ): OkHttpClient {
        require(base.isHttps && base.username.isEmpty() && base.password.isEmpty() &&
            base.query == null && base.fragment == null) { "Invalid API base URL" }
        require(callTimeoutSeconds == null || callTimeoutSeconds > 0L) { "Invalid call timeout" }

        val builder = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .apply {
                if (callTimeoutSeconds != null) callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
            }
            .addInterceptor { chain ->
                val request = chain.request()
                val url = request.url
                // Reject destinations before TLS or token access to prevent credential exposure.
                if (url.scheme != "https" || url.host != base.host || url.port != base.port ||
                    url.username.isNotEmpty() || url.password.isNotEmpty()) {
                    throw AppFailureException(AppFailure.Redirect)
                }
                val selectedToken = try {
                    token()
                } catch (_: StaleSessionException) {
                    throw StaleSessionException()
                } catch (failure: AppFailureException) {
                    throw AppFailureException(failure.failure)
                } catch (_: Exception) {
                    throw AppFailureException(AppFailure.Authentication)
                }
                // Validate BEFORE OkHttp's header builder, whose validation errors echo values.
                if (selectedToken.isEmpty() || selectedToken.any { it !in '!'..'~' }) {
                    throw AppFailureException(AppFailure.Authentication)
                }
                val authenticated = request.newBuilder()
                    // Let OkHttp derive Host / HTTP2 :authority from the checked URL.
                    .removeHeader("Host")
                    .removeHeader("Authorization")
                    .removeHeader("Proxy-Authorization")
                    .removeHeader("Cookie")
                    .removeHeader("Cookie2")
                    .header("X-API-Key", selectedToken)
                    .build()
                try {
                    chain.proceed(authenticated)
                } catch (_: StaleSessionException) {
                    throw StaleSessionException()
                } catch (failure: IOException) {
                    throw AppFailureException(classifyTransportFailure(failure, tls != null))
                }
            }

        if (tls != null) {
            val keyManagers = tls.keyManagers()
            try {
                // null KeyStore means SYSTEM default trust, not the client identity's chain.
                val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                    .apply { init(null as KeyStore?) }
                    .trustManagers.filterIsInstance<X509TrustManager>().single()
                val context = SSLContext.getInstance("TLS").apply {
                    init(keyManagers, arrayOf(trust), null)
                }
                builder.sslSocketFactory(context.socketFactory, trust)
            } catch (_: GeneralSecurityException) {
                throw AppFailureException(AppFailure.ServerTls)
            }
        }
        return builder.build()
    }
}

// Exception messages may contain credentials.
fun classifyTransportFailure(error: IOException, clientIdentityConfigured: Boolean = false): AppFailure {
    if (error is AppFailureException) return error.failure
    var current: Throwable? = error
    var isTls = false
    // Bound traversal even for malformed/cyclic third-party exception chains.
    repeat(16) {
        val cause = current ?: return@repeat
        if (cause is SSLPeerUnverifiedException || cause is CertificateException) return AppFailure.ServerTls
        if (cause is SSLException) isTls = true
        current = cause.cause
    }
    return when {
        isTls && clientIdentityConfigured -> AppFailure.ClientTlsUncertain
        isTls -> AppFailure.ServerTls
        else -> AppFailure.Network
    }
}

fun Response.httpFailure(
    now: Instant = Instant.now(),
    clientIdentityConfigured: Boolean = false,
    expectJson: Boolean = true,
): AppFailure? {
    if (code in 300..399) return AppFailure.Redirect
    if (code == 429) return AppFailure.RateLimited(retryAt(header("Retry-After"), now))
    if (code == 413) return AppFailure.Limit
    if (isSuccessful && !expectJson) return null

    val mediaType = header("Content-Type")?.toMediaTypeOrNull()
    if (mediaType?.subtype == "html" || mediaType?.subtype == "xhtml+xml") return AppFailure.Gateway
    val prefix = try {
        if (body == null) "" else peekBody(512).use { it.string() }
            .trimStart { it.isWhitespace() || it == '\ufeff' }
    } catch (failure: IOException) {
        return classifyTransportFailure(failure, clientIdentityConfigured)
    }
    if (prefix.startsWith("<")) return AppFailure.Gateway
    if (isSuccessful) return null
    if (code == 408) return AppFailure.Network
    if (code in 500..599) return AppFailure.Server

    val isJson = mediaType?.type == "application" &&
        (mediaType.subtype == "json" || mediaType.subtype.endsWith("+json")) &&
        (prefix.startsWith("{") || prefix.startsWith("["))
    if (!isJson) return AppFailure.Gateway
    return when (code) {
        401 -> AppFailure.Authentication
        403 -> AppFailure.CapabilityDenied
        404, 410 -> AppFailure.ResourceUnconfirmed
        else -> AppFailure.CorruptContent
    }
}

private fun retryAt(value: String?, now: Instant): Instant? {
    val text = value?.trim() ?: return null
    return try {
        if (text.isNotEmpty() && text.all { it in '0'..'9' }) {
            text.toLongOrNull()?.let { now.plusSeconds(it) }
        } else {
            ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                .takeUnless { it.isBefore(now) }
        }
    } catch (_: DateTimeException) {
        null
    } catch (_: ArithmeticException) {
        null
    }
}

suspend fun Call.awaitResponse(): Response = try {
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (e is StaleSessionException || e.cause is java.util.concurrent.RejectedExecutionException) {
                    continuation.resumeWithException(StaleSessionException())
                } else {
                    continuation.resumeWithException(AppFailureException(classifyTransportFailure(e)))
                }
            }

            override fun onResponse(call: Call, response: Response) {
                // Close unclaimed responses when cancellation wins the callback/dispatch race.
                continuation.resume(response) { _, undelivered, _ -> undelivered.close() }
            }
        })
    }
} catch (_: StaleSessionException) {
    throw StaleSessionException()
}
