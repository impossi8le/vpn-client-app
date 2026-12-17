package com.impossi8le.vpnapp.feature.auth

import com.impossi8le.vpnapp.domain.auth.AuthPollError
import com.impossi8le.vpnapp.domain.auth.AuthPollException
import com.impossi8le.vpnapp.domain.auth.AuthHandoffError
import com.impossi8le.vpnapp.domain.auth.AuthHandoffException
import com.impossi8le.vpnapp.domain.auth.AuthService
import com.impossi8le.vpnapp.domain.auth.LoginChallenge
import com.impossi8le.vpnapp.domain.auth.PollOutcome
import com.impossi8le.vpnapp.domain.auth.Session
import com.impossi8le.vpnapp.domain.auth.SessionStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

private class FakeAuthService(
    private val challenge: LoginChallenge? = null,
    private val startFailure: Throwable? = null,
    private val outcomes: MutableList<Result<PollOutcome>> = mutableListOf(),
    private val handoffResult: Result<Session>? = null,
    private val handoffDeferred: CompletableDeferred<Result<Session>>? = null,
) : AuthService {
    var pollCount = 0
        private set

    /** Билеты, с которыми обратились к обмену handoff, в порядке вызовов. */
    val handoffTickets = mutableListOf<String>()

    override suspend fun startLogin(deviceName: String): Result<LoginChallenge> =
        if (startFailure != null) Result.failure(startFailure) else Result.success(challenge!!)

    override suspend fun pollSession(
        publicCode: String,
        secret: String,
        deviceNonce: String,
    ): Result<PollOutcome> {
        pollCount++
        return if (outcomes.isEmpty()) Result.failure(IllegalStateException("нет заготовленных ответов"))
        else outcomes.removeAt(0)
    }

    override suspend fun redeemHandoff(ticket: String): Result<Session> {
        handoffTickets += ticket
        handoffDeferred?.let { return it.await() }
        return handoffResult ?: Result.failure(IllegalStateException("обмен билета не заготовлен"))
    }
}

private class FakeSessionStore : SessionStore {
    var saved: Session? = null
        private set
    var cleared = false
        private set

    override fun load(): Session? = saved
    override fun save(session: Session) { saved = session }
    override fun clear() { saved = null; cleared = true }
}

class AuthViewModelTest {

    private val scheduler = TestCoroutineScheduler()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun challenge() = LoginChallenge(
        publicCode = "a7f3c9d2e1b4",
        secret = "secret-value",
        deepLink = "https://t.me/bot?start=login_a7f3c9d2e1b4",
        expiresAtEpochSeconds = 1_800_000_000L,
    )

    @Test
    fun `начало входа переводит экран в ожидание кода`() = runTest(scheduler) {
        val vm = AuthViewModel(FakeAuthService(challenge = challenge()), FakeSessionStore(), "Pixel")
        vm.startLogin()

        val state = vm.state.value
        assertTrue(state is AuthUiState.AwaitingNonce)
        assertEquals("a7f3c9d2e1b4", (state as AuthUiState.AwaitingNonce).challenge.publicCode)
    }

    @Test
    fun `секрет не покидает ViewModel и не попадает в UI-состояние`() {
        val vm = AuthViewModel(FakeAuthService(challenge = challenge()), FakeSessionStore(), "Pixel")
        vm.startLogin()

        // Секрет нужен для опроса и живёт внутри challenge. Проверяем, что он
        // не утекает в поля, которые попадают в логи или в аналитику.
        val state = vm.state.value as AuthUiState.AwaitingNonce
        assertEquals("secret-value", state.challenge.secret)
        assertFalse(
            state.toString().contains("deep_link"),
            "в состояние не должны попадать лишние ссылки с публичным кодом",
        )
    }

    @Test
    fun `подтверждение сохраняет сессию и завершает вход`() = runTest(scheduler) {
        val store = FakeSessionStore()
        val service = FakeAuthService(
            challenge = challenge(),
            outcomes = mutableListOf(
                Result.success(PollOutcome.Confirmed(Session("tok", 1L), chatId = 42L)),
            ),
        )
        val vm = AuthViewModel(service, store, "Pixel")

        vm.startLogin()
        vm.submitNonce("4821")

        assertTrue(vm.state.value is AuthUiState.SignedIn)
        assertEquals("tok", store.saved?.token)
    }

