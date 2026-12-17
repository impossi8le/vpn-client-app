package com.impossi8le.vpnapp.feature.auth

/**
 * Проверка входящей ссылки входа.
 *
 * **Зачем это вообще нужно.** Вход идёт по кастомной схеме `vpnapp://login`, а
 * кастомную схему на Android не «закрепляет» за приложением никто: любой APK
 * может объявить её у себя. Полноценная защита — Android App Links (`https://`
 * плюс `assetlinks.json`), но она требует домена, которого пока нет.
 *
 * Что остаётся, когда домена нет: **не полагаться на схему как на доказательство**.
 * Ссылка не должна сообщать приложению ничего, что давало бы сессию. Проверяем,
 * что пришедший код совпадает с тем, который мы сами только что сгенерировали:
 * чужой или устаревший код отбрасывается.
 *
 * Чего это НЕ даёт: перехватить ссылку и показать фишинговый экран чужое
 * приложение всё ещё может. Но получить из этого сессию — нет: `secret`
 * остаётся на устройстве и в ссылке не передаётся (контракт §1).
 *
 * **Второй параметр — код подтверждения.** Бот показывает пользователю
 * шестизначный `device_nonce`, и раньше его приходилось набирать руками здесь.
 * Ссылка из бота (`vpnapp://login?code=<public_code>&nonce=<device_nonce>`)
 * несёт его рядом с кодом операции: приложение достаёт код и подставляет в поле
 * само. Значение принимается ТОЛЬКО при совпавшем коде операции — иначе
 * сторонний APK, объявивший нашу схему, диктовал бы приложению код подтверждения
 * для чужой операции.
 */
object DeepLinkGuard {

    /** Схема и хост, которые мы объявили в манифесте. */
    const val SCHEME = "vpnapp"
    const val HOST = "login"

    /** Код операции: по нему ссылка сверяется с начатым входом. */
    private const val CODE_PARAM = "code"

    /**
     * Код подтверждения (`device_nonce`), который бот иначе показывал бы
     * цифрами для ручного ввода.
     */
    private const val NONCE_PARAM = "nonce"

    /** Код подтверждения всегда шестизначный (контракт §2). */
    private const val NONCE_LENGTH = 6

    /**
     * Код из ссылки, если она нам подходит.
     *
     * @param uri входящая ссылка из намерения.
     * @param expectedCode код операции, начатой ЭТИМ приложением. `null`, если
     *   операция ещё не начата или уже завершена — тогда ссылку принимать некуда.
     */
    fun publicCodeFrom(uri: String?, expectedCode: String?): String? {
        if (uri == null || expectedCode == null) return null
        if (!uri.startsWith("$SCHEME://$HOST")) return null

        val code = extractParam(uri, CODE_PARAM) ?: return null

        // Совпадение с ожидаемым кодом — единственное, что делает ссылку
        // осмысленной. Без этого сторонний APK, объявивший нашу схему, мог бы
        // подсунуть свой код и увести пользователя в чужую операцию входа.
        return if (code == expectedCode) code else null
    }

    /**
     * Код подтверждения из ссылки — если её код операции совпал с ожидаемым.
     *
     * Отдельная точка входа от [publicCodeFrom], а не второй возвращаемый
     * параметр: вызывающему нужен ровно этот результат, а не сама проверка
     * ссылки. Гейт тот же — сначала [publicCodeFrom], и только затем `nonce`.
     * Так подмена кода подтверждения чужой ссылкой невозможна по построению.
     *
     * @return шесть цифр из ссылки или `null`, если ссылка не наша, код операции
     *   не совпал, параметра нет, или он не похож на код подтверждения.
     */
    fun nonceFrom(uri: String?, expectedCode: String?): String? {
        // Гейт по коду операции: без совпадения ссылка не наша, и `nonce` из неё
        // брать нельзя даже если по форме он правильный.
        val accepted = uri?.takeIf { publicCodeFrom(it, expectedCode) != null } ?: return null

        val nonce = extractParam(accepted, NONCE_PARAM) ?: return null
        // Шесть цифр — ровно то, что ждёт поле ввода (filter(Char::isDigit).take(6))
        // и контракт §2. Всё прочее — заведомо неверный ввод, и подставлять его
        // в поле значило бы показать мусор вместо кода.
        return nonce.takeIf { it.length == NONCE_LENGTH && it.all(Char::isDigit) }
    }

    // --- Одноразовый билет входа из бота (handoff) ---

