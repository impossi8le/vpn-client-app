package com.impossi8le.vpnapp

import android.content.Context
import com.impossi8le.vpnapp.config.ConfigManager
import com.impossi8le.vpnapp.config.FileProfileMetaStore
import com.impossi8le.vpnapp.config.FileProfileStore
import com.impossi8le.vpnapp.config.FileSubscriptionCache
import com.impossi8le.vpnapp.config.ProfilePreparer
import com.impossi8le.vpnapp.domain.auth.SessionStore
import com.impossi8le.vpnapp.domain.config.ProfileMetaStore
import com.impossi8le.vpnapp.domain.config.ProfileStore
import com.impossi8le.vpnapp.domain.config.SubscriptionCache
import com.impossi8le.vpnapp.domain.settings.AppSettingsStore
import com.impossi8le.vpnapp.domain.tunnel.BypassControl
import com.impossi8le.vpnapp.domain.tunnel.BypassRoutesService
import com.impossi8le.vpnapp.domain.tunnel.TunnelControlling
import com.impossi8le.vpnapp.domain.update.FallbackUpdateService
import com.impossi8le.vpnapp.domain.update.UpdateService
import com.impossi8le.vpnapp.network.ApiClient
import com.impossi8le.vpnapp.network.AuthApi
import com.impossi8le.vpnapp.network.BypassApi
import com.impossi8le.vpnapp.network.BypassRoutesApi
import com.impossi8le.vpnapp.network.ConfigApi
import com.impossi8le.vpnapp.network.ServerUpdateApi
import com.impossi8le.vpnapp.network.UpdateApi
import com.impossi8le.vpnapp.security.AndroidSecureBackend
import com.impossi8le.vpnapp.security.SessionStoreImpl
import java.io.File

/**
 * Точка сборки: сеть, хранилища и координаторы в одном месте.
 *
 * DI-библиотеку не тянем осознанно: модулей с состоянием мало, а граф в двадцать
 * строк виден целиком. Библиотека принесла бы генерацию и правила, которых нечем
 * оправдать.
 *
 * **Границы §6.** Здесь нет и не может быть `ProtectionVerdict`: зелёный статус
 * собирается единственным конструктором в `core:domain` из трёх измеренных
 * фактов. Ни один метод этого класса не способен его породить.
 */
