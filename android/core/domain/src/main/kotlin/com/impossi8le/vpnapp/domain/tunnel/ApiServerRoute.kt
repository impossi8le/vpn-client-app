package com.impossi8le.vpnapp.domain.tunnel

/**
 * Маршрут обхода для адреса нашего API-сервера.
 *
 * **Зачем.** Без него трафик приложения к собственному API уходит в туннель. На
 * устройстве это выглядит так: при поднятом VPN `curl` к нашему API не отвечает
 * до таймаута, а с выключенным VPN отвечает за 0.09 с. Последствие тяжёлое и
 * тихое — метрики и отчёты об ошибках не доходят вообще, причём ровно тогда,
 * когда они нужнее всего: когда что-то сломалось и туннель поднят.
 *
 * **Как понимаем адрес.** `sslip.io` кодирует IP в имени:
 * `194-87-252-181.sslip.io` → `194.87.252.181` (старые сборки/legacy-путь).
 * После переезда 2026-12-17 API живёт на обычном домене `utilio.cc`, IPv4 из
 * имени не следует, поэтому для него адрес задан парой констант
 * [API_SERVER_HOST]/[API_SERVER_IP]. При переезде сервера её нужно обновить.
 * Чужой домен по-прежнему не угадывается.
 *
 * **Почему `null`, а не догадка.** Обычный домен (`vpnbotfree.ru`) адреса не
 * содержит, а резолвить здесь негде — функция чистая и в тесте не должна ходить
 * в сеть. Исключить неверный адрес хуже, чем не исключить: мимо туннеля ушёл бы
 * чужой трафик, а нужный всё равно остался бы в туннеле.
 *
 * Возвращает `BypassRoute` с префиксом `/32` — ровно один адрес. Шире нельзя:
 * `/24` увёл бы мимо туннеля 254 чужих адреса.
 */
fun apiServerRouteOf(baseUrl: String): BypassRoute? {
    val host = hostOf(baseUrl) ?: return null
    val ip = apiServerIpForHost(host) ?: return null
    return BypassRoute(network = ip, prefixLength = 32, name = API_SERVER_LABEL)
}

/**
 * Домен API после переезда с sslip.io (2026-12-17).
 *
 * Обычный домен IPv4 не содержит, поэтому адрес для исключения из туннеля
 * задан рядом явно. Это ровно тот же публичный адрес, на который указывает
 * utilio.cc; при переезде сервера константу нужно обновить вместе с DNS.
 */
const val API_SERVER_HOST = "utilio.cc"

/** IPv4 API-сервера для [API_SERVER_HOST]. Публичный адрес, не секрет. */
const val API_SERVER_IP = "193.233.245.95"

private fun apiServerIpForHost(host: String): String? {
    if (host.equals(API_SERVER_HOST, ignoreCase = true)) return API_SERVER_IP
    return ipFromSslipHost(host)
}

/**
 * Адрес нашего API-сервера, если он закодирован в имени хоста.
 *
 * **Зачем отдельно от [apiServerRouteOf].** Тот же разбор нужен сетевому слою,
 * чтобы **не спрашивать DNS** про имя, в котором адрес уже есть: под VPN
 * DNS-сервер туннеля может не отвечать, и тогда резолв висит до таймаута
 * (проверено на устройстве: `10.91.0.1` первым в списке, 48 секунд ожидания,
 * запросы к API падают). Обе задачи решает один разбор — держать две копии
 * значило бы разойтись при первой правке.
 *
 * `null` — адрес не закодирован (обычный домен): тогда резолв неизбежен, и
 * трогать его нельзя.
 */
fun apiServerIpOf(baseUrl: String): String? {
    val host = hostOf(baseUrl) ?: return null
    return apiServerIpForHost(host)
}

/** Подпись записи: пользователь должен понимать, что это за строка в списке. */
const val API_SERVER_LABEL = "Сервер приложения"

/** Хост из URL: без схемы, порта, пути и учётных данных. `null` — не разобрать. */
private fun hostOf(baseUrl: String): String? {
    val afterScheme = baseUrl.substringAfter("://", missingDelimiterValue = "")
    if (afterScheme.isEmpty()) return null
    // Учётные данные и порт отбрасываем: нужен только хост.
    val hostPort = afterScheme.substringBefore('/').substringAfter('@')
    val host = hostPort.substringBefore(':')
    return host.ifEmpty { null }
}

/**
 * IP из имени вида `194-87-252-181.sslip.io`.
 *
 * Требуем РОВНО четыре октета и ровно домен `sslip.io`: `a.194-87-252-181.sslip.io`
 * кодирует другой адрес, и принять его значило бы исключить из туннеля чужой
 * хост. Октеты вне 0…255 тоже отвергаем — иначе `BypassRoute` понёс бы мусор.
 */
private fun ipFromSslipHost(host: String): String? {
    // DNS регистронезависим, и имя может прийти в любом регистре. Сравнение
    // суффикса строго по написанию пропускало бы `194-87-252-181.SSLIP.IO` —
    // а такой хост указывает ровно на тот же адрес.
    val lower = host.lowercase()
    val suffix = ".sslip.io"
    if (!lower.endsWith(suffix)) return null
    val encoded = lower.removeSuffix(suffix)
    val octets = encoded.split('-')
    if (octets.size != 4) return null
    val numbers = octets.map { it.toIntOrNull() ?: return null }
    if (numbers.any { it !in 0..255 }) return null
    return numbers.joinToString(".")
}