    /** Хост кастомной схемы для билета: `vpnapp://handoff?ticket=<token>`. */
    const val HANDOFF_HOST = "handoff"

    /** Домен HTTPS-ссылки (App Link): `https://utilio.cc/a/<token>`. */
    const val HANDOFF_HTTPS_HOST = "utilio.cc"
    private const val HANDOFF_HTTPS_HOST_WWW = "www.utilio.cc"
    private const val HANDOFF_HTTPS_PATH_PREFIX = "/a/"

    /** Имя параметра с билетом в кастомной схеме. */
    private const val TICKET_PARAM = "ticket"

    /**
     * Билет — URL-safe base64 без выравнивания. Номинально 43 символа, но
     * принимаем 32..128: запас на будущую длину секрета, не расширяя алфавит.
     */
    private val TICKET_PATTERN = Regex("^[A-Za-z0-9_-]{32,128}$")

    /**
     * Билет входа из ссылки бота, если ссылка нам подходит.
     *
     * Принимаются ровно два вида:
     *  - `vpnapp://handoff?ticket=<token>` (доп. параметры запроса не мешают);
     *  - `https://utilio.cc/a/<token>` (и тот же адрес с `www.`, как в манифесте).
     *
     * Всё остальное отбрасывается: чужая схема или хост, другой путь, порт или
     * userinfo в authority, лишние сегменты пути, query/fragment у HTTPS-ссылки
     * и билет не из разрешённого алфавита. Разбор намеренно строковый, без
     * `android.net.Uri`: проверка должна прогоняться JVM-тестом.
     *
     * @return проверенный билет или `null`. Сам билет — одноразовый секрет,
     *   сессию даёт только его обмен на сервере (`/auth/handoff/redeem`).
     */
    fun handoffTicketFrom(uri: String?): String? {
        if (uri.isNullOrEmpty()) return null
        return when {
            uri.startsWith("$SCHEME://") -> customSchemeHandoffTicket(uri)
            uri.startsWith("https://") -> httpsHandoffTicket(uri)
            else -> null
        }
    }

    private fun customSchemeHandoffTicket(uri: String): String? {
        val afterScheme = uri.removePrefix("$SCHEME://")
        val authorityEnd = afterScheme.indexOfFirst { it == '?' || it == '#' || it == '/' }
        val authority = if (authorityEnd >= 0) afterScheme.substring(0, authorityEnd) else afterScheme
        if (authority != HANDOFF_HOST) return null
        // Путь и фрагмент без query не принимаем: билет живёт только в query.
        if (authorityEnd < 0 || afterScheme[authorityEnd] != '?') return null

        val ticket = extractParam(uri, TICKET_PARAM) ?: return null
        return ticket.takeIf { TICKET_PATTERN.matches(it) }
    }

    private fun httpsHandoffTicket(uri: String): String? {
        val afterScheme = uri.removePrefix("https://")
        val authorityEnd = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
        if (authorityEnd <= 0) return null
        val authority = afterScheme.substring(0, authorityEnd)
        // Точное сравнение: без порта, userinfo, заглавных букв и поддоменов.
        if (authority != HANDOFF_HTTPS_HOST && authority != HANDOFF_HTTPS_HOST_WWW) return null

        val remainder = afterScheme.substring(authorityEnd)
        // Query и fragment у App Link не ожидаются — отвергаем, а не угадываем.
        if (remainder.indexOfFirst { it == '?' || it == '#' } >= 0) return null
        if (!remainder.startsWith(HANDOFF_HTTPS_PATH_PREFIX)) return null

        val ticket = remainder.removePrefix(HANDOFF_HTTPS_PATH_PREFIX)
        return ticket.takeIf { TICKET_PATTERN.matches(it) }
    }

    /**
     * Разбор параметра из URI без внешних зависимостей.
     *
     * Намеренно не `android.net.Uri`: эта проверка должна быть проверяема
     * юнит-тестом на JVM, а не только на устройстве.
     */
    private fun extractParam(uri: String, name: String): String? {
        // Фрагмент отбрасываем: `code` до `#` — тот же параметр, а `nonce` после
        // `#` нам не принадлежит (у фрагмента своё назначение).
        val query = uri.substringAfter('?', missingDelimiterValue = "").substringBefore('#')
        if (query.isEmpty()) return null
        return query.split('&')
            .map { it.split('=', limit = 2) }
            .firstOrNull { it.size == 2 && it[0] == name }
            ?.get(1)
            ?.takeIf { it.isNotEmpty() }
    }
}
