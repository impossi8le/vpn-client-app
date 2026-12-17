package com.impossi8le.vpnapp.feature.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Ссылка входа не должна давать сессию постороннему.
 *
 * Кастомную схему на Android не закрепляет за приложением никто: любой APK может
 * объявить `vpnapp://login` у себя. Полноценная защита — App Links с доменом, но
 * пока домена нет, остаётся не доверять ссылке и сверять код с тем, который мы
 * сами сгенерировали.
 */
class DeepLinkGuardTest {

    @Test
    fun `совпавший код принимается`() {
        val uri = "vpnapp://login?code=a7f3c9d2e1b4"
        assertEquals("a7f3c9d2e1b4", DeepLinkGuard.publicCodeFrom(uri, "a7f3c9d2e1b4"))
    }

    @Test
    fun `чужой код отбрасывается`() {
        // Стороннее приложение объявило нашу схему и подсунуло свой код: если его
        // принять, пользователь уйдёт в чужую операцию входа.
        val uri = "vpnapp://login?code=attacker_code"
        assertNull(DeepLinkGuard.publicCodeFrom(uri, "a7f3c9d2e1b4"))
    }

    @Test
    fun `ссылка без ожидаемой операции отбрасывается`() {
        // Если вход не начинался, принимать ссылку некуда.
        assertNull(DeepLinkGuard.publicCodeFrom("vpnapp://login?code=x", expectedCode = null))
    }

    @Test
    fun `пустая ссылка отбрасывается`() {
        assertNull(DeepLinkGuard.publicCodeFrom(null, "a7f3c9d2e1b4"))
        assertNull(DeepLinkGuard.publicCodeFrom("", "a7f3c9d2e1b4"))
    }

    @Test
    fun `чужая схема отбрасывается`() {
        assertNull(
            DeepLinkGuard.publicCodeFrom("evil://login?code=a7f3c9d2e1b4", "a7f3c9d2e1b4"),
        )
    }

    @Test
    fun `чужой хост отбрасывается`() {
        assertNull(
            DeepLinkGuard.publicCodeFrom("vpnapp://steal?code=a7f3c9d2e1b4", "a7f3c9d2e1b4"),
        )
    }

    @Test
    fun `ссылка без кода отбрасывается`() {
        assertNull(DeepLinkGuard.publicCodeFrom("vpnapp://login", "a7f3c9d2e1b4"))
        assertNull(DeepLinkGuard.publicCodeFrom("vpnapp://login?other=1", "a7f3c9d2e1b4"))
    }

    @Test
    fun `пустой код отбрасывается`() {
        assertNull(DeepLinkGuard.publicCodeFrom("vpnapp://login?code=", "a7f3c9d2e1b4"))
    }

    @Test
    fun `лишние параметры не мешают`() {
        // Реальная ссылка из бота может нести и другие поля.
        val uri = "vpnapp://login?foo=1&code=a7f3c9d2e1b4&bar=2"
        assertEquals("a7f3c9d2e1b4", DeepLinkGuard.publicCodeFrom(uri, "a7f3c9d2e1b4"))
    }

    @ParameterizedTest(name = "схема {0} не проходит")
    @ValueSource(strings = ["http://login", "https://login", "VPNAPP://login", "vpnapp:/login"])
    fun `похожие но чужие схемы не проходят`(prefix: String) {
        // Похожесть строки не должна приниматься за совпадение: сравнение точное.
        assertNull(DeepLinkGuard.publicCodeFrom("$prefix?code=a7f3c9d2e1b4", "a7f3c9d2e1b4"))
    }

    // --- Код подтверждения из ссылки (вход одним нажатием) ---

    @Test
    fun `код подтверждения берётся из ссылки с совпавшим кодом операции`() {
        val uri = "vpnapp://login?code=a7f3c9d2e1b4&nonce=482109"
        assertEquals("482109", DeepLinkGuard.nonceFrom(uri, "a7f3c9d2e1b4"))
    }

