package com.impossi8le.vpnapp.domain.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Правило смены сети: что дешевле — переподключить транспорт, приостановить
 * сессию или подождать.
 *
 * Тест держит три обещания, ради которых правило и написано:
 *  - обычная смена сети НЕ разбирает туннель (Reconnect, а не перезапуск);
 *  - пара событий «потеряли/нашли» не превращается в два переподключения;
 *  - когда сети нет дольше порога, сессия приостанавливается, а не пишет
 *    в мёртвый сокет (issue #58/#66).
 */
class TransportRecoveryPolicyTest {

    @Test
    fun `новая сеть просит переподключить транспорт`() {
        val out = TransportRecoveryPolicy.onNetworkAvailable(
            TransportRecoveryState.Initial,
            nowMillis = 1_000L,
        )

        assertEquals(TransportAction.Reconnect, out.action)
        assertEquals(1_000L, out.state.lastReconnectAtMillis)
        assertFalse(out.state.paused)
    }

    @Test
    fun `пара событий подряд не даёт двух переподключений`() {
        val first = TransportRecoveryPolicy.onNetworkAvailable(
            TransportRecoveryState.Initial,
            nowMillis = 1_000L,
        )
        val second = TransportRecoveryPolicy.onNetworkMoved(
            first.state,
            nowMillis = 1_000L + TransportRecoveryPolicy.RECONNECT_DEBOUNCE_MILLIS - 1,
        )

        assertEquals(TransportAction.None, second.action)
    }

    @Test
    fun `после паузы возвращение сети будит сессию, а не перезапускает`() {
        val paused = TransportRecoveryState(paused = true)

        val out = TransportRecoveryPolicy.onNetworkAvailable(paused, nowMillis = 20_000L)

        assertEquals(TransportAction.Resume, out.action)
        assertFalse(out.state.paused)
    }

    @Test
    fun `без сети до порога правило ждёт`() {
        val lost = TransportRecoveryPolicy.onNetworkLost(
            TransportRecoveryState.Initial,
            nowMillis = 1_000L,
        )
        val early = TransportRecoveryPolicy.onTick(
            lost.state,
            nowMillis = 1_000L + TransportRecoveryPolicy.PAUSE_AFTER_NETWORK_LOST_MILLIS - 1,
            hasNetwork = false,
        )

        assertEquals(TransportAction.None, early.action)
        assertFalse(early.state.paused)
    }

    @Test
    fun `без сети после порога сессия приостанавливается`() {
        val lost = TransportRecoveryPolicy.onNetworkLost(
            TransportRecoveryState.Initial,
            nowMillis = 1_000L,
        )
        val late = TransportRecoveryPolicy.onTick(
            lost.state,
            nowMillis = 1_000L + TransportRecoveryPolicy.PAUSE_AFTER_NETWORK_LOST_MILLIS,
            hasNetwork = false,
        )

        assertEquals(TransportAction.Pause, late.action)
        assertTrue(late.state.paused)
    }

    @Test
    fun `сеть вернулась до порога — паузы не будет`() {
        val lost = TransportRecoveryPolicy.onNetworkLost(
            TransportRecoveryState.Initial,
            nowMillis = 1_000L,
        )
        val back = TransportRecoveryPolicy.onNetworkAvailable(lost.state, nowMillis = 5_000L)
        val tick = TransportRecoveryPolicy.onTick(
            back.state,
            nowMillis = 20_000L,
            hasNetwork = true,
        )

        assertEquals(TransportAction.Reconnect, back.action)
        assertEquals(TransportAction.None, tick.action)
        assertFalse(tick.state.paused)
    }

    @Test
    fun `жалоба ядра на мёртвый сокет просит переподключение, но не чаще debounce`() {
        val first = TransportRecoveryPolicy.onDeadSocket(
            TransportRecoveryState.Initial,
            nowMillis = 1_000L,
        )
        val repeat = TransportRecoveryPolicy.onDeadSocket(
            first.state,
            nowMillis = 1_000L + TransportRecoveryPolicy.RECONNECT_DEBOUNCE_MILLIS - 1,
        )

        assertEquals(TransportAction.Reconnect, first.action)
        assertEquals(TransportAction.None, repeat.action)
    }

    @Test
    fun `приостановленная сессия не переподключается по жалобе ядра`() {
        val out = TransportRecoveryPolicy.onDeadSocket(
            TransportRecoveryState(paused = true),
            nowMillis = 1_000L,
        )

        assertEquals(TransportAction.None, out.action)
        assertTrue(out.state.paused)
    }

    @Test
    fun `CONNECTED снимает паузу и глушит сетевое эхо своим окном debounce`() {
        val connected = TransportRecoveryPolicy.onConnected(
            TransportRecoveryState(paused = true, lostAtMillis = 1_000L),
            nowMillis = 50_000L,
        )

        assertFalse(connected.paused)
        assertNull(connected.lostAtMillis)
        val echo = TransportRecoveryPolicy.onNetworkMoved(connected, nowMillis = 50_100L)
        assertEquals(TransportAction.None, echo.action, "сразу после CONNECTED reconnect не нужен")
        assertTrue(echo.state.lastReconnectAtMillis == 50_000L, "отсчёт окна начинается с CONNECTED")

        val later = TransportRecoveryPolicy.onNetworkMoved(
            connected,
            nowMillis = 50_000L + TransportRecoveryPolicy.RECONNECT_DEBOUNCE_MILLIS,
        )
        assertEquals(TransportAction.Reconnect, later.action, "после окна реальная смена сети снова сработает")
    }
}
