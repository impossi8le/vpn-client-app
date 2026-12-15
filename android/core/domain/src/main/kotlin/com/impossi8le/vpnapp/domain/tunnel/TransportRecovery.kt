package com.impossi8le.vpnapp.domain.tunnel

/**
 * Состояние восстановления ТРАНСПОРТА после смены сети.
 *
 * Отдельно от [StallRecoveryState]: залипание — это «туннель поднят, ответов
 * нет», а смена сети — «сокет остался в прежней сети». Лечатся они по-разному:
 * залипание перезапуском, смена сети — переподключением транспорта без разбора
 * интерфейса (так делает клиент OpenVPN для Android: на `network-change`
 * приходит SIGUSR1, TUN при этом сохраняется).
 */
data class TransportRecoveryState(
    /** Транспорт приостановлен, потому что сети нет вовсе. */
    val paused: Boolean = false,
    /** Когда последний раз просили ядро переподключиться или подтвердили CONNECTED. */
    val lastReconnectAtMillis: Long? = null,
    /** Когда пропала последняя физическая сеть. */
    val lostAtMillis: Long? = null,
) {
    companion object {
        val Initial = TransportRecoveryState()
    }
}

/** Что сделать с транспортом по очередному событию. */
sealed interface TransportAction {
    /** Ничего: событие уже обработано или ещё рано. */
    data object None : TransportAction

    /** Переподключить транспорт, сохранив TUN. */
    data object Reconnect : TransportAction

    /** Приостановить сессию: писать некуда, а интерфейс пусть живёт. */
    data object Pause : TransportAction

    /** Возобновить приостановленную сессию. */
    data object Resume : TransportAction
}

data class TransportRecoveryOutcome(
    val action: TransportAction,
    val state: TransportRecoveryState,
)

/**
 * Правило реакции на смену сети, снятое с клиента OpenVPN для Android.
 *
 * **Почему не полный перезапуск.** `stop()` + `connect()` разбирает TUN и
 * создаёт его заново: это секунды, окно без защиты и риск отказа `establish()`.
 * OpenVPN 3 умеет дешевле — `reconnect(seconds)`: транспорт пересоздаётся,
 * сокет заново проходит `socket_protect`, интерфейс остаётся. Поэтому смена
 * сети ведёт к [TransportAction.Reconnect], а не к новому туннелю.
 *
 * **Почему пауза, а не бесконечные попытки.** Когда сети нет вовсе, ядро
 * продолжает писать в мёртвый сокет — в отчётах это тысячи строк
 * `UDP send exception: send: Network is unreachable` (issue #58/#66). Клиент
 * OpenVPN в этом случае ждёт [PAUSE_AFTER_NETWORK_LOST_MILLIS] и приостанавливает
 * сессию, сохраняя TUN: так прекращается мусор в журнале, а возвращение сети
 * стоит одного `resume()`.
 *
 * **Почему debounce.** Пара `onLost` + `onAvailable` — это один переезд, а не
 * два. Без паузы между действиями ядро получало бы `reconnect` дважды подряд,
 * и второй сбросил бы уже начатое рукопожатие.
 */
object TransportRecoveryPolicy {

    /** Не дёргать ядро чаще: пара событий «потеряли/нашли» — один переезд. */
    const val RECONNECT_DEBOUNCE_MILLIS = 5_000L

    /**
     * Сколько ждать возвращения сети, прежде чем приостановить сессию.
     *
     * В клиенте OpenVPN это 20 секунд; здесь 10 — компромисс: короткий переезд
     * Wi-Fi ↔ LTE укладывается, а мёртвый сокет не заваливает журнал сотнями
     * строк. Пауза не рвёт TUN, поэтому цена ошибки — одно `resume()`.
     */
    const val PAUSE_AFTER_NETWORK_LOST_MILLIS = 10_000L

    /** Сеть появилась (или сменилась). */
    fun onNetworkAvailable(
        state: TransportRecoveryState,
        nowMillis: Long,
    ): TransportRecoveryOutcome {
        val cleared = state.copy(lostAtMillis = null)
        if (state.paused) {
            return TransportRecoveryOutcome(
                action = TransportAction.Resume,
                state = cleared.copy(
                    paused = false,
                    lastReconnectAtMillis = nowMillis,
                ),
            )
        }

        val last = state.lastReconnectAtMillis
        if (last != null && nowMillis - last < RECONNECT_DEBOUNCE_MILLIS) {
            return TransportRecoveryOutcome(TransportAction.None, cleared)
        }

        return TransportRecoveryOutcome(
            action = TransportAction.Reconnect,
            state = cleared.copy(lastReconnectAtMillis = nowMillis),
        )
    }