    @Test
    fun `код подтверждения не берётся из ссылки с чужим кодом операции`() {
        // Несущий случай: ссылка с нашим `nonce`, но чужим `code` — это попытка
        // подсунуть код подтверждения для операции, начатой не нами.
        val uri = "vpnapp://login?code=attacker_code&nonce=482109"
        assertNull(DeepLinkGuard.nonceFrom(uri, "a7f3c9d2e1b4"))
    }

    @Test
    fun `ссылка без кода подтверждения даёт null`() {
        assertNull(DeepLinkGuard.nonceFrom("vpnapp://login?code=a7f3c9d2e1b4", "a7f3c9d2e1b4"))
    }

    @Test
    fun `код подтверждения не из шести цифр отбрасывается`() {
        // Поле ждёт ровно шесть цифр (filter(Char::isDigit).take(6)); подставлять
        // в него что-то другое значит показать мусор.
        assertNull(DeepLinkGuard.nonceFrom("vpnapp://login?code=c&nonce=4821", "c"))
        assertNull(DeepLinkGuard.nonceFrom("vpnapp://login?code=c&nonce=4821099", "c"))
        assertNull(DeepLinkGuard.nonceFrom("vpnapp://login?code=c&nonce=48a109", "c"))
        assertNull(DeepLinkGuard.nonceFrom("vpnapp://login?code=c&nonce=", "c"))
    }

    @Test
    fun `пустая ссылка и отсутствие ожидаемого кода дают null для кода подтверждения`() {
        assertNull(DeepLinkGuard.nonceFrom(null, "a7f3c9d2e1b4"))
        assertNull(DeepLinkGuard.nonceFrom("vpnapp://login?code=c&nonce=482109", null))
    }

    // --- Одноразовый билет входа (handoff): vpnapp://handoff и https://utilio.cc/a/ ---

    private val ticket = "Ab_9-".repeat(8) + "xyz" // 43 символа, URL-safe base64

    @Test
    fun `билет из кастомной схемы принимается`() {
        assertEquals(ticket, DeepLinkGuard.handoffTicketFrom("vpnapp://handoff?ticket=$ticket"))
    }

    @Test
    fun `лишние параметры и фрагмент не мешают билету кастомной схемы`() {
        assertEquals(
            ticket,
            DeepLinkGuard.handoffTicketFrom("vpnapp://handoff?foo=1&ticket=$ticket&bar=2#frag"),
        )
    }

    @Test
    fun `билет из HTTPS App Link принимается только с проверяемым доменом`() {
        assertEquals(ticket, DeepLinkGuard.handoffTicketFrom("https://utilio.cc/a/$ticket"))
        // www.utilio.cc не резолвится и не отдаёт assetlinks — хост не принимаем.
        assertNull(DeepLinkGuard.handoffTicketFrom("https://www.utilio.cc/a/$ticket"))
    }

    @Test
    fun `длина билета от 32 до 128 символов`() {
        val min = "A".repeat(32)
        val max = "z".repeat(128)
        assertEquals(min, DeepLinkGuard.handoffTicketFrom("vpnapp://handoff?ticket=$min"))
        assertEquals(max, DeepLinkGuard.handoffTicketFrom("vpnapp://handoff?ticket=$max"))
        assertEquals(min, DeepLinkGuard.handoffTicketFrom("https://utilio.cc/a/$min"))
        assertEquals(max, DeepLinkGuard.handoffTicketFrom("https://utilio.cc/a/$max"))
        assertNull(DeepLinkGuard.handoffTicketFrom("vpnapp://handoff?ticket=${"A".repeat(31)}"))
        assertNull(DeepLinkGuard.handoffTicketFrom("vpnapp://handoff?ticket=${"A".repeat(129)}"))
        assertNull(DeepLinkGuard.handoffTicketFrom("https://utilio.cc/a/${"A".repeat(31)}"))
        assertNull(DeepLinkGuard.handoffTicketFrom("https://utilio.cc/a/${"A".repeat(129)}"))
    }

