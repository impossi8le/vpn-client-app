package com.impossi8le.vpnapp.domain.tunnel

/**
 * Сколько времени ядро ждёт ответа от одного `remote`, прежде чем взять следующий.
 *
 * **Почему это вообще правится.** У OpenVPN 3 это значение по умолчанию — 10
 * секунд (`ClientOptions::server_poll_timeout_ = 10`). На мобильной сети
 * рукопожатие с живым, но медленным узлом легко занимает больше: в отчётах
 * видно, как через 10 секунд ядро уходит на следующий адрес, хотя первый ещё
 * мог ответить. С `remote-random` и тремя адресами это превращается в «ни один
 * сервер не подошёл», хотя все три живы.
 *
 * **Почему не бесконечно.** Каждый лишний шаг — это секунды ожидания на
 * мёртвом узле. 15 секунд — компромисс: даёт медленному рукопожатию запас, но
 * три мёртвых адреса всё ещё укладываются в 45 секунд, а не в минуту с лишним.
 *
 * Значение добавляется в профиль ТОЛЬКО если его там нет: сервер вправе
 * задать своё, и переписывать его решение нельзя.
 */
object ProfileBudget {

    /** Запас на один `remote`; см. объяснение выше. */
    const val SERVER_POLL_TIMEOUT_SECONDS = 15

    private val directive = Regex(
        pattern = """(?im)^[ \t]*server-poll-timeout[ \t]+\S+""",
    )

    /**
     * Вернуть профиль с `server-poll-timeout`, если директива уже не задана.
     *
     * Пустой профиль не трогаем: добавлять директиву в мусор значило бы
     * превращать ошибку разбора в «валидный» на вид конфиг.
     */
    fun withServerPollTimeout(
        profile: String,
        seconds: Int = SERVER_POLL_TIMEOUT_SECONDS,
    ): String {
        if (profile.isBlank()) return profile
        if (directive.containsMatchIn(profile)) return profile
        val separator = if (profile.endsWith("\n")) "" else "\n"
        return profile + separator + "server-poll-timeout $seconds\n"
    }
}
