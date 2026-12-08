package com.impossi8le.vpnapp.domain.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Бюджет на один `remote`: медленное рукопожатие не должно проигрывать
 * следующему адресу только потому, что ядро ждёт 10 секунд по умолчанию.
 */
class ProfileBudgetTest {

    @Test
    fun `в профиль без директивы добавляется 15 секунд`() {
        val result = ProfileBudget.withServerPollTimeout("client\ndev tun\n")

        assertTrue(result.contains("server-poll-timeout 15"))
        assertTrue(result.startsWith("client\ndev tun\n"))
    }

    @Test
    fun `директиву сервера не переписываем`() {
        val profile = "client\nserver-poll-timeout 5\nremote 1.2.3.4 1194\n"

        assertEquals(profile, ProfileBudget.withServerPollTimeout(profile))
    }

    @Test
    fun `директива с ведущими пробелами тоже считается заданной`() {
        val profile = "client\n  server-poll-timeout 30\n"

        assertEquals(profile, ProfileBudget.withServerPollTimeout(profile))
    }

    @Test
    fun `пустой профиль не превращается в валидный`() {
        assertEquals("", ProfileBudget.withServerPollTimeout(""))
        assertEquals("   \n", ProfileBudget.withServerPollTimeout("   \n"))
    }

    @Test
    fun `профиль без перевода строки в конце не склеивается`() {
        val result = ProfileBudget.withServerPollTimeout("client")

        assertEquals("client\nserver-poll-timeout 15\n", result)
    }
}