class AppGraph(
    context: Context,
    private val tunnel: TunnelControlling,
) {
    private val filesDir: File = context.applicationContext.filesDir

    // Клиент со знанием адреса нашего сервера: его имя кодирует IP, и резолв не
    // нужен — под VPN неотвечающий DNS туннеля иначе вешает запросы к API на
    // десятки секунд (issue #34).
    val apiClient = ApiClient(
        baseUrl = API_BASE_URL,
        http = ApiClient.clientFor(API_BASE_URL),
    )
    val authApi = AuthApi(apiClient)
    val configApi = ConfigApi(apiClient)

    /**
     * Список сервисов, чей трафик идёт мимо туннеля.
     *
     * Неудача загрузки — пустой список, а не ошибка: отсутствие обходов не
     * должно мешать подключению (см. [BypassRoutesApi]). Загружается перед
     * `connect()` и пишется в файл, путь к которому уезжает сервису.
     */
    val bypassRoutes: BypassRoutesService = BypassRoutesApi(apiClient)

    /**
     * Управление обходами с экрана «Обходы»: каталог РФ-сервисов, разбор своего
     * адреса, запись списка. Отдельно от [bypassRoutes]: тот читает список ради
     * подключения и на неудаче отдаёт пустой список, а экрану нужно отличать
     * «обходов нет» от «сервер молчит» (§6).
     */
    val bypassControl: BypassControl = BypassApi(apiClient)

    /**
     * Источник сведений о новой версии: наш сервер, а GitHub — запасной.
     *
     * Сервер первый, потому что `api.github.com` в РФ бывает недоступен, а
     * обновление не должно зависеть от чужого домена. GitHub оставлен до тех
     * пор, пока серверные эндпоинты не проверены на устройстве (`docs/api/`).
     */
    val updateApi: UpdateService = FallbackUpdateService(
        primary = ServerUpdateApi(apiClient),
        fallback = UpdateApi(apiClient),
    )

    val sessionStore: SessionStore = SessionStoreImpl(AndroidSecureBackend(context))

    /**
     * Буфер логов ядра — ОДИН на приложение.
     *
     * Берём экземпляр у сервиса, а не создаём свой: ядро пишет логи из
     * `VpnTunnelService`, и если бы граф завёл второй буфер, кнопка «Отправить
     * отчёт» отдавала бы пустоту — сервис писал бы в один объект, экран читал из
     * другого. Два независимых агента в изоляции разошлись именно здесь, поэтому
     * источник истины один: [VpnTunnelService.sharedLogBuffer].
     *
     * Логи пишутся всегда, включая релиз, — иначе собирать нечего.
     */
    val logBuffer: com.impossi8le.vpnapp.domain.diagnostics.LogBuffer =
        com.impossi8le.vpnapp.vpnservice.VpnTunnelService.sharedLogBuffer

    /** Отправка полного отчёта по кнопке: текст + логи ядра + обезличенный профиль. */
    val reportApi = com.impossi8le.vpnapp.network.ReportApi(apiClient)

    /**
     * Отправка пожеланий и предложений.
     *
     * Тот же [apiClient] (адрес и токен сессии), но свой путь: пожелание не
     * диагностика и не должно попадать в отчёты об ошибках.
     */
    val feedbackApi = com.impossi8le.vpnapp.network.FeedbackApi(apiClient)

    /**
     * Очередь авто-метрик — тот же файл, что читает [TelemetryWorker].
     *
     * Путь берём из [com.impossi8le.vpnapp.telemetry.TelemetryGraph], а не заводим
     * свой: воркер собирается WorkManager'ом и о графе экрана не знает. Разъехавшись,
     * пути дали бы ДВЕ очереди — запись шла бы в одну, отправка читала другую, и
     * авто-контур снова молчал бы, как до появления producer'а.
     */
    val telemetryQueue: com.impossi8le.vpnapp.domain.diagnostics.ReportQueue =
        com.impossi8le.vpnapp.domain.diagnostics.FileReportQueue(
            File(filesDir, com.impossi8le.vpnapp.telemetry.TelemetryGraph.QUEUE_FILE_NAME),
        )

    /**
     * Producer авто-метрик: пишет события в [telemetryQueue].
     *
     * Без него очередь всегда пуста, а [TelemetryWorker] завершается ни с чем.
     * Подписку на состояние туннеля ставит `MainActivity` — здесь только сборка.
     */
    val telemetryRecorder = com.impossi8le.vpnapp.telemetry.TelemetryRecorder(telemetryQueue)

    /**
     * Несекретные настройки интерфейса: «подтверждать смену страны» и «больше не
     * спрашивать». Обычные `SharedPreferences`, а НЕ зашифрованное хранилище —
     * это предпочтения, а не секреты; шифрование остаётся границей сессии и
     * приватного ключа (§6/§7), и размывать её незачем.
     */
    val settings: AppSettingsStore = SharedPrefsSettingsStore(context)
    val profileStore: ProfileStore = FileProfileStore(filesDir)
    val metaStore: ProfileMetaStore = FileProfileMetaStore(filesDir)

    /**
     * Кэш последнего успешного списка подключений.
     *
     * Лежит рядом с профилем, чтобы выход из аккаунта уносил и его (см.
     * [signOut]): сохранённый список — это данные ПРЕЖНЕГО аккаунта, и показать
     * их после входа другим значило бы выдать чужое за своё.
     */
    val subscriptionCache: SubscriptionCache = FileSubscriptionCache(filesDir)

    val configManager = ConfigManager(configApi, profileStore, metaStore)
    val preparer = ProfilePreparer(configApi, configManager, profileStore, metaStore)

    /**
     * Восстановить сессию при запуске. `true` — токен передан в ApiClient.
     *
     * Срок сессии скользит: сервер продлевает её на 60 дней от последней
     * активности, поэтому сохранённый локально `expires_at` — только снимок
     * на момент входа/ответа, а не приговор. Выбрасывать токен по локальной
     * дате значило бы разлогинивать активного человека, чью сессию сервер уже
     * продлил. Источник истины — сервер: если сессия действительно истекла или
     * отозвана, первый же запрос получит 401 и штатный обработчик уведёт на вход.
     */
    fun restoreSession(): Boolean {
        val session = sessionStore.load() ?: return false
        apiClient.sessionToken = session.token
        return true
    }

    /**
     * Полный выход. Порядок обязателен и повторяет `AccountViewModel`:
     * туннель → профиль с метаданными → сессия → токен в памяти.
     *
     * Ядро не должно держать удаляемый профиль; сессия не должна исчезнуть
     * раньше поднятого соединения. Профиль уходит вместе с сессией — иначе
     * следующая сессия подхватила бы чужой профиль. Кэш списка — по той же
     * причине: это данные прежнего аккаунта.
     */
    suspend fun signOut() {
        tunnel.disconnect()
        profileStore.clear()
        metaStore.clear()
        subscriptionCache.clear()
        sessionStore.clear()
        apiClient.sessionToken = null
    }
}