    @Test
    fun `билет не из URL-safe base64 отбрасывается`() {
        val bad = listOf(
            "A".repeat(42) + "+",
            "A".repeat(42) + "/",
            "A".repeat(42) + "=",
            "A".repeat(42) + ".",
            "A".repeat(42) + " ",
            "A".repeat(38) + "%3D%3D",
            "A".repeat(40) + "юя",
        )
        for (token in bad) {
            assertNull(DeepLinkGuard.handoffTicketFrom("vpnapp://handoff?ticket=$token"), token)
            assertNull(DeepLinkGuard.handoffTicketFrom("https://utilio.cc/a/$token"), token)
        }
    }

    @ParameterizedTest(name = "{0} не является билетом handoff")
    @ValueSource(
        strings = [
            "https://evil.com/a/",
            "https://utilio.cc.evil.com/a/",
            "https://evil.utilio.cc/a/",
            "https://app.utilio.cc/a/",
            "https://utilio.cc/b/",
            "https://utilio.cc/login/",
            "http://utilio.cc/a/",
            "HTTPS://utilio.cc/a/",
            "https://utilio.cc@evil.com/a/",
            "https://evil.com@utilio.cc/a/",
            "https://utilio.cc:443/a/",
            "https://utilio.cc/a//",
            "https://utilio.cc",
            "https://utilio.cc/",
            "vpnapp://login?code=a7f3c9d2e1b4&ticket=",
            "vpnapp://handoff",
            "vpnapp://handoff?other=",
            "vpnapp://handoff//",
            "vpnapp://handoff#ticket=",
            "vpnapp://handoff.evil?ticket=",
            "vpnapp://user@handoff?ticket=",
            "vpnapp://handoff:80?ticket=",
            "VPNAPP://handoff?ticket=",
            "evil://handoff?ticket=",
            "garbage",
            "",
        ],
    )
    fun `чужие хосты пути схемы и мусор отбрасываются`(prefix: String) {
        assertNull(DeepLinkGuard.handoffTicketFrom(prefix + ticket))
        assertNull(DeepLinkGuard.handoffTicketFrom(prefix))
    }

    @Test
    fun `HTTPS-ссылка с лишним путём query или fragment отбрасывается`() {
        assertNull(DeepLinkGuard.handoffTicketFrom("https://utilio.cc/a/"))
        assertNull(DeepLinkGuard.handoffTicketFrom("https://utilio.cc/a/$ticket/extra"))
        assertNull(DeepLinkGuard.handoffTicketFrom("https://utilio.cc/a/$ticket/"))
        assertNull(DeepLinkGuard.handoffTicketFrom("https://utilio.cc/a/$ticket?x=1"))
        assertNull(DeepLinkGuard.handoffTicketFrom("https://utilio.cc/a/$ticket#frag"))
    }

    @Test
    fun `кастомная схема без билета или с пустым билетом отбрасывается`() {
        assertNull(DeepLinkGuard.handoffTicketFrom("vpnapp://handoff?ticket="))
        assertNull(DeepLinkGuard.handoffTicketFrom("vpnapp://handoff?ticket"))
        assertNull(DeepLinkGuard.handoffTicketFrom("vpnapp://handoff?ticket=&ticket=$ticket"))
    }

    @Test
    fun `null и старые login-ссылки не дают билета handoff`() {
        assertNull(DeepLinkGuard.handoffTicketFrom(null))
        assertNull(DeepLinkGuard.handoffTicketFrom("vpnapp://login?code=a7f3c9d2e1b4"))
        assertNull(DeepLinkGuard.handoffTicketFrom("vpnapp://login?code=a7f3c9d2e1b4&ticket=$ticket"))
        assertNull(DeepLinkGuard.handoffTicketFrom("vpnapp://login?code=a7f3c9d2e1b4&nonce=482109"))
    }
}
