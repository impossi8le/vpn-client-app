package com.impossi8le.vpnapp.cabinet

import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Ответ почтового входа: та же сессия, что у кабинета. */
data class EmailSession(
    val token: String,
    val expiresAtEpochSeconds: Long,
    val chatId: Long?,
    val mail: String?,
)

data class RegionTarget(
    val target: String,
    val region: String?,
    val title: String,
    val available: Boolean,
    val current: Boolean,
)

data class RegionProfile(
    val id: String,
    val filename: String,
    /** Код страны из ответа; старые ответы его не дают — тогда берётся из имени. */
    val region: String? = null,
    val expirationDate: String? = null,
)

data class RegionOptions(
    val currentRegion: String?,
    val activeProfile: String?,
    val profiles: List<RegionProfile>,
    val targets: List<RegionTarget>,
    val allowed: Int?,
    val remaining: Int?,
    val windowDays: Int?,
)

data class RegionStatus(
    val status: String,
    val region: String?,
    val error: String?,
    val newFilename: String?,
    val expirationDate: String?,
)

/** Отказ API в формате `{"error":{"code","message","retryable"}}`. */
data class CabinetError(
    val code: String,
    val message: String,
    val retryable: Boolean = false,
    val retryAfterSeconds: Int? = null,
    val attemptsLeft: Int? = null,
)

class CabinetException(val error: CabinetError) : Exception(error.message)

/**
 * Клиент публичного JSON API кабинета.
 *
 * Адрес — тот же, что у сайта: `https://utilio.cc`. Здесь нет ни HTML, ни
 * WebView: приложение разговаривает с теми же сервисами, что и кабинет, по
 * контракту `/api/v1/...`.
 */
