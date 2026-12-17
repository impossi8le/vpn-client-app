package com.impossi8le.vpnapp.network

import com.impossi8le.vpnapp.domain.auth.AuthPollError
import com.impossi8le.vpnapp.domain.auth.AuthPollException
import com.impossi8le.vpnapp.domain.auth.AuthHandoffError
import com.impossi8le.vpnapp.domain.auth.AuthHandoffException
import com.impossi8le.vpnapp.domain.auth.AuthService
import com.impossi8le.vpnapp.domain.auth.LoginChallenge
import com.impossi8le.vpnapp.domain.auth.PollOutcome
import com.impossi8le.vpnapp.domain.auth.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Реализация контракта §1–2.
 *
 * `startLogin` генерирует `secret` здесь же и оставляет его на устройстве:
 * на сервер уходит только `secret_hash`. Возвращаемый `LoginChallenge` несёт
 * секрет вызывающему, чтобы тот мог предъявить его при опросе.
 */
class AuthApi(
    private val client: ApiClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : AuthService {

    override suspend fun startLogin(deviceName: String): Result<LoginChallenge> =
        withContext(Dispatchers.IO) {
            try {
                val publicCode = Crypto.newPublicCode()
                val secret = Crypto.newSecret()

                val payload = buildJsonObject {
                    put("public_code", JsonPrimitive(publicCode))
                    put("secret_hash", JsonPrimitive("sha256:${Crypto.sha256Hex(secret)}"))
                    put("device_name", JsonPrimitive(deviceName))
                    put("platform", JsonPrimitive(PLATFORM_ANDROID))
                    put("app_version", JsonPrimitive(APP_VERSION))
                }

                val request = Request.Builder()
                    .url("${client.baseUrl}/auth/link")
                    .post(payload.toString().toRequestBody(JSON_MEDIA))
                    .build()

                client.http.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            ApiException(ErrorMapping.fromStatus(response.code, body)),
                        )
                    }

                    val root = json.parseToJsonElement(body).jsonObject
                    Result.success(
                        LoginChallenge(
                            publicCode = root.str("public_code") ?: publicCode,
                            secret = secret,
                            deepLink = root.str("deep_link").orEmpty(),
                            expiresAtEpochSeconds = root.instant("expires_at"),
                        ),
                    )
                }
            } catch (e: ApiException) {
                Result.failure(e)
            } catch (e: IOException) {
                // Недоступность сети — типизированная ошибка, а не сырое исключение:
                // UI должен предложить повтор, а не показать «приложение упало».
                Result.failure(ApiException(ApiError.Network(e.message ?: "сеть недоступна")))
            } catch (e: Exception) {
                Result.failure(ApiException(ApiError.Network(e.message ?: "неожиданный сбой")))
            }
        }

    override suspend fun pollSession(
        publicCode: String,
        secret: String,
        deviceNonce: String,
    ): Result<PollOutcome> = withContext(Dispatchers.IO) {
        try {
            val payload = buildJsonObject {
                put("public_code", JsonPrimitive(publicCode))
                put("secret", JsonPrimitive(secret))
                put("device_nonce", JsonPrimitive(deviceNonce))
            }

            val request = Request.Builder()
                .url("${client.baseUrl}/auth/poll")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()

            client.http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()

                if (!response.isSuccessful) {
                    val error = ErrorMapping.fromStatus(response.code, body)
                    // 409 already_consumed — не тупик: клиент предложит войти заново,
                    // а не зависнет навсегда (контракт §2).
                    return@withContext if (error is ApiError.Conflict && error.code == "already_consumed") {
                        Result.success(PollOutcome.AlreadyConsumed)
                    } else {
                        // Доменная ошибка, а не ApiException: feature:auth не
                        // видит core:network (§1), а различить «не тот код»
                        // (операция жива) и «нет связи» он обязан — иначе
                        // неверный код показывается как сбой сети.
                        Result.failure(AuthPollException(error.toAuthPollError()))
                    }
                }

                val root = json.parseToJsonElement(body).jsonObject
                val outcome = when (root.str("status")) {
                    "confirmed" -> {
                        // Срок жизни сессии обязателен, и отсутствие поля —
                        // ОШИБКА, а не ноль.
                        //
                        // Раньше здесь стоял `instant("expires_at")`, который
                        // на отсутствующем поле молча возвращал `0L`. Сессия
                        // записывалась с нулевым сроком, и клиент выходил из
                        // неё немедленно — вход выглядел сломанным, а причина
                        // не была видна ни в логе, ни на экране.
                        //
                        // Контракт описывает это поле в §1, но у `/auth/poll`
                        // его не упоминал. Теперь расхождение закрыто с обеих
                        // сторон: сервер обязан прислать поле, а клиент честно
                        // скажет, если его нет.
                        val expiresAt = root.instantOrNull("expires_at")
                            ?: return@withContext Result.failure(
                                AuthPollException(AuthPollError.Unexpected),
                            )
                        val token = root.str("session_token").orEmpty()
                        if (token.isBlank()) {
                            return@withContext Result.failure(
                                AuthPollException(AuthPollError.Unexpected),
                            )
                        }

                        PollOutcome.Confirmed(
                            session = Session(
                                token = token,
                                expiresAtEpochSeconds = expiresAt,
                            ),
                            chatId = root.long("chat_id") ?: 0L,
                        )
                    }
                    "pending" -> PollOutcome.Pending(root.long("retry_after_ms") ?: 2000L)
                    "expired" -> PollOutcome.Expired
                    "denied" -> PollOutcome.Denied
                    "attempt_limit_exceeded" -> PollOutcome.AttemptLimitExceeded
                    else -> return@withContext Result.failure(
                        AuthPollException(AuthPollError.Unexpected),
                    )
                }
                Result.success(outcome)
            }
        } catch (e: AuthPollException) {
            // Результаты уже обёрнуты в доменную ошибку — пропускаем как есть.
            Result.failure(e)
        } catch (e: ApiException) {
            Result.failure(AuthPollException(e.error.toAuthPollError()))
        } catch (e: IOException) {
            Result.failure(AuthPollException(AuthPollError.NetworkUnavailable))
        } catch (e: Exception) {
            Result.failure(AuthPollException(AuthPollError.Unexpected))
        }
    }

    private companion object {
        const val APP_VERSION = "1.0.0"
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** Аудитория билета в теле запроса: сервер выдаёт сессию только Android-клиенту. */
        const val HANDOFF_AUDIENCE = "android"
    }

    /**
     * Обмен одноразового билета из ссылки бота на сессию.
     *
     * `POST /auth/handoff/redeem` с `{"ticket": ..., "audience": "android"}`.
     * Ответ 200 повторяет форму `confirmed` у `/auth/poll`: обязательны
     * `status="confirmed"`, непустой `session_token` и разобранный `expires_at` —
     * без срока сессия вышла бы из себя сразу же.
     *
     * `410 handoff_invalid` (истёк, использован, чужой) и `400` — не сетевые
     * сбои: это доменные [AuthHandoffError.Invalid] / [AuthHandoffError.BadRequest].
     * Маппинг свой, а не `ErrorMapping.fromStatus`: тот отдаёт 410 как
     * `ConfigRevoked`, что для входа по ссылке неверный смысл.
     */
    override suspend fun redeemHandoff(ticket: String): Result<Session> =
        withContext(Dispatchers.IO) {
            try {
                val payload = buildJsonObject {
                    put("ticket", JsonPrimitive(ticket))
                    put("audience", JsonPrimitive(HANDOFF_AUDIENCE))
                }

                val request = Request.Builder()
                    .url("${client.baseUrl}/auth/handoff/redeem")
                    .post(payload.toString().toRequestBody(JSON_MEDIA))
                    .build()

                client.http.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            AuthHandoffException(handoffError(response.code, body)),
                        )
                    }

                    val root = json.parseToJsonElement(body).jsonObject
                    if (root.str("status") != "confirmed") {
                        return@withContext Result.failure(
                            AuthHandoffException(AuthHandoffError.Unexpected),
                        )
                    }
                    val expiresAt = root.instantOrNull("expires_at")
                        ?: return@withContext Result.failure(
                            AuthHandoffException(AuthHandoffError.Unexpected),
                        )
                    val token = root.str("session_token").orEmpty()
                    if (token.isBlank()) {
                        return@withContext Result.failure(
                            AuthHandoffException(AuthHandoffError.Unexpected),
                        )
                    }
                    Result.success(
                        Session(token = token, expiresAtEpochSeconds = expiresAt),
                    )
                }
            } catch (e: AuthHandoffException) {
                Result.failure(e)
            } catch (e: IOException) {
                Result.failure(AuthHandoffException(AuthHandoffError.NetworkUnavailable))
            } catch (e: Exception) {
                Result.failure(AuthHandoffException(AuthHandoffError.Unexpected))
            }
        }

    /** Маппинг неуспешного ответа обмена билета в доменную причину. */
    private fun handoffError(statusCode: Int, body: String): AuthHandoffError {
        val code = ErrorMapping.parseErrorBody(body)?.code
        return when {
            code == "handoff_invalid" || statusCode == 410 -> AuthHandoffError.Invalid
            statusCode == 400 -> AuthHandoffError.BadRequest
            code == "rate_limited" || statusCode == 429 -> AuthHandoffError.RateLimited
            else -> AuthHandoffError.Unexpected
        }
    }
}

/** Исключение-обёртка: несёт типизированную ошибку через `Result`. */
class ApiException(val error: ApiError) : IOException(error.toString())