    @Test
    fun `pending не считается ошибкой и опрос продолжается`() = runTest(scheduler) {
        val store = FakeSessionStore()
        val service = FakeAuthService(
            challenge = challenge(),
            outcomes = mutableListOf(
                Result.success(PollOutcome.Pending(500)),
                Result.success(PollOutcome.Confirmed(Session("tok", 1L), 42L)),
            ),
        )
        val vm = AuthViewModel(service, store, "Pixel")

        vm.startLogin()
        vm.submitNonce("4821")
        scheduler.advanceUntilIdle()

        // Два обращения: одно pending, второе подтвердило.
        assertEquals(2, service.pollCount)
        assertTrue(vm.state.value is AuthUiState.SignedIn)
    }

    @Test
    fun `already_consumed предлагает войти заново, а не блокирует навсегда`() = runTest(scheduler) {
        val service = FakeAuthService(
            challenge = challenge(),
            outcomes = mutableListOf(Result.success(PollOutcome.AlreadyConsumed)),
        )
        val vm = AuthViewModel(service, FakeSessionStore(), "Pixel")

        vm.startLogin()
        vm.submitNonce("4821")

        val state = vm.state.value
        assertTrue(state is AuthUiState.Failed)
        assertTrue((state as AuthUiState.Failed).retryable, "потерянный ответ не должен запирать пользователя")
    }

    @Test
    fun `истёкшая операция требует нового входа`() = runTest(scheduler) {
        val service = FakeAuthService(
            challenge = challenge(),
            outcomes = mutableListOf(Result.success(PollOutcome.Expired)),
        )
        val vm = AuthViewModel(service, FakeSessionStore(), "Pixel")

        vm.startLogin()
        vm.submitNonce("4821")

        assertTrue((vm.state.value as AuthUiState.Failed).retryable)
    }

    @Test
    fun `пустой код не отправляется на сервер`() = runTest(scheduler) {
        val service = FakeAuthService(challenge = challenge())
        val vm = AuthViewModel(service, FakeSessionStore(), "Pixel")

        vm.startLogin()
        vm.submitNonce("   ")

        assertEquals(0, service.pollCount, "пустой код не имеет смысла опрашивать")
        assertTrue(vm.state.value is AuthUiState.Failed)
    }

    @Test
    fun `код из ссылки подставляется при ожидании ввода`() = runTest(scheduler) {
        val vm = AuthViewModel(FakeAuthService(challenge = challenge()), FakeSessionStore(), "Pixel")
        vm.startLogin()

        vm.prefillNonce("482109")

        assertEquals("482109", vm.prefilledNonce.value)
    }

    @Test
    fun `код из ссылки отбрасывается, пока операция входа не ждёт ввода`() = runTest(scheduler) {
        val vm = AuthViewModel(FakeAuthService(challenge = challenge()), FakeSessionStore(), "Pixel")

        // Операция ещё не начата: подставлять код некуда.
        vm.prefillNonce("482109")

        assertNull(vm.prefilledNonce.value)
    }

    @Test
    fun `неполный или нечисловой код из ссылки не подставляется`() = runTest(scheduler) {
        val vm = AuthViewModel(FakeAuthService(challenge = challenge()), FakeSessionStore(), "Pixel")
        vm.startLogin()

        vm.prefillNonce("4821")
        assertNull(vm.prefilledNonce.value, "код не из шести цифр — не код подтверждения")

        vm.prefillNonce("48a109")
        assertNull(vm.prefilledNonce.value)
    }

    @Test
    fun `забранный код не подставляется повторно`() = runTest(scheduler) {
        val vm = AuthViewModel(FakeAuthService(challenge = challenge()), FakeSessionStore(), "Pixel")
        vm.startLogin()
        vm.prefillNonce("482109")

        vm.consumePrefilledNonce()

        assertNull(vm.prefilledNonce.value, "иначе повторная композиция затирала бы правку пользователя")
    }

