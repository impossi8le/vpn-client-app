package com.impossi8le.vpnapp.network

import com.impossi8le.vpnapp.domain.tunnel.BypassCatalog
import com.impossi8le.vpnapp.domain.tunnel.BypassControl
import com.impossi8le.vpnapp.domain.tunnel.BypassResolve
import com.impossi8le.vpnapp.domain.tunnel.BypassRoute
import com.impossi8le.vpnapp.domain.tunnel.BypassService
import com.impossi8le.vpnapp.domain.tunnel.BypassSnapshot
import com.impossi8le.vpnapp.domain.tunnel.BypassWrite
import com.impossi8le.vpnapp.domain.tunnel.label
import com.impossi8le.vpnapp.domain.tunnel.parseBypassCidr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Управление обходами с экрана «Обходы»: каталог, разбор адреса, запись списка.
 *
 * Отличие от [BypassRoutesApi] намеренное: тот читает список ради подключения и
 * на любой неудаче отдаёт пустой список, потому что отличать «нет обходов» от
 * «сервер молчит» вызывающему нечего. Здесь экран обязан это различать (§6),
 * поэтому чтение отдаёт `null` при сбое, а записи — типизированный исход.
 *
 * Стиль повторяет [BypassRoutesApi]: OkHttp через `client.http`, работа на
 * `Dispatchers.IO`, `CancellationException` пробрасывается ДО общего `catch`,
 * а неудача деградирует в типизированный исход, а не в исключение.
 */
class BypassApi(
    private val client: ApiClient,
    private val platform: String = PLATFORM_ANDROID,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : BypassControl {

    override suspend fun fetchSnapshot(): BypassSnapshot? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("${client.baseUrl}/app/bypass-routes?platform=$platform")
                .get()
                .build()
            client.http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                parseSnapshot(response.body?.string().orEmpty())
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun catalog(): BypassCatalog = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("${client.baseUrl}/app/bypass-services?platform=$platform")
                .get()
                .build()
            client.http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext BypassCatalog.Failed
                val root = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
                val services = root["services"]?.jsonArray.orEmpty().map { element ->
                    val item = element.jsonObject
                    BypassService(
                        key = item.str("key").orEmpty(),
                        title = item.str("title").orEmpty(),
                        domains = item["domains"]?.jsonArray.orEmpty().mapNotNull { it.stringOrNull() },
                    )
                }
                BypassCatalog.Loaded(services)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            BypassCatalog.Failed
        }
    }

    override suspend fun resolve(targets: List<String>): BypassResolve = withContext(Dispatchers.IO) {
        try {
            val payload = buildJsonObject {
                put("targets", JsonArray(targets.map { JsonPrimitive(it) }))
            }
            val request = Request.Builder()
                .url("${client.baseUrl}/app/bypass/resolve")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .applyAuth()
                .build()
            client.http.newCall(request).execute().use { response ->
                val outcome = mapResolveStatus(response.code)
                if (outcome != null) outcome
                else BypassResolve.Resolved(parseSnapshot(response.body?.string().orEmpty()).routes)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            BypassResolve.Failed
        }
    }

    override suspend fun set(
        routes: List<BypassRoute>,
        expectedRevision: String?,
    ): BypassWrite = withContext(Dispatchers.IO) {
        try {
            val payload = buildJsonObject {
                put(
                    "entries",
                    JsonArray(
                        routes.map { route ->
                            buildJsonObject {
                                put("cidr", JsonPrimitive(route.label()))
                                // Подпись уходит только когда она есть: сервер
                                // пишет её `#`-строкой над маршрутом, а без
                                // подписи строки не нужны.
                                route.name?.let { put("label", JsonPrimitive(it)) }
                            }
                        },
                    ),
                )
                if (expectedRevision != null) {
                    put("expected_revision", JsonPrimitive(expectedRevision))
                }
            }
            val request = Request.Builder()
                .url("${client.baseUrl}/app/bypass/set")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .applyAuth()
                .build()
            client.http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                when (val outcome = mapSetStatus(response.code)) {
                    null -> BypassWrite.Applied(
                        json.parseToJsonElement(body).jsonObject["count"]
                            ?.jsonPrimitive?.longOrNull?.toInt() ?: routes.size,
                    )

                    else -> outcome
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            BypassWrite.Failed
        }
    }

    /**
     * Тот же заголовок, что и у остальных авторизованных вызовов (`ConfigApi`):
     * токен сессии, если он есть. Без токена запрос уйдёт анонимным — сервер
     * ответит `401`, и экран скажет, что нужен вход.
     */
    private fun Request.Builder.applyAuth(): Request.Builder {
        val token = client.sessionToken
        if (token != null) header("Authorization", "Bearer $token")
        return this
    }

    /**
     * Подсети ответа. Читаем `entries` — он несёт подписи (`label`), — а если
     * сервер его не прислал (старая версия), откатываемся на плоский `routes`.
     * Так клиент работает и с сервером, который ещё не знает о подписях.
     * Ревизия необязательна: старый сервер её не пришлёт, тогда `revision == null`.
     */
    private fun parseSnapshot(body: String): BypassSnapshot {
        val root = json.parseToJsonElement(body).jsonObject
        val entries = root["entries"]
        val routes = if (entries != null) {
            entries.jsonArray.mapNotNull { entry ->
                val obj = entry.jsonObject
                val cidr = obj["cidr"]?.stringOrNull()?.let(::parseBypassCidr) ?: return@mapNotNull null
                cidr.copy(name = obj["label"]?.stringOrNull()?.takeIf { it.isNotBlank() })
            }
        } else {
            root["routes"]?.jsonArray.orEmpty()
                .mapNotNull { it.stringOrNull()?.let(::parseBypassCidr) }
        }
        return BypassSnapshot(
            routes = routes,
            revision = root["revision"]?.stringOrNull()?.takeIf { it.isNotBlank() },
        )
    }
}

/**
 * HTTP-код ответа `resolve` → доменный исход, или `null`, если ответ успешный
 * (тогда тело ещё надо разобрать).
 *
 * Отдельная чистая функция, а не `when` внутри сетевого вызова: так три исхода —
 * «адрес негоден» (400), «нужен вход» (401), «сервер не ответил как надо» — и
 * четвёртый, «прочитай тело», проверяются тестом без MockWebServer. Слить `401`
 * с `Failed` значило бы советовать «повторить», когда повторить бесполезно.
 */
internal fun mapResolveStatus(code: Int): BypassResolve? = when (code) {
    400 -> BypassResolve.InvalidTarget
    401 -> BypassResolve.NotAuthorized
    in 200..299 -> null
    else -> BypassResolve.Failed
}

/**
 * HTTP-код ответа `set` → доменный исход, или `null`, если запись состоялась
 * (тогда тело несёт `count`).
 *
 * `401` — отдельный исход, а не `Failed`: сессия недействительна, запись НЕ
 * произошла, и экран обязан сказать это, а не предложить повторить.
 */
internal fun mapSetStatus(code: Int): BypassWrite? = when (code) {
    400 -> BypassWrite.Invalid
    401 -> BypassWrite.NotAuthorized
    409 -> BypassWrite.Conflict
    in 200..299 -> null
    else -> BypassWrite.Failed
}

/**
 * Строковое значение элемента JSON или `null`.
 *
 * `jsonPrimitive` доступен только если элемент — примитив; на объекте он бросает.
 * Одна кривая запись в ответе не должна ронять весь разбор.
 */
private fun JsonElement.stringOrNull(): String? =
    runCatching { jsonPrimitive.content }.getOrNull()

private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