class CabinetApi(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val client: OkHttpClient = defaultClient(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun requestCode(mail: String): Result<Unit> = call {
        post("/api/v1/auth/email/request", buildJsonObject { put("mail", mail) })
        Unit
    }

    suspend fun verify(mail: String, code: String): Result<EmailSession> = call {
        val root = parseObject(
            post(
                "/api/v1/auth/email/verify",
                buildJsonObject {
                    put("mail", mail)
                    put("code", code)
                },
            ),
        )
        val account = root["account"]?.jsonObject
        EmailSession(
            token = root["token"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            expiresAtEpochSeconds = root["expires_at"]?.jsonPrimitive?.contentOrNull
                ?.let { runCatching { Instant.parse(it).epochSecond }.getOrNull() }
                ?: (System.currentTimeMillis() / 1000 + DEFAULT_SESSION_SECONDS),
            chatId = account?.get("chat_id")?.jsonPrimitive?.contentOrNull?.toLongOrNull(),
            mail = account?.get("mail")?.jsonPrimitive?.contentOrNull,
        )
    }

    suspend fun regions(token: String): Result<RegionOptions> = call {
        val root = parseObject(get("/api/v1/regions", token))
        val profiles = root["profiles"]?.jsonArray.orEmpty().mapNotNull { element ->
            parseProfile(element.jsonObject)
        }.ifEmpty {
            // Старая платформа отдаёт один профиль полем profile, а не списком.
            root["profile"]?.jsonObject?.let { single ->
                listOfNotNull(parseProfile(single))
            }.orEmpty()
        }
        val targets = root["targets"]?.jsonArray.orEmpty().mapNotNull { element ->
            val item = element.jsonObject
            val target = item["target"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            RegionTarget(
                target = target,
                region = item["region"]?.jsonPrimitive?.contentOrNull,
                title = item["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                available = item["available"]?.jsonPrimitive?.booleanOrNull ?: false,
                current = item["current"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
        }
        val limits = root["limits"]?.jsonObject
        RegionOptions(
            currentRegion = root["current_region"]?.jsonPrimitive?.contentOrNull,
            activeProfile = (root["profiles"]?.jsonArray?.firstOrNull()?.jsonObject)
                ?.get("filename")?.jsonPrimitive?.contentOrNull,
            profiles = profiles,
            targets = targets,
            allowed = limits?.get("allowed")?.jsonPrimitive?.intOrNull,
            remaining = limits?.get("remaining")?.jsonPrimitive?.intOrNull,
            windowDays = limits?.get("window_days")?.jsonPrimitive?.intOrNull,
        )
    }

    private fun parseProfile(item: JsonObject): RegionProfile? {
        val id = item["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val filename = item["filename"]?.jsonPrimitive?.contentOrNull ?: return null
        return RegionProfile(
            id = id,
            filename = filename,
            region = item["region"]?.jsonPrimitive?.contentOrNull,
            expirationDate = item["expiration_date"]?.jsonPrimitive?.contentOrNull,
        )
    }

    suspend fun createRegion(
        token: String,
        target: String,
        profileId: String?,
    ): Result<String> = call {
        val payload = buildJsonObject {
            put("target", target)
            if (profileId != null) put("profile_id", profileId)
        }
        val root = parseObject(post("/api/v1/regions", payload, token))
        root["request_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }

    suspend fun regionStatus(token: String, requestId: String): Result<RegionStatus> = call {
        val root = parseObject(get("/api/v1/regions/$requestId", token))
        RegionStatus(
            status = root["status"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            region = root["region"]?.jsonPrimitive?.contentOrNull,
            error = root["error"]?.jsonPrimitive?.contentOrNull,
            newFilename = root["new_filename"]?.jsonPrimitive?.contentOrNull,
            expirationDate = root["expiration_date"]?.jsonPrimitive?.contentOrNull,
        )
    }

    /** Одноразовая ссылка входа в кабинет сайта по уже подтверждённой сессии. */
    suspend fun issueHandoff(token: String, audience: String = "web"): Result<String> = call {
        val payload = buildJsonObject { put("audience", audience) }
        val root = parseObject(post("/api/v1/auth/handoff/issue", payload, token))
        val url = root["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (!url.startsWith("https://") || !url.contains(if (audience == "android") "/a/" else "/h/")) {
            throw CabinetException(
                CabinetError("invalid_response", "кабинет не вернул ссылку входа", retryable = false),
            )
        }
        url
    }

    private suspend fun <T> call(block: () -> T): Result<T> = withContext(Dispatchers.IO) {
        runCatching { block() }.recoverCatching { throwable ->
            throw if (throwable is CabinetException) throwable else CabinetException(
                CabinetError("network_unavailable", "нет связи с кабинетом", retryable = true),
            )
        }
    }

    private fun get(path: String, token: String): String {
        val request = Request.Builder()
            .url(baseUrl + path)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return execute(request)
    }

    private fun post(path: String, body: JsonObject, token: String? = null): String {
        val builder = Request.Builder()
            .url(baseUrl + path)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
        if (token != null) builder.header("Authorization", "Bearer $token")
        return execute(builder.build())
    }

    private fun execute(request: Request): String {
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw CabinetException(parseError(response.code, body))
            return body
        }
    }

    private fun parseObject(body: String): JsonObject =
        json.parseToJsonElement(body).jsonObject

    private fun parseError(status: Int, body: String): CabinetError {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        val error = root?.get("error")?.jsonObject
        val code = error?.get("code")?.jsonPrimitive?.contentOrNull
            ?: if (status == 401) "unauthorized" else "http_$status"
        return CabinetError(
            code = code,
            message = error?.get("message")?.jsonPrimitive?.contentOrNull ?: "ошибка кабинета",
            retryable = error?.get("retryable")?.jsonPrimitive?.booleanOrNull ?: (status >= 500),
            retryAfterSeconds = error?.get("retry_after")?.jsonPrimitive?.intOrNull,
            attemptsLeft = error?.get("attempts_left")?.jsonPrimitive?.intOrNull,
        )
    }

    private companion object {
        const val DEFAULT_BASE_URL = "https://utilio.cc"
        // Запасной срок, только если сервер не прислал `expires_at`.
        // Рабочий срок задаёт сервер: сейчас 60 дней от последней активности
        // (скользящий срок продлевает сервер; это лишь запасной).
        const val DEFAULT_SESSION_SECONDS = 60L * 24 * 3600
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
    }
}
