package com.impossi8le.vpnapp.domain.diagnostics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Причина сбоя — словами, понятными человеку (issue #64).
 *
 * Ядро пишет `Session invalidated: KEEPALIVE_TIMEOUT`, экран молчал. Эти строки
 * взяты из настоящих отчётов с устройства, а не придуманы.
 */
class EngineFailureReasonTest {

    @Test
    fun `таймаут сервера — «сервер не отвечает», а не «сессия прервана»`() {
        // Оба маркера в одной строке: точная причина — таймаут.
        assertEquals(
            "Сервер не отвечает",
            describeEngineFailure("Session invalidated: KEEPALIVE_TIMEOUT"),
        )
    }

    @Test
    fun `молчащий сервер распознан по строке из настоящего отчёта`() {
        // Так выглядит самый частый отказ: сервер не ответил, ядро перебирает
        // адреса. Раньше эта строка не распознавалась вовсе, и экран молчал.
        assertEquals(
            "Сервер не отвечает",
            describeEngineFailure("Server poll timeout, trying next remote entry..."),
        )
    }

    @Test
    fun `отказ авторизации назван своим именем`() {
        assertEquals(
            "Сервер отклонил доступ — проверьте подписку",
            describeEngineFailure("AUTH_FAILED"),
        )
    }

    @Test
    fun `отказ согласования соединения распознан по строке из отчёта 05_11`() {
        assertEquals(
            "Сервер не смог согласовать соединение — попробуйте другой конфиг",
            describeEngineFailure("Session invalidated: KEV_NEGOTIATE_ERROR"),
        )
    }

    @Test
    fun `сбой рукопожатия отделён от таймаута`() {
        assertEquals(
            "Не удалось установить защищённое соединение",
            describeEngineFailure("TLS handshake failed"),
        )
    }

    @Test
    fun `пропажа сети видна отдельно`() {
        assertEquals(
            "Нет доступа к сети",
            describeEngineFailure("UDP send exception: send: Network is unreachable"),
        )
    }

    @Test
    fun `отказ защиты сокета не выдаёт себя за отказ сервера`() {
        assertEquals(
            "Система не дала защитить соединение — переподключитесь",
            describeEngineFailure("Transport Error: socket_protect error (UDP)"),
        )
    }

    @Test
    fun `мёртвый TUN назван отдельно`() {
        assertEquals(
            "Туннель перестал принимать трафик",
            describeEngineFailure("TUN write exception: write_some: I/O error"),
        )
    }

    @Test
    fun `обычная строка причины не выдумывает`() {
        assertNull(
            describeEngineFailure("event: name=CONNECTED error=false fatal=false info="),
            "молчать честнее, чем показать причину, которой нет",
        )
    }
}