    /**
     * Ядро сообщило CONNECTED: соединение снова живо.
     *
     * Это снимает паузу и НАЧИНАЕТ ОКНО DEBOUNCE ЗАНОВО. Сетевые колбэки
     * приходят в ответ на наше же переподключение (в отчёте 15.12.2026 —
     * сразу после каждого CONNECTED). Если отсчёт не возобновить, такой эхо-
     * колбэк снова просит reconnect, и получается бесконечный цикл
     * CONNECTED → «сеть сменилась» → RECONNECTING → CONNECTED.
     */
    fun onConnected(state: TransportRecoveryState, nowMillis: Long): TransportRecoveryState =
        state.copy(
            paused = false,
            lostAtMillis = null,
            lastReconnectAtMillis = nowMillis,
        )

    /** Одна из физических сетей пропала, но другая ещё есть. */
    fun onNetworkMoved(
        state: TransportRecoveryState,
        nowMillis: Long,
    ): TransportRecoveryOutcome {
        val cleared = state.copy(lostAtMillis = null)
        if (state.paused) return TransportRecoveryOutcome(TransportAction.None, cleared)

        val last = state.lastReconnectAtMillis
        if (last != null && nowMillis - last < RECONNECT_DEBOUNCE_MILLIS) {
            return TransportRecoveryOutcome(TransportAction.None, cleared)
        }

        return TransportRecoveryOutcome(
            action = TransportAction.Reconnect,
            state = cleared.copy(lastReconnectAtMillis = nowMillis),
        )
    }

    /** Физических сетей не осталось. */
    fun onNetworkLost(
        state: TransportRecoveryState,
        nowMillis: Long,
    ): TransportRecoveryOutcome {
        if (state.paused) return TransportRecoveryOutcome(TransportAction.None, state)
        return TransportRecoveryOutcome(
            action = TransportAction.None,
            state = state.copy(lostAtMillis = state.lostAtMillis ?: nowMillis),
        )
    }

    /**
     * Ядро пожаловалось, что сокет больше некуда писать.
     *
     * Это запасной путь: событие ConnectivityManager обычно приходит раньше.
     * Нужен он потому, что при активном VPN сеть по умолчанию — наша же, и
     * колбэк «сменилась сеть» может не сработать (issue #66).
     */
    fun onDeadSocket(
        state: TransportRecoveryState,
        nowMillis: Long,
    ): TransportRecoveryOutcome {
        if (state.paused) return TransportRecoveryOutcome(TransportAction.None, state)

        val last = state.lastReconnectAtMillis
        if (last != null && nowMillis - last < RECONNECT_DEBOUNCE_MILLIS) {
            return TransportRecoveryOutcome(TransportAction.None, state)
        }

        return TransportRecoveryOutcome(
            action = TransportAction.Reconnect,
            state = state.copy(lastReconnectAtMillis = nowMillis),
        )
    }

    /**
     * Истёк срок ожидания: если сети всё ещё нет, пора приостановить сессию.
     *
     * @param hasNetwork появилась ли сеть к этому моменту.
     */
    fun onTick(
        state: TransportRecoveryState,
        nowMillis: Long,
        hasNetwork: Boolean,
    ): TransportRecoveryOutcome {
        if (state.paused) return TransportRecoveryOutcome(TransportAction.None, state)
        if (hasNetwork) {
            return TransportRecoveryOutcome(
                TransportAction.None,
                state.copy(lostAtMillis = null),
            )
        }

        val lostAt = state.lostAtMillis ?: return TransportRecoveryOutcome(
            TransportAction.None,
            state.copy(lostAtMillis = nowMillis),
        )
        if (nowMillis - lostAt < PAUSE_AFTER_NETWORK_LOST_MILLIS) {
            return TransportRecoveryOutcome(TransportAction.None, state)
        }

        return TransportRecoveryOutcome(
            action = TransportAction.Pause,
            state = state.copy(paused = true, lostAtMillis = null),
        )
    }
}