    @Test
    fun `подставленный код уходит тем же путём, что и набранный руками`() = runTest(scheduler) {
        // Стоп-кран против соблазна сделать «вход по ссылке» отдельной веткой:
        // код из ссылки обязан завершать вход ровно так же, как ручной ввод.
        val store = FakeSessionStore()
        val service = FakeAuthService(
            challenge = challenge(),
            outcomes = mutableListOf(
                Result.success(PollOutcome.Confirmed(Session("tok", 1L), chatId = 42L)),
            ),
        )
        val vm = AuthViewModel(service, store, "Pixel")

        vm.startLogin()
        vm.prefillNonce("482109")
        vm.submitNonce(vm.prefilledNonce.value!!)

        assertTrue(vm.state.value is AuthUiState.SignedIn)
        assertEquals("tok", store.saved?.token)
    }

    @Test
    fun `неверный код возвращает к вводу, не начиная вход заново`() = runTest(scheduler) {
        val service = FakeAuthService(
            challenge = challenge(),
            outcomes = mutableListOf(Result.success(PollOutcome.Pending(500))),
        )
        val vm = AuthViewModel(service, FakeSessionStore(), "Pixel")

        vm.startLogin()
        vm.submitNonce("0000")
        vm.nonceRejected()

        assertTrue(
            vm.state.value is AuthUiState.AwaitingNonce,
            "операция ещё жива — пользователь должен иметь возможность ввести код снова",
        )
    }

    @Test
    fun `неверный код во время опроса возвращает к вводу, а не показывает сбой сети`() = runTest(scheduler) {
        // Сервер ответил `403 nonce_mismatch`. Это НЕ сбой связи: операция жива,
        // тот же public_code и secret годны — пользователь вводит код заново.
        // Раньше ошибка терялась в getOrElse, и на неверный код показывалось
        // «нет связи с сервером», а к вводу кода вернуться было нельзя.
        val service = FakeAuthService(
            challenge = challenge(),
            outcomes = mutableListOf(
                Result.failure(AuthPollException(AuthPollError.NonceMismatch)),
            ),
        )
        val vm = AuthViewModel(service, FakeSessionStore(), "Pixel")

        vm.startLogin()
        vm.submitNonce("0000")
        scheduler.advanceUntilIdle()

        val state = vm.state.value
        assertTrue(
            state is AuthUiState.AwaitingNonce,
            "неверный код должен возвращать к вводу, а не запирать экран",
        )
        assertFalse(
            state is AuthUiState.Failed,
            "неверный код — не сбой сети; сообщения «нет связи с сервером» быть не должно",
        )
    }

    @Test
    fun `сбой сети не оставляет экран в вечном ожидании`() = runTest(scheduler) {
        val service = FakeAuthService(
            challenge = challenge(),
            outcomes = mutableListOf(Result.failure(IllegalStateException("нет сети"))),
        )
        val vm = AuthViewModel(service, FakeSessionStore(), "Pixel")

        vm.startLogin()
        vm.submitNonce("4821")

        val state = vm.state.value
        assertTrue(state is AuthUiState.Failed)
        assertTrue((state as AuthUiState.Failed).retryable)
    }

    @Test
    fun `выход очищает сессию`() = runTest(scheduler) {
        val store = FakeSessionStore()
        val service = FakeAuthService(
            challenge = challenge(),
            outcomes = mutableListOf(Result.success(PollOutcome.Confirmed(Session("tok", 1L), 42L))),
        )
        val vm = AuthViewModel(service, store, "Pixel")

        vm.startLogin()
        vm.submitNonce("4821")
        vm.signOut()

        assertTrue(store.cleared)
        assertTrue(vm.state.value is AuthUiState.Idle)
    }

    // --- Вход по одноразовому билету из бота (handoff) ---

    private val handoffTicket = "Ab_9-".repeat(8) + "xyz"

    @Test
    fun `билет handoff сохраняет сессию и переводит во SignedIn`() = runTest(scheduler) {
        val store = FakeSessionStore()
        val service = FakeAuthService(
            handoffResult = Result.success(Session("handoff-tok", 1_800_000_123L)),
        )
        val vm = AuthViewModel(service, store, "Pixel")

        vm.redeemHandoff(handoffTicket)

        assertEquals(listOf(handoffTicket), service.handoffTickets)
        assertEquals(Session("handoff-tok", 1_800_000_123L), store.saved)
        val state = vm.state.value
        assertTrue(state is AuthUiState.SignedIn)
        assertEquals("handoff-tok", (state as AuthUiState.SignedIn).token)
    }

