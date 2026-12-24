package com.impossi8le.vpnapp.cabinet

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Разбор ответов `/api/v1/...`: без него нативный вход молча ломался бы. */
class CabinetApiTest {

    private lateinit var server: MockWebServer

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    private fun api() = CabinetApi(baseUrl = server.url("/").toString().trimEnd('/'))

    @Test
    fun `verify читает токен, срок и chat_id`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"token":"tok","expires_at":"2026-12-31T00:00:00Z","created":false,
                   "account":{"id":7,"chat_id":42,"mail":"u@example.com"}}""",
            ),
        )

        val session = api().verify("u@example.com", "123456").getOrThrow()

        assertEquals("tok", session.token)
        assertEquals(42L, session.chatId)
        assertEquals("u@example.com", session.mail)
    }

    @Test
    fun `verify без expires_at берёт запасной срок 60 дней`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"token":"tok","created":false,
                   "account":{"id":7,"chat_id":42,"mail":"u@example.com"}}""",
            ),
        )

        val before = System.currentTimeMillis() / 1000
        val session = api().verify("u@example.com", "123456").getOrThrow()
        val after = System.currentTimeMillis() / 1000
        val sixtyDays = 60L * 24 * 3600

        assertTrue(session.expiresAtEpochSeconds in (before + sixtyDays)..(after + sixtyDays))
    }

    @Test
    fun `regions читает цели, профили и лимит`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"current_region":"nl",
                   "profiles":[{"id":17,"filename":"NLclient1.ovpn"}],
                   "targets":[{"target":"GE_CLUSTER","region":"ge","title":"Германия",
                               "available":true,"current":false}],
                   "limits":{"allowed":2,"remaining":1,"window_days":7}}""",
            ),
        )

        val options = api().regions("tok").getOrThrow()

        assertEquals("nl", options.currentRegion)
        assertEquals("GE_CLUSTER", options.targets.single().target)
        assertEquals("17", options.profiles.single().id)
        assertEquals(1, options.remaining)
    }

    @Test
    fun `regions читает страну и срок у каждого ключа`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"current_region":"nl",
                   "profiles":[{"id":17,"filename":"NLclient1.ovpn","region":"nl","expiration_date":"2026-12-01"},
                               {"id":18,"filename":"AUclient27.ovpn","region":"au","expiration_date":"2026-12-05"}],
                   "targets":[{"target":"AU_CLUSTER","region":"au","title":"Австрия",
                               "available":true,"current":false}],
                   "limits":{"allowed":2,"remaining":1,"window_days":7}}""",
            ),
        )

        val options = api().regions("tok").getOrThrow()

        assertEquals(listOf("nl", "au"), options.profiles.map { it.region })
        assertEquals("2026-12-05", options.profiles[1].expirationDate)
    }

    @Test
    fun `regions понимает старый ответ с одним профилем`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"current_region":"nl",
                   "profile":{"id":17,"filename":"NLclient1.ovpn"},
                   "targets":[],"limits":{}}""",
            ),
        )

        val options = api().regions("tok").getOrThrow()

        assertEquals("NLclient1.ovpn", options.profiles.single().filename)
        assertEquals("nl", regionCodeFromFilename(options.profiles.single().filename))
    }

    @Test
    fun `отказ API сохраняет код и попытки`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"code":"invalid_code","message":"no","attempts_left":3}}"""),
        )

        val error = api().verify("u@example.com", "000000").exceptionOrNull()

        assertTrue(error is CabinetException)
        assertEquals("invalid_code", (error as CabinetException).error.code)
        assertEquals(3, error.error.attemptsLeft)
    }

    @Test
    fun `issueHandoff читает web-ссылку входа`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"url":"https://utilio.cc/h/ticket-1","audience":"web","expires_at":"2026-12-24T12:02:00Z"}""",
            ),
        )

        val url = api().issueHandoff("tok").getOrThrow()

        assertEquals("https://utilio.cc/h/ticket-1", url)
        assertEquals("/api/v1/auth/handoff/issue", server.takeRequest().path)
    }

    @Test
    fun `issueHandoff отвергает пустую ссылку`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"url":""}"""))

        val error = api().issueHandoff("tok").exceptionOrNull()

        assertTrue(error is CabinetException)
        assertEquals("invalid_response", (error as CabinetException).error.code)
    }
}
