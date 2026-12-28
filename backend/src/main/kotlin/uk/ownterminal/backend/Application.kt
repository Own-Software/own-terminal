package uk.ownterminal.backend

import com.stripe.Stripe
import com.stripe.exception.StripeException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.auth.principal
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.util.UUID
import kotlin.time.Duration.Companion.minutes

private val log = LoggerFactory.getLogger("uk.ownterminal.backend")

@Serializable
data class ConnectionTokenResponse(val secret: String)

@Serializable
data class HealthResponse(val status: String)

@Serializable
data class ErrorResponse(val error: String)

private val API_RATE_LIMIT = RateLimitName("api")
private val PUBLIC_RATE_LIMIT = RateLimitName("public")

fun main() {
    val config = try {
        AppConfig.fromEnv()
    } catch (e: IllegalArgumentException) {
        log.error("Invalid configuration: {}", e.message)
        kotlin.system.exitProcess(1)
    }
    log.info(
        "Starting backend: port={}, stripeApiVersion={}, stripeKey={}, locationScoped={}",
        config.port, Stripe.API_VERSION, config.stripeKeyKind, config.stripeLocationId != null,
    )
    log.info(config.authSummary)
    val idTokenAuth = GoogleIdTokenAuth.create(config.authAudience, config.allowedInvokers)
    embeddedServer(Netty, port = config.port, host = "0.0.0.0") {
        module(config, StripeJavaGateway(config.stripeSecretKey), idTokenAuth)
    }.start(wait = true)
}

/** Ktor auth provider name. Principal names: `invoker:<service account name>`. */
internal const val GOOGLE_ID_AUTH = "google-id"

private val authLog = LoggerFactory.getLogger("uk.ownterminal.backend.auth")

/**
 * [idTokenAuth] is required (tests pass one built with a test key and a fixed clock; `main` builds the real one).
 */
fun Application.module(config: AppConfig, stripe: StripeGateway, idTokenAuth: GoogleIdTokenAuth) {
    install(ContentNegotiation) { json() }

    install(CallId) {
        header(HttpHeaders.XRequestId)
        generate { UUID.randomUUID().toString() }
        verify { it.length in 8..64 && it.all { c -> c.isLetterOrDigit() || c == '-' } }
    }

    // Logs method, path, status and the principal name only. No headers (so no bearer token), no bodies, no emails.
    install(CallLogging) {
        level = Level.INFO
        callIdMdc("requestId")
        format { call ->
            val who = call.principal<UserIdPrincipal>()?.name?.let { " ($it)" }.orEmpty()
            "${call.request.httpMethod.value} ${call.request.path()} -> ${call.response.status()?.value}$who"
        }
    }

    install(RateLimit) {
        // The API bucket is applied inside authenticate(), so only authenticated calls reach it and failed
        // auth can't drain it. It is keyed per principal ("invoker:<sa>"), not per IP, which a
        // client could spoof with X-Forwarded-For. /health keeps one global public bucket.
        register(API_RATE_LIMIT) {
            rateLimiter(limit = config.rateLimitPerMinute, refillPeriod = 1.minutes)
            requestKey { call -> call.principal<UserIdPrincipal>()?.name ?: "anonymous" }
        }
        register(PUBLIC_RATE_LIMIT) { rateLimiter(limit = 120, refillPeriod = 1.minutes) }
    }

    // Only Google ID tokens are accepted. A rejection logs a reason code only (never the token or the email).
    install(Authentication) {
        bearer(GOOGLE_ID_AUTH) {
            realm = "ownterminal-backend"
            authenticate { credential ->
                when (val r = idTokenAuth.check(credential.token)) {
                    is GoogleIdTokenAuth.Result.Accepted -> UserIdPrincipal(r.principal)
                    is GoogleIdTokenAuth.Result.Rejected -> {
                        authLog.warn("auth rejected: provider={} reason={}", GOOGLE_ID_AUTH, r.reason)
                        null
                    }
                }
            }
        }
    }

    install(StatusPages) {
        exception<StripeException> { call, e ->
            // Log Stripe's classification and request id (useful to look up in the Dashboard),
            // never the message, which can echo parts of the key or request.
            log.error(
                "Stripe call failed: type={}, code={}, httpStatus={}, stripeRequestId={}",
                e.javaClass.simpleName, e.code, e.statusCode, e.requestId,
            )
            call.respond(HttpStatusCode.BadGateway, ErrorResponse("stripe_error"))
        }
        exception<Throwable> { call, e ->
            log.error("Unhandled error: {}", e.javaClass.name)
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse("internal_error"))
        }
        status(HttpStatusCode.TooManyRequests) { call, status ->
            call.respond(status, ErrorResponse("rate_limited"))
        }
    }

    routing {
        rateLimit(PUBLIC_RATE_LIMIT) {
            get("/health") {
                call.respond(HealthResponse("ok"))
            }
        }

        // All auth failures are 401 (the app treats 401 and 403 the same).
        authenticate(GOOGLE_ID_AUTH) {
            rateLimit(API_RATE_LIMIT) {
                post("/connection_token") {
                    val secret = withContext(Dispatchers.IO) {
                        stripe.createConnectionToken(config.stripeLocationId)
                    }
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respond(ConnectionTokenResponse(secret))
                }
            }
        }
    }
}