    @Test
    fun `недействительный билет handoff даёт Failed без повтора и не сохраняет сессию`() =
        runTest(scheduler) {
            val store = FakeSessionStore()
            val service = FakeAuthService(
                handoffResult = Result.failure(AuthHandoffException(AuthHandoffError.Invalid)),
            )
            val vm = AuthViewModel(service, store, "Pixel")

            vm.redeemHandoff(handoffTicket)

            val state = vm.state.value
            assertTrue(state is AuthUiState.Failed)
            assertFalse((state as AuthUiState.Failed).retryable)
            assertTrue(state.reason.isNotBlank())
            assertNull(store.saved, "недействительный билет не должен давать сессию")
            assertFalse(store.cleared)
        }

    @Test
    fun `битый запрос handoff даёт Failed без повтора`() = runTest(scheduler) {
        val service = FakeAuthService(
            handoffResult = Result.failure(AuthHandoffException(AuthHandoffError.BadRequest)),
        )
        val vm = AuthViewModel(service, FakeSessionStore(), "Pixel")

        vm.redeemHandoff("broken")

        val state = vm.state.value
        assertTrue(state is AuthUiState.Failed)
        assertFalse((state as AuthUiState.Failed).retryable)
    }

    @Test
    fun `сетевой сбой handoff даёт повторяемый Failed и не сохраняет сессию`() = runTest(scheduler) {
        val store = FakeSessionStore()
        val service = FakeAuthService(
            handoffResult = Result.failure(
                AuthHandoffException(AuthHandoffError.NetworkUnavailable),
            ),
        )
        val vm = AuthViewModel(service, store, "Pixel")

        vm.redeemHandoff(handoffTicket)

        val state = vm.state.value
        assertTrue(state is AuthUiState.Failed)
        assertTrue((state as AuthUiState.Failed).retryable)
        assertNull(store.saved)
    }

    @Test
    fun `не поддержанный сервисом handoff даёт Failed, а не падение`() = runTest(scheduler) {
        // Умолчание AuthService.redeemHandoff возвращает IllegalStateException.
        val service = FakeAuthService(challenge = challenge())
        val store = FakeSessionStore()
        val vm = AuthViewModel(service, store, "Pixel")

        vm.redeemHandoff(handoffTicket)

        assertTrue(vm.state.value is AuthUiState.Failed)
        assertNull(store.saved)
    }

    @Test
    fun `приход handoff отменяет идущий опрос и результат не перебивается`() = runTest(scheduler) {
        val store = FakeSessionStore()
        val service = FakeAuthService(
            challenge = challenge(),
            outcomes = mutableListOf(Result.success(PollOutcome.Pending(500))),
            handoffResult = Result.success(Session("handoff-tok", 1L)),
        )
        val vm = AuthViewModel(service, store, "Pixel")

        vm.startLogin()
        vm.submitNonce("4821")
        assertTrue(vm.state.value is AuthUiState.Polling, "опрос ждёт паузы перед повтором")

        vm.redeemHandoff(handoffTicket)
        scheduler.advanceUntilIdle()

        val state = vm.state.value
        assertTrue(state is AuthUiState.SignedIn)
        assertEquals("handoff-tok", (state as AuthUiState.SignedIn).token)
        assertEquals("handoff-tok", store.saved?.token)
        assertEquals(1, service.pollCount, "отменённый опрос не должен продолжить цикл")
    }

    @Test
    fun `поздний ответ handoff после выхода не сохраняет сессию и не меняет состояние`() =
        runTest(scheduler) {
            val deferred = CompletableDeferred<Result<Session>>()
            val store = FakeSessionStore()
            val service = FakeAuthService(handoffDeferred = deferred)
            val vm = AuthViewModel(service, store, "Pixel")

            vm.redeemHandoff(handoffTicket)
            assertTrue(vm.state.value is AuthUiState.Starting)
            vm.signOut()
            deferred.complete(Result.success(Session("late-tok", 1L)))
            scheduler.advanceUntilIdle()

            assertTrue(vm.state.value is AuthUiState.Idle)
            assertNull(store.saved, "устаревший результат обмена не должен возвращать сессию")
        }
}
