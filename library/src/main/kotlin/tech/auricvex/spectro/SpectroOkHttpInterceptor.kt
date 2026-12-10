package tech.auricvex.spectro

import io.opentelemetry.kotlin.propagation.TextMapSetter
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * An OkHttp interceptor that makes distributed tracing work app →
 * server: the Android equivalent of spectro (Rust) `tower` client
 * middleware. It adds `traceparent` (and Baggage, and B3 when the
 * config enables it) to every request and creates a client HTTP
 * span for the exchange.
 *
 * ```kotlin
 * val client = OkHttpClient.Builder()
 *     .addInterceptor(SpectroOkHttpInterceptor())
 *     .build()
 * ```
 *
 * Labels carry the route pattern, never the concrete URL, user IDs,
 * or request bodies. [routeProvider] maps a request to its route
 * pattern (e.g. `/users/{id}` from Retrofit); when it returns null
 * no `http.route` attribute is set — a concrete path is never used
 * as a route. The span name is `{method} {route}` when the route is
 * known, else `HTTP {method}`.
 *
 * When spectro is not initialized, requests pass through untouched.
 * A [Guard] can be passed explicitly (tests); otherwise the live
 * [Spectro.current] guard is used.
 */
public class SpectroOkHttpInterceptor public constructor(
    private val guard: Guard? = null,
    private val routeProvider: ((Request) -> String?)? = null,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val guard = guard ?: Spectro.current() ?: return chain.proceed(chain.request())
        val request = chain.request()
        val route = routeProvider?.invoke(request)
        val spanName = if (route != null) "${request.method} $route" else "HTTP ${request.method}"
        val attributes = LinkedHashMap<String, Any>()
        attributes["http.request.method"] = request.method
        attributes["url.scheme"] = request.url.scheme
        attributes["server.address"] = request.url.host
        if (route != null) {
            attributes["http.route"] = route
        }
        val span = guard.tracer(SCOPE).startSpan(spanName, SpanKind.CLIENT, attributes)
        val builder = request.newBuilder()
        guard.sdk.propagator.inject(span.contextWithSpan(), builder, BUILDER_SETTER)
        val scope = span.makeCurrent()
        try {
            val response = chain.proceed(builder.build())
            span.setAttribute("http.response.status_code", response.code.toLong())
            if (response.code >= 500) {
                span.setStatusError("HTTP ${response.code}")
            } else {
                span.setStatusOk()
            }
            return response
        } catch (e: IOException) {
            span.recordError(e)
            throw e
        } finally {
            scope.close()
            span.end()
        }
    }

    private companion object {
        const val SCOPE: String = "tech.auricvex.spectro.http"

        val BUILDER_SETTER: TextMapSetter<Request.Builder> =
            object : TextMapSetter<Request.Builder> {
                override fun set(
                    carrier: Request.Builder,
                    key: String,
                    value: String,
                ) {
                    carrier.header(key, value)
                }
            }
    }
}
