package com.impossi8le.vpnapp

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.impossi8le.vpnapp.config.PrepareResult
import com.impossi8le.vpnapp.config.cacheAfterRefresh
import com.impossi8le.vpnapp.domain.config.cachedConfigSelection
import com.impossi8le.vpnapp.domain.diagnostics.jsonString
import com.impossi8le.vpnapp.domain.settings.askBeforeCountrySwitch
import com.impossi8le.vpnapp.domain.settings.shouldSuggestAlwaysOn
import com.impossi8le.vpnapp.core.ui.UpdateDownloadState
import com.impossi8le.vpnapp.core.ui.UpdateUiState
import com.impossi8le.vpnapp.core.ui.VpnColors
import com.impossi8le.vpnapp.domain.model.ConnectionStatus
import com.impossi8le.vpnapp.domain.protection.ProtectionGate
import com.impossi8le.vpnapp.domain.tunnel.AlwaysOnGuidance
import com.impossi8le.vpnapp.domain.tunnel.BypassRoute
import com.impossi8le.vpnapp.domain.tunnel.apiServerRouteOf
import com.impossi8le.vpnapp.domain.tunnel.sameSubnet
import com.impossi8le.vpnapp.feature.account.DefaultAccountScreenState
import com.impossi8le.vpnapp.feature.account.DiagnosticsInput
import com.impossi8le.vpnapp.feature.account.FeedbackScreenState
import com.impossi8le.vpnapp.feature.account.buildDiagnostics
import com.impossi8le.vpnapp.feature.account.toAccountScreenState
import java.time.Instant
import com.impossi8le.vpnapp.feature.auth.AuthUiState
import com.impossi8le.vpnapp.feature.auth.AuthViewModel
import com.impossi8le.vpnapp.feature.auth.DeepLinkGuard
import com.impossi8le.vpnapp.feature.bypass.BypassViewModel
import com.impossi8le.vpnapp.feature.home.ConfigRowState
import com.impossi8le.vpnapp.feature.home.ConfigRowStatus
import com.impossi8le.vpnapp.feature.home.ConfigTapRouting
import com.impossi8le.vpnapp.feature.home.hasLiveConnection
import com.impossi8le.vpnapp.feature.home.pickDefaultConfigId
import com.impossi8le.vpnapp.feature.home.pickCurrentConfigId
import com.impossi8le.vpnapp.feature.home.routeConfigTap
import com.impossi8le.vpnapp.feature.home.StatusAction
import com.impossi8le.vpnapp.feature.home.SwitchCountrySheet
import com.impossi8le.vpnapp.feature.home.HomeViewModel
import com.impossi8le.vpnapp.feature.home.stalenessNote
import com.impossi8le.vpnapp.feature.home.toRowStates
import com.impossi8le.vpnapp.network.ApiClient
import com.impossi8le.vpnapp.network.ApiError
import com.impossi8le.vpnapp.network.ApiException
import com.impossi8le.vpnapp.network.FeedbackResult
import com.impossi8le.vpnapp.network.ReportApi
import com.impossi8le.vpnapp.network.ReportResult
import com.impossi8le.vpnapp.feature.account.ReportCollector
import com.impossi8le.vpnapp.telemetry.TelemetryContext
import com.impossi8le.vpnapp.telemetry.TelemetryScheduler
import com.impossi8le.vpnapp.telemetry.TunnelTelemetryWatcher
import com.impossi8le.vpnapp.tunnel.AppTunnelController
import com.impossi8le.vpnapp.tunnel.TunnelStatusReceiver
import com.impossi8le.vpnapp.update.ApkDownloader
import com.impossi8le.vpnapp.update.ApkInstaller
import com.impossi8le.vpnapp.update.UpdateChecker
import com.impossi8le.vpnapp.update.UpdateDownloadScheduler
import com.impossi8le.vpnapp.update.UpdateVerdictStore
import com.impossi8le.vpnapp.update.restoredUpdateState
import com.impossi8le.vpnapp.update.updateCacheKeepVersions
import com.impossi8le.vpnapp.vpnservice.VpnTunnelService
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

/**
 * Через сколько после «Обновить список» повторить запрос «ещё раз потом».
 *
 * Пользователь просил именно таймер, а не мгновенный дубль: список на сервере
 * мог обновиться секундой позже. 15 секунд — достаточно, чтобы сервер успел, и
 * не настолько долго, чтобы человек решил, что кнопка ничего не делает: он уже
 * видит «идёт обновление…» с первого нажатия.
 */
private const val REFRESH_RETRY_DELAY_MS = 15_000L

/**
 * Как часто перепроверять обновление, пока экран открыт.
 *
 * Пятнадцать минут — компромисс: человек, оставивший приложение открытым, узнаёт
 * о новой сборке без перезапуска, а запросов к серверу немного.
 */
private const val UPDATE_CHECK_INTERVAL_MILLIS = 15 * 60 * 1000L

/**
 * Бот поддержки. Единственный канал: почту продукт не заводит, а Telegram —
 * тот же мессенджер, где выдаётся подписка, поэтому у пользователя он уже есть.
 *
 * `https://` (а не `tg://`): так ссылка открывается и в приложении Telegram, и
 * в браузере, если мессенджер не установлен, — один адрес вместо двух веток.
 */
private const val SUPPORT_BOT_URL = "https://t.me/FreeVPNHelp_bot"

/**
 * Страница загрузки приложения — человекочитаемый адрес, а не прямая ссылка на
 * файл. Пользователь должен видеть, что качает и какой версии, а не получать
 * APK из ссылки, которая выглядит как фишинг.
 *
 * С 2026-12-17 страница живёт на домене `utilio.cc` — том же, что и API.
 * Старый sslip-хост остаётся только для уже установленных сборок на время
 * миграции; в новом коде его нет.
 */
private const val DOWNLOAD_PAGE_URL = "https://utilio.cc/app"

/** Файл отчёта в кеше приложения: переживает перезапуск, но чистится системой. */
private const val DIAGNOSTICS_FILE_NAME = "vpnapp-diagnostics.txt"

/**
 * Файл со списком обходов в приватном каталоге приложения.
 *
 * По строке `network/prefix` на обход — тот же формат, что читает сервис
 * (`applyBypassRoutes`). Путь к файлу, а не его содержимое, уезжает сервису:
 * файл живёт в приватном каталоге и недоступен другим приложениям.
 */
private const val BYPASS_FILE_NAME = "bypass-routes.txt"

/**
 * Короткая подпись состояния туннеля для отчёта.
 *
 * Класс [ConnectionStatus] не печатаем как есть: `Protected(evidence=…)` вытянул
 * бы содержимое evidence в текст отчёта. Нужна метка, а не дамп объекта. Это же
 * держит границу приватности — отчёт несёт ровно то, что здесь перечислено.
 */
private fun ConnectionStatus.label(): String = when (this) {
    ConnectionStatus.Disconnected -> "отключено"
    ConnectionStatus.Connecting -> "подключается"
    // Отдельно от «подключается»: перебой в отчёте — это факт, который иначе
    // неотличим от первого подключения.
    ConnectionStatus.Recovering -> "восстановление"
    ConnectionStatus.VerifyingProtection -> "проверка защиты"
    is ConnectionStatus.Protected -> "защищено"
    is ConnectionStatus.ProtectionFailed -> "защита не подтверждена"
    is ConnectionStatus.Failed -> "ошибка: $reason"
}

/**
 * Открыть бота поддержки в Telegram.
 *
 * `FLAG_ACTIVITY_NEW_TASK` обязателен: запускаем с application-контекста, у
 * которого нет своей задачи, — без флага система бросит исключение.
 * `runCatching` — потому что Telegram (или любой обработчик ссылки) может
 * отсутствовать: отсутствие мессенджера не повод ронять клиент VPN.
 */
private fun openSupportBot(context: Context) {
    openTelegramLink(context, SUPPORT_BOT_URL)
}

/**
 * Открыть произвольную ссылку Telegram (бот или deep link из челленджа).
 *
 * Тот же приём, что и у [openSupportBot]: `https://` открывается и в Telegram,
 * и в браузере, а `runCatching` не даёт отсутствию мессенджера уронить клиент
 * VPN. Вынесено отдельно, потому что «Открыть Telegram ещё раз» ведёт по ссылке
 * из челленджа (`deep_link` из `/auth/link`), а не по константе бота поддержки.
 */
private fun openTelegramLink(context: Context, url: String) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

/** Открыть страницу загрузки в браузере. Браузера может не быть — не роняем. */
private fun openDownloadPage(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(DOWNLOAD_PAGE_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

/**
 * Открыть системные настройки VPN.
 *
 * `ACTION_VPN_SETTINGS` есть не на всякой прошивке; общий экран настроек —
 * честный запасной вариант, а не молчание.
 */
private fun openVpnSettings(context: Context) {
    val intent = Intent(android.provider.Settings.ACTION_VPN_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }.onFailure {
        runCatching {
            context.startActivity(
                Intent(android.provider.Settings.ACTION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

/**
 * Загрузить список обходов и записать его в файл перед подключением.
 *
 * Отсутствие списка не мешает подключению: неудача загрузки — пустой список
 * (см. [BypassRoutesApi]), и тогда файл просто пуст, а сервис поднимает туннель
 * без исключений. Формат строки — `network/prefix`, тот же, что читает сервис.
 * Запись — на IO: домашний каталог приложения читается/пишется не мгновенно.
 */
private suspend fun writeBypassFile(context: Context, routes: List<BypassRoute>) {
    // Адрес нашего API добавляется ВСЕГДА и первым, независимо от того, что
    // вернул сервер. Без него трафик приложения к собственному API уходит в
    // туннель и пропадает: на устройстве запрос к API при поднятом туннеле не
    // отвечает до таймаута, а с выключенным — за 0.09 с. Тогда метрики и отчёты
    // об ошибках не доходят именно тогда, когда они нужнее всего.
    //
    // Ставим в начало и снимаем дубли по адресу: сервер мог прислать ту же
    // подсеть, и повтор превратил бы «сервер приложения» в строку без подписи.
    val withApi = apiServerRouteOf(API_BASE_URL)
        ?.let { api -> listOf(api) + routes.filterNot { it.sameSubnet(api) } }
        ?: routes
    val body = withApi.joinToString("\n") { "${it.network}/${it.prefixLength}" }
    withContext(Dispatchers.IO) {
        runCatching { File(context.filesDir, BYPASS_FILE_NAME).writeText(body) }
    }
}

/**
 * Точка входа.
 *
 * Здесь собирается composition root: пока это простые конструкторы, а не DI.
 * Полноценный DI появится, когда модулей с состоянием станет больше, — сейчас
 * он был бы абстракцией без потребителя.
 *
 * `launchMode="singleTask"` в манифесте нужен для deep link входа:
 * возврат из Telegram не должен создавать второй экземпляр активности.
 *
 * **Что сейчас в сборке.** Кнопка «Подключить» поднимает `VpnTunnelService`
 * через `AppTunnelController`. Состояние сервиса приходит широковещанием и
 * переводится в домен через `SystemState.toConnectionStatus()`, который
 * физически не умеет вернуть «защищено». Проба защиты пока неплатформенная и
 * сообщает `ProbeUnavailable`, поэтому экран честно покажет «защита не
 * подтверждена»: поднятый интерфейс не доказывает, что трафик пошёл через
 * него, и выдавать зелёное без замера — ровно та ложная уверенность, против
 * которой написан инвариант §6.
 */
class MainActivity : ComponentActivity() {

    /**
     * Ссылка входа из бота, ждущая обработки.
     *
     * `launchMode="singleTask"` означает две двери для одного и того же события:
     * холодный запуск по ссылке приходит в `onCreate`, а возврат из Telegram на
     * уже открытую активность — в `onNewIntent`. Оба пути кладут URI сюда, и
     * дальше разбор один (`DeepLinkGuard`). Хранилище живёт на активности, а не в
     * `remember` композиции: иначе пересоздание активности теряло бы ссылку.
     */
    private val loginDeepLink = MutableStateFlow<String?>(null)

    /**
     * Проверенный одноразовый билет входа из бота, ждущий обмена.
     *
     * В отличие от [loginDeepLink] здесь лежит уже не URI, а только сам билет,
     * извлечённый и проверенный [DeepLinkGuard.handoffTicketFrom] (кастомная
     * схема `vpnapp://handoff?ticket=…` или HTTPS `https://utilio.cc/a/…`).
     *
     * Обе двери доставки те же: `onCreate` при холодном запуске и
     * `onNewIntent` при возврате на живую активность (`singleTask`). После
     * обмена в `AuthViewModel.redeemHandoff` композиция сбрасывает значение в
     * `null`, чтобы повторная композиция не обменивала билет второй раз.
     */
    private val handoffDeepLink = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Холодный запуск по ссылке: намерение уже здесь.
        deliverLoginIntent(intent)
        // Метрики уходят фоном, независимо от того, открыт ли экран: задача
        // переживает перезапуск и не требует держать приложение в памяти.
        TelemetryScheduler.enqueue(applicationContext)
        setContent {
            // targetSdk 35 принуждает edge-to-edge на Android 15+: без отступа
            // контент рисуется ПОД строкой статуса и панелью навигации, и
            // верхний ряд с нижней кнопкой оказываются перекрыты. Фон при этом
            // обязан заливать экран целиком — поэтому insets применяются
            // отступом к СОДЕРЖИМОМУ внутри Box, а не к Surface: панели
            // получают тёмную подложку приложения, а не системный цвет.
            Surface(
                // `color` задан явно, а не оставлен по умолчанию: у material3
                // Surface цвет по умолчанию — светлый `colorScheme.surface`
                // (0xFFFEF7FF). Пока Box заливал экран целиком, он перекрывал
                // эту подложку, и ошибки не было видно. После отступа insets Box
                // сжался контентом, и фон Surface проступил светлой полосой под
                // статус-баром. Поэтому и подложка здесь тёмная — та же, что у
                // контента.
                color = VpnColors.Void,
                modifier = Modifier
                    .fillMaxSize()
                    .background(VpnColors.Void),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing),
                ) {
                    // Ссылки собираем здесь, а не внутри `VpnApp`: коллекция
                    // должна переживать перекомпозицию, а сама активность — нет.
                    val deepLink by loginDeepLink.collectAsStateWithLifecycle()
                    val handoffTicket by handoffDeepLink.collectAsStateWithLifecycle()
                    VpnApp(
                        loginDeepLinkUri = deepLink,
                        handoffTicket = handoffTicket,
                        onLoginDeepLinkConsumed = { loginDeepLink.value = null },
                        onHandoffTicketConsumed = { handoffDeepLink.value = null },
                    )
                }
            }
        }
    }

    /**
     * Вторая дверь ссылки: возврат из Telegram на живую активность.
     *
     * `LaunchMode.singleTask` перенаправляет повторный запуск сюда, а не в
     * `onCreate`. Без этого переопределения возврат из бота не доходил бы до
     * приложения вовсе — именно поэтому фильтр в манифесте был объявлен, но
     * «не работал».
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // `setIntent` обязателен: `getIntent()` иначе вернёт намерение
        // первоначального запуска, и повторные ссылки перестанут отличаться.
        setIntent(intent)
        deliverLoginIntent(intent)
    }

    /**
     * Отдать ссылку входа дальше, если она наша.
     *
     * Проверка — по схеме и хосту фильтра (`vpnapp://login`), а не по факту
     * «что-то пришло во VIEW»: активность ловит и чужие намерения (MAIN), и
     * реагировать на них тут незачем.
     */
    private fun deliverLoginIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == DeepLinkGuard.SCHEME && data.host == DeepLinkGuard.HOST) {
            loginDeepLink.value = data.toString()
            return
        }
        // Одноразовый билет входа из бота (кастомная схема или HTTPS App Link).
        // Разбор и проверку делает DeepLinkGuard; сюда попадает только валидный
        // билет, всё чужое молча отбрасывается, как и раньше для login.
        val ticket = DeepLinkGuard.handoffTicketFrom(data.toString()) ?: return
        handoffDeepLink.value = ticket
    }
}

@Composable
private fun VpnApp(
    loginDeepLinkUri: String?,
    handoffTicket: String?,
    onLoginDeepLinkConsumed: () -> Unit,
    onHandoffTicketConsumed: () -> Unit,
) {
    val context = LocalContext.current
    val tunnel = remember {
        AppTunnelController(
            context = context.applicationContext,
            serviceClass = VpnTunnelService::class.java,
            actionConnect = VpnTunnelService.ACTION_CONNECT,
            actionDisconnect = VpnTunnelService.ACTION_DISCONNECT,
            extraProfile = VpnTunnelService.EXTRA_PROFILE,
            // Путь к профилю в приватном каталоге приложения: сам текст с
            // приватным ключом через намерение не передаётся (см. сервис).
            profilePath = File(context.filesDir, "profile.ovpn").absolutePath,
            extraBypass = VpnTunnelService.EXTRA_BYPASS_FILE,
            // Тот же файл, что наполняет connectThroughBypass перед подключением.
            // Путь передаём всегда — пустой файл сервис читает как «обходов нет».
            bypassPath = File(context.filesDir, BYPASS_FILE_NAME).absolutePath,
        )
    }
    val viewModel: HomeViewModel = viewModel {
        HomeViewModel(tunnel, ProtectionGate(UnavailableProbe))
    }

    // Точка сборки backend-зависимостей: сеть, хранилища и координаторы живут
    // в AppGraph. Собираем ровно один раз на экран — пересоздание графа на
    // каждой рекомпозиции означало бы новый ApiClient и потерянный токен.
    val graph = remember { AppGraph(context.applicationContext, tunnel) }

    val authViewModel: AuthViewModel = viewModel {
        // Build.MODEL идёт в device_name: поддержка получает модель телефона,
        // а не пустую строку (закрывает расхождение №3 аудита).
        AuthViewModel(graph.authApi, graph.sessionStore, android.os.Build.MODEL)
    }
    val authState by authViewModel.state.collectAsState()

    // Ссылка разбирается один раз, на входе в обработку, и сверяется с кодом
    // ТЕКУЩЕЙ операции входа: `DeepLinkGuard` вернёт код подтверждения только
    // если `code` из ссылки совпал с ожидаемым. Порядок — «сначала проверка
    // ссылки, затем подстановка» — несущий: иначе подменить код операции чужой
    // ссылкой было бы возможно.
    LaunchedEffect(loginDeepLinkUri, authState) {
        // Одноразовость: ссылка обрабатывается РОВНО раз. Иначе каждая смена
        // состояния (например, экран вернулся к вводу после неверного кода)
        // заново подставляла бы старый код, затирая то, что пользователь правит.
        val uri = loginDeepLinkUri ?: return@LaunchedEffect
        val challenge = (authState as? AuthUiState.AwaitingNonce)?.challenge ?: return@LaunchedEffect
        val nonce = DeepLinkGuard.nonceFrom(uri, challenge.publicCode) ?: return@LaunchedEffect
        authViewModel.prefillNonce(nonce)
        onLoginDeepLinkConsumed()
    }

    // Одноразовый билет входа из бота: меняем на сессию ровно один раз за
    // доставку. Ключ — сам билет: перекомпозиция обмен не повторяет, а сброс в
    // null сразу после запуска не даёт обменять тот же билет снова при возврате
    // активности. AppRoot по `signedIn` уводит на подключение с любого экрана
    // (Startup, вход, ожидание кода); токен в ApiClient кладёт эффект authState.
    LaunchedEffect(handoffTicket) {
        val ticket = handoffTicket ?: return@LaunchedEffect
        authViewModel.redeemHandoff(ticket)
        onHandoffTicketConsumed()
    }

    val prefilledNonce by authViewModel.prefilledNonce.collectAsState()

    // `bypassSupported` нужен экрану «Обходы» так же, как главному: на API < 33
    // `excludeRoute` не существует, и список обходов там записан, но не применён.
    // Считаем один раз и передаём в конструктор, чтобы ViewModel не трогала
    // `Build` и оставалась тестируемой подстановкой флага.
    val bypassViewModel: BypassViewModel = viewModel {
        BypassViewModel(graph.bypassControl, supported = Build.VERSION.SDK_INT >= 33)
    }
    val bypassState by bypassViewModel.state.collectAsState()

    val status by viewModel.status.collectAsState()

    // Почему последняя попытка кончилась ничем — от сервиса к экрану.
    val failureReason by tunnel.failureReason.collectAsState()

    // Что видит человек — в тот же лог, что уезжает в отчёте. Ядро пишет свои
    // события, но по ним не видно, что в этот момент показывал экран: именно этот
    // разрыв и приходилось восстанавливать догадками.
    LaunchedEffect(status) {
        graph.logBuffer.add("UI: статус — ${status.label()}")
    }
    val scope = rememberCoroutineScope()

    // Открываем Telegram, когда пришла ссылка. Показывать экран ожидания без
    // попытки открыть бота — значит оставить пользователя гадать, что дальше.
    //
    // startActivity из application-контекста требует FLAG_ACTIVITY_NEW_TASK;
    // если Telegram не установлен, запуск бросает ActivityNotFoundException —
    // его глушим, чтобы отсутствие мессенджера не роняло экран входа.
    //
    // Открытие привязано к КОНКРЕТНОМУ вызову входа (`publicCode`), а не к
    // факту состояния `AwaitingNonce`: при повороте экрана активность
    // пересоздаётся, ViewModel остаётся жива и `authState` остаётся тем же
    // `AwaitingNonce`. Без этой привязки Telegram открывался бы заново на
    // каждом повороте — неожиданно для пользователя. Запоминаем код через
    // `rememberSaveable`, чтобы пережить пересоздание активности.
    var openedPublicCode by rememberSaveable { mutableStateOf<String?>(null) }

    /**
     * Ссылка на ОСНОВНОЙ бот входа — то, что открывает кнопка «Открыть Telegram
     * ещё раз».
     *
     * Храним отдельно от состояния входа: после ошибки кода или потери связи
     * состояние уходит в `Failed`, `challenge` пропадает, и кнопка без этой
     * памяти открыла бы что-то не то. Раньше она в таком случае открывала бот
     * ПОДДЕРЖКИ — для входа это тупик: там нет кнопки «Подтвердить вход».
     *
     * `rememberSaveable`, чтобы пережить пересоздание активности: иначе после
     * поворота экрана ссылка терялась бы.
     */
    var loginDeepLink by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(authState) {
        val challenge = when (val state = authState) {
            is AuthUiState.AwaitingNonce -> state.challenge
            // Опрос уже идёт — ссылка та же, и запоминать её тоже надо: кнопка
            // «Открыть Telegram ещё раз» живёт ровно на этом экране.
            is AuthUiState.Polling -> state.challenge
            else -> null
        } ?: return@LaunchedEffect

        loginDeepLink = challenge.deepLink

        // Автоматически открываем бота только НА ПЕРВОМ кадре ожидания. Дальше
        // это делает кнопка: сам по себе повторный уход в Telegram при каждой
        // смене состояния раздражал бы, а при ошибке кода — уводил бы от поля
        // ввода, которое пользователю и нужно.
        if (challenge.publicCode == openedPublicCode) return@LaunchedEffect
        openedPublicCode = challenge.publicCode
        openTelegramLink(context, challenge.deepLink)
    }

    // Токен сессии держим и в Compose-состоянии, и в общем ApiClient. Именно
    // запись в Compose-состояние запускает перезагрузку списка ниже: у обычного
    // `var` в ApiClient нет снапшот-наблюдателя, и запись в него не вызовет
    // рекомпозицию — список остался бы пустым до случайной перерисовки.
    var sessionToken by remember { mutableStateOf<String?>(null) }

    // Выход состоялся: `graph.signOut()` уже погасил туннель и стёр профиль с
    // сессией. Флаг ведёт на экран входа — навигация живёт в AppRoot, снаружи
    // туда не дотянуться, поэтому признак едет через состояние. Это событие на
    // один раз: AppRoot, вернув на вход, отвечает `SignOutHandled`, и флаг
    // снимается — иначе повторный выход не сработал бы.
    var signedOut by remember { mutableStateOf(false) }

    /**
     * Недействительная сессия уже обработана — второй раз не обрабатываем.
     *
     * Без этого флага каждый повторный запрос списка запускал бы `signOut()` и
     * заново сбрасывал состояние входа.
     */
    var sessionExpiredHandled by remember { mutableStateOf(false) }

    // Восстановление сохранённой сессии при запуске: `restoreSession()` вернёт
    // `true` и положит токен в ApiClient; мы отражаем его в состоянии,
    // чтобы список подключений подтянулся без повторного входа.
    //
    // **Троичное состояние, а не `Boolean`.** Само чтение сессии —
    // `restoreSession()` трогает `EncryptedSharedPreferences` — в эффекте, а не
    // в композиции: на главном потоке это I/O, и делать его во время
    // композиции нельзя. Но тогда к первому кадру AppRoot ещё не знает ответа,
    // и `null` («ещё не проверено») — третий, честный вариант помимо
    // «восстановлена»/«нет». По этому признаку AppRoot держится на экране
    // `Startup`, пока ответ не пришёл, и лишь затем уходит на подключение или
    // на вход; с дефолтом `false` он увёл бы на вход раньше проверки.
    var sessionRestored by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) {
        val restored = graph.restoreSession()
        if (restored) sessionToken = graph.apiClient.sessionToken
        sessionRestored = restored
    }

    // Сессия получена: токен кладём в общий ApiClient (его читают ConfigApi и
    // профиль) и в Compose-состояние — вторая запись и приводит к перезагрузке
    // списка. Сам переход на главный экран делает AppRoot по признаку
    // `signedIn` ниже: навигация живёт внутри AppRoot, снаружи туда не дотянуться.
    LaunchedEffect(authState) {
        when (val state = authState) {
            is AuthUiState.SignedIn -> {
                graph.apiClient.sessionToken = state.token
                sessionToken = state.token
                // После первого 401 флаг уже true; новая сессия должна снова
                // получить право на штатный выход при следующем истечении.
                sessionExpiredHandled = false
            }
            // Вход по ссылке может не состояться уже после открытия приложения
            // (билет истёк, пока человек искал приложение). На экране входа
            // причины не видно — показываем её коротким сообщением, иначе
            // «нажал ссылку, и ничего не произошло».
            is AuthUiState.Failed -> {
                if (!state.retryable) {
                    Toast.makeText(context, state.reason, Toast.LENGTH_LONG).show()
                }
            }
            else -> Unit
        }
    }

    // Причина, по которой подключение не началось: профиль не готов. Показывается
    // на экране подключения отдельным блоком, а не молчанием кнопки — «нажал, и
    // ничего» читается как поломка.
    //
    // Объявлено здесь, а не рядом с остальными полями экрана: на эту переменную
    // пишет и лямбда согласия ниже (отказ в системном диалоге), а локальное
    // объявление обязано стоять ДО первого чтения/записи — иначе компилятор
    // отвергнет ссылку вперёд.
    var prepareMessage by remember { mutableStateOf<String?>(null) }

    // Диалог согласия на VPN показывает система, и показать его может только
    // активность. Контроллер живёт в application-контексте, поэтому отдаёт
    // намерение сюда, а экран запускает его и сообщает о полученном согласии.
    //
    // Без этого шага подключение молча не работало: ядро стартовало, печатало
    // свою версию и останавливалось — `Builder.establish()` без согласия
    // возвращает null, и интерфейс создать нечем.
    val consentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            tunnel.onConsentGranted()
        } else {
            // Пользователь закрыл системный диалог согласия. Без него туннель не
            // поднять, и молчание выглядело бы как «кнопка не работает».
            prepareMessage =
                "Нужно разрешить подключение VPN. Нажмите «Подключить» ещё раз или откройте настройки."
        }
    }

    /**
     * Разрешение на уведомления. С Android 13 система не показывает ни одного
     * уведомления приложения, пока оно не попросит — в том числе постоянную
     * карточку foreground-сервиса, по которой видно, что туннель поднят.
     * Приложение уже объявляет `POST_NOTIFICATIONS` в манифесте, но объявления
     * недостаточно: нужен запрос в рантайме.
     */
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* отказ ничего не ломает: уведомление — удобство, не защита */ }

    fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.POST_NOTIFICATIONS,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    DisposableEffect(tunnel) {
        tunnel.onConsentRequired = { intent -> consentLauncher.launch(intent) }
        onDispose { tunnel.onConsentRequired = null }
    }

    // Наблюдение привязано к жизненному циклу экрана: таймер перепроверки делает
    // сетевые обращения, и держать его вне экрана незачем.
    DisposableEffect(Unit) {
        // RECEIVER_NOT_EXPORTED: сервис в том же приложении, сторонним
        // приложениям слать сюда нечего. Без явного флага на Android 14
        // регистрация динамического приёмника падает.
        val receiver = TunnelStatusReceiver(tunnel)
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter().apply {
                addAction(TunnelStatusReceiver.ACTION_STATE)
                addAction(TunnelStatusReceiver.ACTION_NETWORK_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        viewModel.start()
        onDispose {
            context.unregisterReceiver(receiver)
            viewModel.stop()
            // Сторож существования туннеля живёт в контроллере, а не во
            // ViewModel: `viewModel.stop()` его не гасит. Без этой строки при
            // пересоздании активности (поворот экрана) старый сторож продолжал
            // бы опрашивать систему — по одному висящему циклу на каждый поворот.
            tunnel.release()
        }
    }

    // Экраны собраны в AppRoot, а вся работа с туннелем осталась здесь: она
    // требует активности — системный диалог согласия и регистрацию приёмника.
    var showDemo by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf(false) }

    /**
     * Открытый шит подтверждения смены страны.
     *
     * `pendingSwitchCountry` — имя целевого подключения; `null` — шит закрыт.
     * Держим имя (а не id), потому что шиту нужен человеческий текст заголовка,
     * а не идентификатор; сам id — рядом, в [pendingSwitchId].
     */
    var pendingSwitchCountry by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingSwitchId by rememberSaveable { mutableStateOf<String?>(null) }

    /** Значение галочки «Больше не спрашивать» в открытом шите. */
    var pendingSwitchDontAsk by remember { mutableStateOf(false) }

    /**
     * Поколение переключения.
     *
     * Пользователь может запросить переключение, не дождавшись предыдущего.
     * Каждому запуску выдаётся свой номер; завершившаяся работа сверяет его и,
     * если номер устарел, ничего не пишет — иначе старая задача перебила бы
     * состояние новой (в том числе сняла бы флаг «идёт переключение» не вовремя).
     */
    var switchToken by remember { mutableStateOf(0) }
    var switchingJob by remember { mutableStateOf<Job?>(null) }

    // Список подключений. Держим его в обычном состоянии, а не в `produceState`:
    // список обязан перезагружаться не только при смене токена, но и по кнопке
    // «Обновить список», и по таймеру после неё, а `produceState` перезапускается
    // лишь по смене ключа.
    //
    // **Первый кадр — из кэша, а не пустой.** Пока идёт `/me`, на экране уже
    // стоит последний известный список: пользователь заходит и сразу видит, что
    // выбрать, а сеть догоняет в фоне. Читаем файл синхронно в `remember` — он
    // крошечный, и это дешевле отдельной асинхронности вокруг первого кадра (та
    // же причина, что у `verdictStore.read()` ниже). Дату «истекло» считаем
    // ЛОКАЛЬНО из сохранённого срока (`cachedConfigSelection`), сети для этого не
    // нужно.
    val cachedListOnFirstFrame = remember { graph.subscriptionCache.load() }
    val cacheOnFirstFrame = remember {
        val now = System.currentTimeMillis() / 1000
        cachedConfigSelection(cachedListOnFirstFrame, now)
            .configs
            .toRowStates(now)
            .filter { it.status == ConfigRowStatus.Available }
    }
    var configs by remember { mutableStateOf(cacheOnFirstFrame) }

    /**
     * Показан ли список из кэша прямо сейчас — то есть свежий ответ ещё не
     * пришёл. `true` взводится стартовым кэшем и снимается первым успешным
     * обновлением. Пока `true`, экран обязан сказать, что данные сохранённые
     * (§6): молча выдать кэш за текущее состояние нельзя.
     *
     * Пустой кэш не взводит флаг: показывать нечего, значит и «сохранённых
     * данных» на экране нет. Условие `isNotEmpty` — ровно про это.
     */
    var configsFromCache by remember {
        mutableStateOf(cachedListOnFirstFrame != null && cacheOnFirstFrame.isNotEmpty())
    }

    // Данные экрана «Аккаунт» — та же природа, что у списка: приходят из `/me`
    // и перезагружаются вместе с ним. Хранятся отдельным состоянием, потому что
    // экран аккаунта показывает их в другом месте и в другом виде, а не строкой
    // подключения. Стартуем с кэша, если он был: счётчики аккаунта выводятся из
    // того же списка, и показать «0 из 0» при живом кэше значило бы соврать в
    // сторону «подписки нет». Пустой кэш — умолчание экрана.
    var account by remember {
        mutableStateOf(
            cachedListOnFirstFrame
                ?.takeIf { cacheOnFirstFrame.isNotEmpty() }
                ?.toAccountScreenState(DefaultAccountScreenState)
                ?: DefaultAccountScreenState,
        )
    }

    /**
     * Экран «Пожелания»: текст, отправка, итог.
     *
     * Живёт в состоянии приложения, а не в композиции экрана, потому что
     * отправляет [AppGraph.feedbackApi], а он есть только здесь. Уход с экрана
     * текст не теряет — вернувшись, человек продолжит с того же места.
     */
    var feedback by remember { mutableStateOf(FeedbackScreenState()) }

    /**
     * Идёт подготовка профиля перед подключением.
     *
     * Отдельный флаг, а не `prepareMessage`: подготовка — не ошибка, и показывать
     * её красной плашкой значило бы пугать пользователя нормальным процессом.
     */
    var preparing by remember { mutableStateOf(false) }

    /**
     * Тумблер «Подтверждать смену страны».
     *
     * Источник — несекретное хранилище настроек, а не сервер и не состояние
     * экрана: это предпочтение устройства, и оно переживает перезапуск. Раньше
     * тумблер показывал константу и ни на что не влиял — `SetConfirmCountrySwitch`
     * не обрабатывался вовсе.
     */
    var confirmCountrySwitch by remember { mutableStateOf(graph.settings.confirmCountrySwitch) }

    /** «Больше не спрашивать» — переживает перезапуск так же, как тумблер. */
    var dontAskCountrySwitch by remember { mutableStateOf(graph.settings.dontAskCountrySwitch) }

    // Тумблер в `account` синхронизируем с хранилищем ПОСЛЕ каждой перезагрузки
    // `/me`: `toAccountScreenState` переносит поле из `base` как есть, а `base` —
    // экранный дефолт с «включено». Без этой строки выключенный пользователем
    // тумблер возвращался бы к «включено» при первом обновлении списка.
    LaunchedEffect(account, confirmCountrySwitch) {
        if (account.confirmCountrySwitch != confirmCountrySwitch) {
            account = account.copy(confirmCountrySwitch = confirmCountrySwitch)
        }
    }

    /**
     * Проверка «не показывать шит повторно».
     *
     * `true` после того, как `SwitchCountrySheet` пробыл в разметке кадр:
     * `pendingSwitchCountry` переживает пересоздание активности (`rememberSaveable`),
     * а галочка — нет, и без этой проверки закрытый шит всплыл бы снова после
     * поворота. Один раз показали — либо подтвердили, либо отменили; состояние
     * шита больше не восстанавливаем.
     */
    var switchingChecked by remember { mutableStateOf(false) }

    /** Идёт обновление списка: экран говорит это словами, а не молчит. */
    var refreshingConfigs by remember { mutableStateOf(false) }

    /**
     * Выбранное подключение.
     *
     * `rememberSaveable`, а не `remember`: выбор переживает пересоздание
     * активности. Полный перезапуск приложения он НЕ переживает — это осознанно,
     * хранить выбор на диске сейчас нечем без новой зависимости.
     */
    var selectedConfigId by rememberSaveable { mutableStateOf<String?>(null) }

    /**
     * Producer авто-метрик: переходы состояния туннеля уходят в очередь, которую
     * отправляет `TelemetryWorker`.
     *
     * Без него очередь оставалась пустой, а воркер — ни с чем: отправка была
     * описана, а записывать события было некому. Подписка живёт в `DisposableEffect`
     * ниже, то есть умирает вместе с экраном; при пересоздании активности старый
     * коллектор гасится, новый подхватывает, а первое (текущее) значение потока
     * отбрасывает сам наблюдатель — иначе поворот экрана рождал бы событие.
     *
     * Адрес сервера не читаем: он доступен только из `.ovpn`, а лезть в файл с
     * приватным ключом ради строки метрики — не та цена. Честное «неизвестно», та
     * же граница, что в текстовом отчёте ниже.
     */
    val telemetryWatcher = remember(graph) {
        TunnelTelemetryWatcher(
            tunnel = tunnel,
            recorder = graph.telemetryRecorder,
            context = {
                val meta = graph.configManager.currentMeta()
                // Источник истины о РАБОТАЮЩЕМ подключении — мета профиля, а не
                // `selectedConfigId`. Прежний `meta?.configId ?: selectedConfigId`
                // смешивал два разных понятия: при смене конфига мета нового
                // профиля уже записана, а выбор указывает туда же, и «отключено»
                // прежнего туннеля помечалось новым сервером (issue #25).
                // Падение на выбор убрано намеренно: когда меты нет, конфиг
                // отключения неизвестен — честный `null`, а не подстановка того,
                // что сейчас выбрано на экране.
                TelemetryContext(
                    configId = meta?.configId,
                    configName = meta?.configId?.let { id -> configs.firstOrNull { it.id == id }?.name },
                    // Адрес — из меты, записанной при сохранении профиля: в
                    // `.ovpn` лежит приватный ключ, и читать его ради строки
                    // метрики незачем.
                    server = meta?.serverHostPort,
                )
            },
        )
    }

    DisposableEffect(telemetryWatcher) {
        telemetryWatcher.start(scope)
        onDispose { telemetryWatcher.stop() }
    }

    /** Корутина отложенного повтора после «Обновить список». Одна, не цикл. */
    var refreshRetry by remember { mutableStateOf<Job?>(null) }

    // --- Обновление приложения ---
    //
    // Проверка и установка живут здесь по той же причине, что и туннель:
    // установка APK требует активности — системный диалог запускается только
    // через ActivityResultLauncher.

    val updateChecker = remember {
        // enforceMinSupported = !DEBUG: отладочные сборки идут с versionCode = 1,
        // и порог поддерживаемых версий запер бы разработку вне приложения.
        UpdateChecker(
            currentVersionCode = BuildConfig.VERSION_CODE,
            service = graph.updateApi,
            enforceMinSupported = !BuildConfig.DEBUG,
        )
    }
    val apkDownloader = remember {
        ApkDownloader(ApiClient.downloadClientFor(API_BASE_URL), context.cacheDir)
    }
    val apkInstaller = remember { ApkInstaller(context) }

    val verdictStore = remember { UpdateVerdictStore(File(context.filesDir, "update-verdict.txt")) }

    // Стартовое состояние — ИЗ ПАМЯТИ, а не Idle.
    //
    // Проверено на телефоне: с Idle приложение на холодном старте успевало
    // показать рабочий экран, пока шла сетевая проверка, и блокировку можно
    // было обойти, просто вернувшись в приложение. Блокировка обязана
    // действовать с первого кадра, поэтому прошлый вердикт читается здесь же,
    // до первой композиции.
    var updateState by remember {
        mutableStateOf(restoredUpdateState(BuildConfig.VERSION_CODE, verdictStore.read(), !BuildConfig.DEBUG))
    }
    var updateMessage by remember { mutableStateOf<String?>(null) }
    var updateBannerDismissed by remember { mutableStateOf(false) }

    // Состояние закачки живёт в WorkManager, а не в композиции. Раньше оно было
    // локальным флагом, и пересоздание активности его теряло: прогресс пропадал,
    // а второй тап плодил параллельные загрузки одного APK.
    //
    // `Ready` размечаем по файлу на диске: WorkManager помнит завершённую работу,
    // но единственное доказательство, что APK действительно скачан, — сам файл.
    // Показать «Установить» для того, чего нет, значило бы вести в никуда.
    val rawDownloadState by remember(context) {
        UpdateDownloadScheduler.observe(context)
    }.collectAsStateWithLifecycle(initialValue = UpdateDownloadState.Idle)

    // «Готово» подтверждается ФАЙЛОМ, а не памятью воркера.
    //
    // Воркер помнит «работа удалась», но не помнит, ЧЬЯ это была версия. Если
    // скачали сборку 120, а на сервере уже 123, баннер показывал «Обновление
    // скачано», а установка искала файл под 123 и не находила его — на одном
    // экране «скачано» и «файл не найден» одновременно. Файл привязан к версии,
    // поэтому именно он и решает: нет `update-<текущая>.apk` — нет готовности.
    val downloadState = if (rawDownloadState is UpdateDownloadState.Ready) {
        val version = (updateState as? UpdateUiState.Available)?.versionCode
        if (version != null && ApkDownloader.readyFile(context.cacheDir, version) != null) {
            UpdateDownloadState.Ready
        } else {
            // Скачано что-то, что уже не предложить: показываем приглашение
            // скачать заново, а не мёртвую кнопку «Установить».
            UpdateDownloadState.Idle
        }
    } else {
        rawDownloadState
    }

    // Мусор от ЧУЖИХ версий не нужен; нужные берегём — их докачает следующая
    // попытка или отдаст установщик.
    //
    // **Ключ — `updateState`, и без него был дефект.** Скачанное обновление
    // лежит под номером ДОСТУПНОЙ версии (123), а `BuildConfig.VERSION_CODE` —
    // это версия УСТАНОВЛЕННОЙ (119). С одним лишь `VERSION_CODE` каждый запуск
    // стирал скачанное обновление как «чужое»: баннер говорил «скачано», кнопка
    // не находила файл. Эффект перезапускается, когда проверка узнала версию, —
    // тогда-то её и добавляем в список нужных.
    LaunchedEffect(updateState) {
        // Checking/Failed не повод стирать скачанное: «проверить снова» после
        // загрузки раньше удаляло готовый APK и уносило с экрана «Установить».
        val keep = updateCacheKeepVersions(updateState, BuildConfig.VERSION_CODE) ?: return@LaunchedEffect
        apkDownloader.clearStale(*keep.toIntArray())
    }

    val updateProgress = (downloadState as? UpdateDownloadState.Downloading)?.percent
    val updatePausedAt = (downloadState as? UpdateDownloadState.Paused)?.percent

    // Проверка обновлений: сразу при запуске и дальше периодически, пока экран
    // жив. Раньше проверка была ровно одна — при холодном старте, и человек,
    // вернувшийся в приложение из фона, новых версий не видел: приходилось
    // выгружать приложение целиком.
    LaunchedEffect(Unit) {
        while (true) {
            updateState = updateChecker.check()
            // Вердикт запоминается, чтобы блокировка не ждала сеть при следующем
            // запуске. Состояние Failed не пишем: оно про сеть, а не про версии.
            val available = updateState as? UpdateUiState.Available
            if (available != null) {
                verdictStore.write(latest = available.versionCode, minSupported = graph.updateApi.minSupported())
            }
            kotlinx.coroutines.delay(UPDATE_CHECK_INTERVAL_MILLIS)
        }
    }

    // Результат система показывает сама (диалог установки или сообщение об
    // ошибке). Здесь ловится только отказ запустить установщик.
    val installLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { /* результат установки система показывает сама */ }

    // Загрузка списка — одна на три случая: первичную загрузку при входе,
    // обновление по кнопке и отложенный повтор. Три копии разошлись бы.
    //
    // **Истёкшие подключения не показываем.** Выбирать в них нечего, и строка,
    // которую нельзя выбрать, — шум. Фильтр стоит здесь, где список
    // ПРОИЗВОДИТСЯ, а не в композабле: так он лежит рядом с источником данных и
    // не прячется в разметке. Момент «сейчас» передаём в преобразование явно —
    // подписи срока должны быть детерминированы.
    suspend fun loadConfigs() {
        val token = sessionToken ?: return
        graph.apiClient.sessionToken = token
        val result = graph.configApi.listConfigs()

        // Сервер не принял токен: сессия на устройстве недействительна.
        //
        // Просто повторять запрос нельзя — приложение как раз и зацикливалось:
        // десятки `GET /me` подряд по одному в секунду, все 401, и ни одного
        // перехода на вход. Со стороны это «приложение зависло, список не
        // обновляется». Сбрасываем сессию ОДИН раз и честно уводим на вход.
        val unauthorized =
            (result.exceptionOrNull() as? ApiException)?.error is ApiError.Unauthorized
        if (unauthorized) {
            if (!sessionExpiredHandled) {
                sessionExpiredHandled = true
                graph.signOut()
                signedOut = true
            }
            return
        }

        val list = result.getOrNull()
        // Кэш обновляется тем же правилом, что и экран: успех — новый список,
        // неудача — прежний остаётся целым (`cacheAfterRefresh`). Неудачное
        // обновление НЕ должно стирать сохранённое, иначе одна сетевая ошибка
        // на холодном старте оставит экран пустым — то, от чего кэш и заведён.
        val merged = cacheAfterRefresh(graph.subscriptionCache.load(), list)
        if (list != null) {
            graph.subscriptionCache.save(list)
        }
        // Признак «данные из кэша» снимается ТОЛЬКО успешным ответом: пока сеть
        // не подтвердила список, на экране либо прежний кэш, либо он же после
        // неудачи — и то и другое честно помечать как сохранённое.
        if (list != null) configsFromCache = false
        // Экран «Аккаунт» питается тем же ответом `/me`, что и список: сервер
        // отдаёт там лимит устройств и срок подписки, и без этого экран показывал
        // «0 из 0» и «—». Считаем от `merged`, а не от `list`: при неудачном
        // обновлении показываем данные кэша, и счётчики обязаны описывать ТО ЖЕ,
        // что видит пользователь. Считаем ДО фильтра — «N истекли» должно видеть
        // и истёкшие строки, которые из списка подключений убраны.
        //
        // `merged == null` (ни кэша, ни свежего ответа) оставляет account
        // прежним: «не знаем» не превращается в «0 из 0» повторно.
        if (merged != null) {
            account = merged.toAccountScreenState(account)
        }
        configs = merged
            ?.configs
            ?.toRowStates(System.currentTimeMillis() / 1000)
            ?.filter { it.status == ConfigRowStatus.Available }
            .orEmpty()
    }

    // Первичная загрузка при получении токена. Ключ — сам токен: без
    // наблюдаемого ключа список остался бы пустым до случайной перерисовки,
    // когда вход завершится.
    LaunchedEffect(sessionToken) {
        if (sessionToken == null) return@LaunchedEffect
        loadConfigs()
    }

    // Показать выбранную строку выбранной. Статус Selected включает в ConfigRow
    // и рамку, и значок «Выбрано» — отдельного параметра экрану не нужно.
    // Копия строки, а не флаг: решение «что выбрано» приходит готовым, как и
    // «истекло», — экран по-прежнему решает только «как показать».
    val displayConfigs = remember(configs, selectedConfigId) {
        configs.map { row ->
            if (row.id == selectedConfigId) {
                row.copy(status = ConfigRowStatus.Selected)
            } else {
                row
            }
        }
    }

    // Автовыбор на пустом выборе: на чистой установке `selectedConfigId` — `null`,
    // и список рисовался без единой выделенной строки. Что значит «первый», почему
    // мёртвое не выделяем и почему сохранённый выбор не перебивается — в
    // `pickDefaultConfigId`.
    //
    // **Ключ — только `configs`, и это принципиально.** Список приходит
    // асинхронно, и эффект обязан сработать, когда он наконец пришёл. Ключ по
    // `selectedConfigId` перезапускал бы эффект на каждый тап по строке, а по
    // `displayConfigs` — затирал бы выбор тем, что сам же и нарисовал. С одним
    // `configs` тап по существующей строке не сбрасывается: пока id ещё в
    // списке, `pickDefaultConfigId` возвращает его как есть. Если id исчез
    // (сервер перевыпустил ключ), функция выбирает первый живой — иначе на
    // экране не было бы выбранной строки, а «Подключить» шёл бы в 404.
    //
    // **Вторым кандидатом — профиль, который уже стоит.** Если выбранный
    // пользователем id исчез, выделение обязано указать на профиль из файла:
    // иначе показанное «выбрано» разойдётся с тем, что реально поднято. И он
    // годится только если ЕСТЬ в списке. Если же нет обоих id, автовыбор берёт
    // первый живой. `currentMeta()` читает файл, поэтому — в эффекте, а не в
    // композиции.
    LaunchedEffect(configs) {
        val persistedId = graph.configManager.currentMeta()?.configId
        selectedConfigId = pickDefaultConfigId(
            configs,
            pickCurrentConfigId(configs, selectedConfigId, persistedId),
        )
    }

    // Имя работающего подключения — честный источник — метаданные установленного
    // профиля: именно тот configId, что лежит в файле, отдан туннелю. Читаем его
    // в эффекте, а не в композиции: `currentMeta()` трогает файл, и на главном
    // потоке во время композиции это I/O. Сопоставляем id со списком, чтобы
    // показать человеческое имя, а не идентификатор; если такого подключения в
    // списке уже нет (истекло, отозвано) — падаем на имя выбранного, и лишь
    // затем на `null`. Пересчитываем по смене статуса: профиль пишется перед
    // поднятием туннеля, поэтому к моменту «Подключено» метаданные уже готовы.
    var runningConfigName by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(status, configs, selectedConfigId) {
        val runningId = graph.configManager.currentMeta()?.configId
        runningConfigName = configs.firstOrNull { it.id == runningId }?.name
            ?: configs.firstOrNull { it.id == selectedConfigId }?.name
    }

    /**
     * Число активных обходов — ПРИМЕНЁННЫХ сервисом, а не записанных в файл.
     *
     * Раньше здесь считались строки файла обходов. Это число могло быть больше
     * применённого: часть строк бывает битой, а на API < 33 `excludeRoute` не
     * существует. Показать число строк — значит заявить об обходе, которого на
     * устройстве нет: недоказанное утверждение, недопустимое по §6. Источник
     * теперь — сам сервис: он кладёт в широковещание состояния счётчик
     * состоявшихся исключений (см. `applyBypassRoutes`), контроллер отдаёт его
     * потоком, а мы читаем. Дефолт `0` — безопасная сторона.
     */
    val bypassCount by tunnel.appliedBypass.collectAsState()

    // Применяет ли это устройство исключения обходов. Считаем один раз здесь,
    // у источника данных об обходах, и передаём вниз вместе со счётчиком: иначе
    // проверка версии расползлась бы по экранам. `excludeRoute` есть только с
    // Android 13 (API 33); при minSdk 26 на API 26–32 файл обходов лежит, но
    // маршруты не исключаются — и экран обязан это сказать, а не обещать обход.
    val bypassSupported = Build.VERSION.SDK_INT >= 33

    /**
     * Задуманы ли обходы вовсе — по числу строк в записанном файле обходов.
     *
     * Это НАМЕРЕНИЕ, а не результат: список непуст даже там, где устройство не
     * может применить ни одного маршрута (API < 33). Отдельный вход нужен
     * именно поэтому: `appliedBypass` на таких устройствах всегда `0`, и вывести
     * из него «пользователь настраивал обход» нельзя — иначе экран снова
     * потеряет ветку «обход недоступен на этой версии Android».
     *
     * Источник — сам файл, а не только что полученный из сети список: при
     * перезапуске приложения списка в памяти нет, а файл с обходами уже лежит.
     * Пересчёт — по смене статуса: файл пишется перед подключением; чтение на IO.
     * Дефолт `false` — безопасная сторона: не зная о намерении, экран молчит об
     * обходе, а не обещает его.
     */
    var bypassConfigured by remember { mutableStateOf(false) }
    LaunchedEffect(status) {
        val bypassFile = File(context.filesDir, BYPASS_FILE_NAME)
        bypassConfigured = withContext(Dispatchers.IO) {
            runCatching { bypassFile.readLines().any { it.isNotBlank() } }.getOrDefault(false)
        }
    }

    /**
     * Подтверждённое переключение на другое подключение.
     *
     * Порядок обязателен и повторяет ручной путь: подготовить профиль целевого
     * конфига (при готовом кэше сети не трогаем), затем переподнять туннель.
     * `disconnect` + `connect` — а не «reconnect»: отдельного метода переключения
     * у движка нет, и придумывать его сейчас значило бы обещать больше, чем есть.
     *
     * Флаг `switching` (он же `switchingWarning` на экране) поднимается на время
     * и снимается ВСЕГДА — и при отказе тоже: иначе экран навсегда остался бы в
     * состоянии «идёт переключение». Токен поколения гасит гонку: если за время
     * переключения пользователь запустил другое, устаревшая работа не пишет
     * состояние (сверив токен) — иначе она сняла бы флаг у актуальной.
     */
    fun performSwitch(targetId: String) {
        switchingJob?.cancel()
        val token = ++switchToken
        switchingJob = scope.launch {
            switching = true
            prepareMessage = null
            try {
                when (val prepared = graph.preparer.ensureProfile(targetId)) {
                    PrepareResult.Ready -> {
                        // Опускаем текущий туннель, чтобы он не читал файл, который
                        // вот-вот подменится новым профилем. Останов смены конфига
                        // — тоже пользовательский: разрыв прежнего туннеля не сбой,
                        // и в статистике ошибок ему не место (issue #26).
                        telemetryWatcher.noteUserDisconnect()
                        viewModel.disconnect()
                        // Обходы к новому профилю: файл пишем перед connect по той
                        // же причине, что и в ветке Connect (см. ниже).
                        writeBypassFile(context, graph.bypassRoutes.routes())
                        viewModel.connect()
                        selectedConfigId = targetId
                    }
                    PrepareResult.NoActiveConfig -> prepareMessage = "Нет активных подключений"
                    PrepareResult.SubscriptionExpired -> prepareMessage = "Подписка истекла"
                    PrepareResult.Revoked -> prepareMessage = "Доступ к подключению отозван"
                    is PrepareResult.Failed -> prepareMessage = prepared.reason
                }
            } finally {
                // Снимаем флаг только если это по-прежнему наше поколение: иначе
                // устаревшая работа погасила бы индикатор актуальной.
                if (token == switchToken) switching = false
            }
        }
    }

    // Шит подтверждения смены страны рисуется ПОВЕРХ экранов, поэтому лежит в
    // том же Box, что и AppRoot, и ПОСЛЕ него: в Compose верхний слой — последний
    // потомок, и поставленный до AppRoot шит оказался бы под ним.
    Box(modifier = Modifier.fillMaxSize()) {
    AppRoot(
        prefilledNonce = prefilledNonce,
        onPrefilledNonceConsumed = authViewModel::consumePrefilledNonce,
        state = AppRootState(
            status = status,
            failureReason = failureReason,
            configs = displayConfigs,
            // Имя работающего подключения: см. LaunchedEffect выше. Нужно экрану
            // подключения, чтобы подзаголовком показать «какой конфиг работает»
            // при поднятом туннеле.
            runningConfigName = runningConfigName,
            // Число применённых обходов (не строк в файле): см. `appliedBypass`
            // выше. Нужно экрану подключения, чтобы при активных обходах честно
            // сказать, что часть трафика идёт мимо туннеля, а не молчать под
            // «Подключено».
            bypassCount = bypassCount,
            // Поддерживает ли эта версия Android исключения обходов: см. выше.
            bypassSupported = bypassSupported,
            // Задуманы ли обходы вовсе (непустой файл): см. `bypassConfigured`
            // выше. Нужно экрану, чтобы не спутать «обходов нет» с «обход
            // задуман, но не применён»: применённое число на API < 33 всегда 0,
            // и намерение приходится везти отдельным входом.
            bypassConfigured = bypassConfigured,
            // Экран «Обходы»: каталог РФ-сервисов, поиск, свой обход. Источник —
            // BypassViewModel, который сам берёт данные из сети; здесь только
            // передаём состояние вниз.
            bypass = bypassState,
            // Данные экрана «Аккаунт»: заполняются из `/me` в loadConfigs. Здесь —
            // то, что успело прийти (или умолчание, если ответа ещё нет).
            account = account,
            feedback = feedback,
            preparing = preparing,
            refreshingConfigs = refreshingConfigs,
            // Пометка «данные из кэша». `null`, когда список свежий (или когда
            // показывать нечего) — тогда экран молчит и §6 не нарушен.
            configsStaleNote = stalenessNote(configsFromCache, refreshingConfigs),
            switchingInProgress = switching,
            prepareError = prepareMessage,
            // Состояние входа приходит от AuthViewModel: экран ожидания показывает
            // «проверяем…»/ошибку, а AppRoot по `signedIn` уводит на подключение.
            signingIn = authState is AuthUiState.Polling,
            loginError = (authState as? AuthUiState.Failed)?.reason,
            signedIn = authState is AuthUiState.SignedIn,
            signedOut = signedOut,
            // Итог проверки сохранённой сессии: `null` пока не проверено,
            // `true` — AppRoot пропускает вход и ведёт на подключение (§3.3).
            sessionRestored = sessionRestored,
            // Демонстрационный проход — только в отладочной сборке. В release
            // `BuildConfig.DEBUG` == false, и кнопки на экране ожидания нет.
            // BuildConfig лежит в этом же пакете, отдельный импорт не нужен.
            showDemoButton = BuildConfig.DEBUG,
            // Версия и SHA — из BuildConfig, то есть из того, чем собрал CI.
            // Раньше на экранах стояла константа «1.0.0», расходившаяся со сборкой.
            build = BuildInfo(
                versionName = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
                gitSha = BuildConfig.GIT_SHA,
            ),
            update = updateState,
            // `downloadState` уже сверен с файлом на диске (см. его объявление):
            // «готово» приходит только когда `update-<текущая>.apk` лежит. Здесь
            // остаётся лишь пауза, которую воркер помнит отдельно.
            updateDownload = if (updatePausedAt != null) {
                UpdateDownloadState.Paused(updatePausedAt)
            } else {
                downloadState
            },
            updateMessage = updateMessage,
            updateBannerDismissed = updateBannerDismissed,
            // Подсказка про Always-on: предлагаем, когда туннель поднят и
            // пользователь её ещё не отклонял. Состояние всегда
            // VerifyingProtection (щупа нет), поэтому без этой правки подсказка
            // не показалась бы никому.
            suggestAlwaysOn = shouldSuggestAlwaysOn(
                hint = AlwaysOnGuidance.hint(
                    status = status,
                    // Определить, включён ли Always-on, программно нельзя:
                    // система не отдаёт эту настройку приложению. Считаем, что
                    // не включён, и полагаемся на отказ пользователя — иначе
                    // подсказка не показалась бы вообще.
                    alreadyEnabled = false,
                    dismissed = graph.settings.alwaysOnHintDismissed,
                ),
                dismissed = graph.settings.alwaysOnHintDismissed,
            ),
        ),
        // Двойной жест «Назад» на главном экране сворачивает приложение, а не
        // завершает: под туннелем может идти трафик, и случайный свайп не должен
        // его обрывать. Завершает приложение только система (или явный выход).
        //
        // `LocalContext` здесь — это activity (контент рисуется её `setContent`),
        // поэтому сворачиваем через неё. Приведение безопасно: в ином окружении
        // сворачивать нечего, и `null`-безопасный вызов просто ничего не сделает.
        onMinimize = { (context as? android.app.Activity)?.moveTaskToBack(true) },
        onIntent = { intent ->
            // Действие пользователя — в общий лог, который уезжает в отчёте.
            // Без этой строки в отчёте видно, что делало ядро, но не видно, что
            // нажимал человек: разбор упирался в догадки о порядке действий.
            //
            // Пишем только имя намерения и параметр действия: введённые руками
            // тексты и содержимое профиля в лог не попадают.
            graph.logBuffer.add(
                "UI: " + intent::class.simpleName +
                    ((intent as? AppIntent.ConnectionAction)?.let { "(${it.action})" } ?: ""),
            )
            when (intent) {
                AppIntent.CheckForUpdate -> scope.launch {
                    updateState = UpdateUiState.Checking
                    updateMessage = null
                    updateState = updateChecker.check()
                }

                AppIntent.DownloadUpdate -> scope.launch {
                    // Ссылку берём заново: между проверкой и нажатием прошло
                    // время, и релиз мог обновиться.
                    val info = graph.updateApi.latestRelease().getOrNull()
                    if (info == null) {
                        updateMessage = "не удалось получить ссылку на обновление"
                        return@launch
                    }
                    // Разрешение спрашиваем ДО закачки: качать 106 МБ, чтобы
                    // потом упереться в запрет установки, — заведомо впустую.
                    if (!apkInstaller.canInstall()) {
                        // Не молчим и не показываем «скачано»: ведём туда, где
                        // разрешение включается.
                        updateMessage = "разрешите установку из этого источника"
                        runCatching { installLauncher.launch(apkInstaller.unknownSourcesIntent()) }
                        return@launch
                    }
                    updateMessage = null
                    // Версию берём из того же тега, что показывал баннер: APK
                    // кладётся под своим номером, и огрызок не подставится чужому.
                    val version = com.impossi8le.vpnapp.domain.update
                        .parseReleaseTag(info.tagName)
                        ?: (updateState as? UpdateUiState.Available)?.versionCode
                    if (version == null) {
                        updateMessage = "не удалось определить номер версии"
                        return@launch
                    }
                    UpdateDownloadScheduler.enqueue(context, info.apkUrl, version)
                }

                // Пауза: отменяет работу, СОХРАНЯЯ огрызок. Продолжение пойдёт
                // с того же места — за это отвечает Range в ApkDownloader.
                AppIntent.PauseUpdateDownload -> {
                    val version = (updateState as? UpdateUiState.Available)?.versionCode
                    if (version != null) UpdateDownloadScheduler.pause(context)
                }

                // Отложить: пользователь не хочет занимать место в кеше.
                AppIntent.DismissUpdateBanner -> {
                    updateBannerDismissed = true
                    (updateState as? UpdateUiState.Available)?.versionCode?.let {
                        UpdateDownloadScheduler.cancel(context, it)
                    }
                }

                // Установка уже скачанного APK. Отдельный интент, потому что
                // после успешной закачки кнопка обязана остаться рабочей: раньше
                // прогресс гасился, экран возвращался к «Обновить», и путь к
                // установке терялся вместе со скачанным файлом.
                AppIntent.InstallDownloadedUpdate -> {
                    val version = (updateState as? UpdateUiState.Available)?.versionCode
                    val file = version?.let { ApkDownloader.readyFile(context.cacheDir, it) }
                    when {
                        file == null -> {
                            // Файла нет: его могли убрать из кеша. Врать про
                            // «скачано» нельзя — предлагаем скачать заново.
                            updateMessage = "скачанный файл не найден, скачайте заново"
                        }

                        !apkInstaller.canInstall() -> {
                            updateMessage = "разрешите установку из этого источника"
                            runCatching { installLauncher.launch(apkInstaller.unknownSourcesIntent()) }
                        }

                        else -> {
                            updateMessage = null
                            runCatching { installLauncher.launch(apkInstaller.install(file)) }
                                .onFailure { updateMessage = "на устройстве нечем установить APK" }
                        }
                    }
                }

                AppIntent.DismissUpdateBanner -> updateBannerDismissed = true

                // Отказ помним навсегда: подсказка привязана к «туннель поднят»,
                // а он поднимается при каждом подключении — без хранения она
                // возвращалась бы каждый раз.
                AppIntent.DismissAlwaysOnHint -> graph.settings.alwaysOnHintDismissed = true

                // Действия по матрице кнопки из макета.
                is AppIntent.ConnectionAction -> scope.launch {
                    when (intent.action) {
                        // Сначала профиль, потом туннель. Если профиль уже лежит
                        // и годен, ensureProfile НЕ обращается к сети — поднимаем
                        // из файла (см. ProfilePreparer). Только на Ready зовём
                        // connect: поднять интерфейс без файла профиля нельзя, а
                        // молчаливая кнопка хуже честной причины.
                        StatusAction.Connect -> {
                            // Прошлая причина не должна пережить новую попытку.
                            prepareMessage = null
                            // Пока готовится профиль (до пяти секунд), на экране
                            // обязан быть виден признак работы: иначе нажатие
                            // выглядит как «ничего не произошло».
                            preparing = true
                            // Разрешение на уведомления спрашиваем ЗДЕСЬ, перед
                            // первым подключением: на Android 13+ без него
                            // система молча прячет и постоянную карточку
                            // foreground-сервиса, и пользователь не видит, что
                            // туннель поднят. Отказ подключение не блокирует —
                            // уведомление это удобство, а не защита.
                            ensureNotificationPermission()
                            // Выбранное подключение, а не «первое активное»:
                            // без id клиент готовил конфиг из кэша/первый из списка,
                            // и выбор страны на экране ни на что не влиял — человек
                            // жал «Подключить» и уезжал не туда, куда выбрал.
                            val prepared = try {
                                graph.preparer.ensureProfile(selectedConfigId)
                            } finally {
                                preparing = false
                            }
                            when (prepared) {
                                PrepareResult.Ready -> {
                                    // Обходы тянем ПЕРЕД connect: файл должен
                                    // быть на диске к моменту, когда сервис
                                    // начнёт его читать. Неудача загрузки даёт
                                    // пустой список — подключение не блокируется.
                                    writeBypassFile(context, graph.bypassRoutes.routes())
                                    viewModel.connect()
                                }
                                PrepareResult.NoActiveConfig -> prepareMessage =
                                    "Нет активных подключений"
                                PrepareResult.SubscriptionExpired -> prepareMessage =
                                    "Подписка истекла"
                                PrepareResult.Revoked -> prepareMessage =
                                    "Доступ к подключению отозван"
                                is PrepareResult.Failed -> prepareMessage = prepared.reason
                            }
                        }

                        // «Отменить» и «Отключить» — разные подписи, но действие
                        // одно: опустить то, что поднимается или уже поднято.
                        //
                        // Перед опусканием помечаем остановку КАК ПОЛЬЗОВАТЕЛЬСКУЮ:
                        // иначе разрыв, пришедший следом, ушёл бы в телеметрию как
                        // сбой (`error tunnel_dropped`), и отмена завышала бы счёт
                        // проблем с сервером. «Пользователь передумал» и «сервер не
                        // отвёл» — разные вещи (issue #26).
                        StatusAction.Cancel,
                        StatusAction.Disconnect,
                        -> {
                            telemetryWatcher.noteUserDisconnect()
                            viewModel.disconnect()
                        }

                        StatusAction.Retry -> viewModel.reverify()

                        StatusAction.OpenSettings -> openVpnSettings(context)

                        StatusAction.RefreshAccess -> Unit
                    }
                }

                AppIntent.StartLogin -> authViewModel.startLogin()

                // «Открыть Telegram ещё раз» — показать бот, где пользователь
                // читает код. Это НЕ изменение состояния входа, поэтому кнопка
                // работает и во время опроса.
                //
                // Открываем ОСНОВНОЙ бот входа, а не поддержку: в боте поддержки
                // нет кнопки «Подтвердить вход», и вход там не завершить — тупик.
                // Ссылку помним в [loginDeepLink], потому что после ошибки кода
                // состояние уходит в `Failed` и `challenge` пропадает.
                AppIntent.OpenTelegram -> {
                    val link = loginDeepLink
                        ?: ((authViewModel.state.value as? AuthUiState.AwaitingNonce)?.challenge
                            ?: (authViewModel.state.value as? AuthUiState.Polling)?.challenge)
                            ?.deepLink
                    if (link != null) {
                        openTelegramLink(context, link)
                    } else {
                        // Ссылки ещё нет (сбой до старта входа). Сказать об этом
                        // честно лучше, чем увести человека в чужой чат.
                        prepareMessage = "Ссылка на вход ещё не готова. Нажмите «Войти» заново."
                    }
                }

                AppIntent.SignOut -> scope.launch {
                    // Порядок гашения — внутри `AppGraph.signOut()`: туннель →
                    // профиль с метаданными → сессия → токен в памяти. Здесь только
                    // вызов и очистка состояния входа; следом AppRoot уводит на вход.
                    graph.signOut()
                    authViewModel.signOut()
                    signedOut = true
                    // Раскрытие ID — про конкретную сессию: на экране входа
                    // чужого аккаунта маска обязана вернуться сама.
                    account = account.copy(telegramIdRevealed = false)
                }

                // AppRoot уже вернул на вход — снимаем признак, чтобы следующий
                // выход в этом же сеансе снова считался новым событием.
                AppIntent.SignOutHandled -> signedOut = false

                // Ручной ввод кода из бота — единственная защита входа от
                // подмены. Код уходит в ViewModel, тот опрашивает сервер до
                // терминального состояния.
                is AppIntent.SubmitNonce -> authViewModel.submitNonce(intent.nonce)

                // «Обновить список». Раньше падало в `else -> Unit`, и кнопка
                // молчала. Теперь: показать «идёт обновление…», перезагрузить
                // список и ОДИН раз запросить ещё раз по таймеру — пользователь
                // просил именно отложенный повтор, а не мгновенный дубль.
                AppIntent.RefreshConfigs -> scope.launch {
                    refreshingConfigs = true
                    try {
                        loadConfigs()
                    } finally {
                        refreshingConfigs = false
                    }
                    // Прошлый повтор отменяем: два нажатия подряд не должны
                    // породить два независимых таймера.
                    refreshRetry?.cancel()
                    refreshRetry = scope.launch {
                        delay(REFRESH_RETRY_DELAY_MS)
                        loadConfigs()
                    }
                }

                // Тап по строке подключения — единая точка входа для выбранной и
                // невыбранной строки (issue #19).
                //
                // Что делает тап, решает [routeConfigTap]: при отсутствии живого
                // соединения — только выбор (профиль под него ещё НЕ готовится,
                // подготовка идёт на «Подключить»); по уже работающему
                // подключению — ничего (переключаться некуда); по другому при
                // живом соединении — путь смены подключения.
                //
                // **Имя цели берём ДО вопроса и не теряем подтверждение молча.**
                // Раньше при `targetName == null` (списка нет или обновляется)
                // срабатывал `performSwitch` БЕЗ спроса: соединение рвалось без
                // согласия пользователя. Теперь имени нет — честно сообщаем, что
                // подключение недоступно, а не рвём связь тихо.
                is AppIntent.TapConfig -> {
                    val targetName = configs.firstOrNull { it.id == intent.id }?.name
                    when (
                        routeConfigTap(
                            tappedId = intent.id,
                            selectedId = selectedConfigId,
                            liveConnection = status.hasLiveConnection,
                        )
                    ) {
                        is ConfigTapRouting.Choose ->
                            selectedConfigId = intent.id

                        is ConfigTapRouting.AlreadyRunning -> Unit

                        is ConfigTapRouting.Switch -> when {
                            // Имени нет — переключение невозможно: без имени шит
                            // подтверждения не собрать, а обойти его значило бы
                            // сорвать связь без согласия. Говорим об этом прямо.
                            targetName == null ->
                                prepareMessage = "Не удалось определить подключение. Обновите список."

                            // Спрашивать ли — решает чистая функция по двум
                            // предпочтениям: тумблеру в аккаунте и галочке
                            // «больше не спрашивать».
                            askBeforeCountrySwitch(confirmCountrySwitch, dontAskCountrySwitch) -> {
                                pendingSwitchCountry = targetName
                                pendingSwitchId = intent.id
                                pendingSwitchDontAsk = false
                            }

                            // Вопрос снят — переключаемся сразу: лишний тап там,
                            // где обрыв соединения и так ожидаем, только мешает.
                            else -> performSwitch(intent.id)
                        }
                    }
                }

                // Тумблер «Подтверждать смену страны»: сохраняем в несекретное
                // хранилище, чтобы выбор пережил перезапуск. Раньше интент не
                // обрабатывался, и тумблер показывал константу.
                is AppIntent.SetConfirmCountrySwitch -> {
                    confirmCountrySwitch = intent.enabled
                    graph.settings.confirmCountrySwitch = intent.enabled
                }

                // «Показать/Скрыть» Telegram ID в аккаунте. Интент объявлялся и
                // пробрасывался из экрана, но ветки не было — нажатие молча
                // уходило в `else -> Unit`. Раскрытие живёт в состоянии
                // приложения, а не в маппинге: оно про действие пользователя, а
                // не про ответ сервера.
                AppIntent.ToggleTelegramId ->
                    account = account.copy(telegramIdRevealed = !account.telegramIdRevealed)

                // «Техподдержка»: открыть бота в Telegram. Telegram может не
                // стоять — тогда `startActivity` бросит ActivityNotFoundException,
                // и приложение НЕ должно упасть из-за отсутствия мессенджера.
                AppIntent.OpenSupportChat -> openSupportBot(context)

                // Пожелание: текст меняется на экране, отправка идёт сетью.
                // Исход возвращаем в состояние — экран обязан сказать «спасибо»
                // или «не ушло», иначе нажатие выглядит как молчание.
                is AppIntent.FeedbackTextChanged ->
                    feedback = feedback.copy(text = intent.text, message = null)

                AppIntent.SubmitFeedback -> {
                    if (feedback.text.isNotBlank() && !feedback.sending) {
                        val text = feedback.text
                        feedback = feedback.copy(sending = true, message = null)
                        scope.launch {
                            feedback = when (
                                val result =
                                    graph.feedbackApi.send(text, BuildConfig.VERSION_CODE)
                            ) {
                                FeedbackResult.Sent -> feedback.copy(
                                    sending = false,
                                    sent = true,
                                    message = "Спасибо! Пожелание отправлено.",
                                )

                                FeedbackResult.NotAuthorized -> feedback.copy(
                                    sending = false,
                                    message = "Сессия истекла — войдите заново. Текст сохранён.",
                                )

                                is FeedbackResult.Retry -> feedback.copy(
                                    sending = false,
                                    message = "Не отправлено. Проверьте связь и повторите.",
                                )
                            }
                        }
                    }
                }

                AppIntent.OpenDownloadPage -> openDownloadPage(context)

                // Отчёт поддержке: собрать текст из неличных данных, положить его
                // в кеш и в буфер обмена, открыть бота. Файл в кеше и буфер — два
                // способа донести отчёт до чата: глубокой ссылкой Telegram нельзя
                // приложить файл, а вставить из буфера можно. Ключевой материал и
                // содержимое `.ovpn` в отчёт не попадают — см. buildDiagnostics.
                AppIntent.SendDiagnostics -> {
                    val runningId = graph.configManager.currentMeta()?.configId
                    val configId = runningId ?: selectedConfigId
                    val configName = configs.firstOrNull { it.id == configId }?.name
                    val report = buildDiagnostics(
                        DiagnosticsInput(
                            versionName = BuildConfig.VERSION_NAME,
                            versionCode = BuildConfig.VERSION_CODE,
                            gitSha = BuildConfig.GIT_SHA,
                            androidRelease = Build.VERSION.RELEASE,
                            deviceModel = Build.MODEL,
                            tunnelState = status.label(),
                            configId = configId,
                            configName = configName,
                            // Адрес берём из меты: он записан при сохранении
                            // профиля, когда текст был на руках. Читать `.ovpn`
                            // ради этой строки не нужно, а он содержит ключ.
                            serverHostPort = graph.configManager.currentMeta()?.serverHostPort,
                            timestampIso = Instant.now().toString(),
                        ),
                    )
                    // Файл и буфер — вспомогательные: их провал не должен мешать
                    // главному действию — открыть бота.
                    runCatching {
                        File(context.cacheDir, DIAGNOSTICS_FILE_NAME).writeText(report)
                    }
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    // Копирование БЕЗ сообщения: текст кладём в буфер во всех
                    // исходах, а говорит пользователю пусть ветка — своё и одно.
                    // Раньше копирование само показывало «Отчёт скопирован», и на
                    // ветке отказа это затирало честное «не отправлено».
                    val copyToClipboard: () -> Unit = {
                        clipboard.setPrimaryClip(ClipData.newPlainText("Отчёт поддержке", report))
                    }

                    // Собираем пакет: текст отчёта + логи ядра + обезличенный
                    // профиль. Ключи профиля вырезает ConfigAnonymizer — на
                    // устройстве, ДО отправки: серверу нельзя доверять чистку
                    // недоверенного входа. Тот же экземпляр буфера пишет сервис.
                    val collected = ReportCollector.build(
                        reportText = report,
                        logs = graph.logBuffer.snapshot(),
                        profileText = runCatching {
                            File(
                                context.filesDir,
                                "profile.ovpn",
                            ).readText()
                        }.getOrNull(),
                    )
                    // Отправка не блокирует экран: пользователь не должен ждать
                    // сеть. Прежняя дорожка через буфер обмена и бота остаётся
                    // запасным путём при неудаче.
                    //
                    // **Буфер обмена заполняется в КАЖДОЙ ветке, включая успех.**
                    // Экран обещает «скопирует текст в буфер», и обещание должно
                    // выполняться: при `Sent` пользователь может дописать отчёт в
                    // чат, при отказе буфер — единственный способ донести текст,
                    // потому что глубокой ссылкой Telegram файл не приложить.
                    scope.launch {
                        // Модель и состояние туннеля — по §6.2: без них сервер не
                        // отличит сбой на конкретной модели от общего. Экранирование
                        // делаем явно: модель приходит из системы и в JSON не должна
                        // попасть как есть.
                        val meta = buildString {
                            append("""{"version_code":${BuildConfig.VERSION_CODE}""")
                            append(""","model":${jsonString(Build.MODEL)}""")
                            append(""","tunnel_state":${jsonString(status.label())}}""")
                        }
                        when (
                            val result = graph.reportApi.send(
                                report = collected.text,
                                logs = collected.logs.ifEmpty { null },
                                config = collected.config.ifEmpty { null },
                                meta = meta,
                            )
                        ) {
                            is ReportResult.Sent -> {
                                copyToClipboard()
                                Toast.makeText(
                                    context,
                                    "Отчёт отправлен — текст скопирован на случай, если нужно дописать",
                                    Toast.LENGTH_LONG,
                                ).show()
                                // Бота НЕ открываем: отправка состоялась, и уводить
                                // пользователя из приложения больше незачем.
                            }

                            ReportResult.NotAuthorized -> {
                                copyToClipboard()
                                openSupportBot(context)
                                Toast.makeText(
                                    context,
                                    "Сессия истекла — войдите заново; отчёт скопирован, можно вставить в поддержку",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }

                            ReportResult.TooLarge -> {
                                // СНАЧАЛА буфер, потом сообщение. Раньше здесь
                                // говорилось «вставьте вручную», а вставлять было
                                // нечего — буфер оставался пустым.
                                copyToClipboard()
                                openSupportBot(context)
                                Toast.makeText(
                                    context,
                                    "Отчёт слишком большой — скопирован, вставьте в поддержку",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }

                            // Честно: не «отправлено», а как есть. Прежняя
                            // дорожка остаётся запасным путём.
                            is ReportResult.Retry -> {
                                copyToClipboard()
                                openSupportBot(context)
                                Toast.makeText(
                                    context,
                                    "Не отправлено — скопировано, вставьте в поддержку",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        }
                    }
                }

                // Экран «Обходы» открыт: подтянуть каталог РФ-сервисов и текущий
                // список. Загрузка идёт в ViewModel; к туннелю не привязана.
                AppIntent.OpenBypass -> bypassViewModel.start()

                // Явное обновление: список обходов живёт в памяти, и в сеть экран
                // сам не ходит — только по этой команде и после записи.
                AppIntent.BypassReload -> bypassViewModel.reload()

                AppIntent.BypassAllServices -> bypassViewModel.bypassAll()

                is AppIntent.BypassQuery -> bypassViewModel.onQueryChange(intent.query)

                is AppIntent.BypassToggle -> bypassViewModel.toggleExpanded(intent.key)

                is AppIntent.BypassCustomInput -> bypassViewModel.onCustomInputChange(intent.text)

                is AppIntent.BypassCustomName -> bypassViewModel.onCustomNameChange(intent.text)

                AppIntent.BypassAddCustom -> bypassViewModel.addCustom()

                is AppIntent.BypassRemove -> bypassViewModel.remove(intent.route)

                else -> Unit
            }
        },
    )

        // Шит подтверждения смены страны. Поверх AppRoot — см. комментарий у Box.
        // `SheetScaffold` внутри уже кладёт затемнение на весь экран.
        pendingSwitchCountry?.let { countryName ->
            SwitchCountrySheet(
                countryName = countryName,
                dontAskAgain = pendingSwitchDontAsk,
                onDontAskAgainChange = { pendingSwitchDontAsk = it },
                onConfirm = {
                    val target = pendingSwitchId
                    // Галочку сохраняем ДО закрытия шита: переключение — работа в
                    // корутине, а состояние шита сбрасывается синхронно.
                    if (pendingSwitchDontAsk) {
                        dontAskCountrySwitch = true
                        graph.settings.dontAskCountrySwitch = true
                    }
                    pendingSwitchCountry = null
                    pendingSwitchId = null
                    pendingSwitchDontAsk = false
                    switchingChecked = false
                    if (target != null) performSwitch(target)
                },
                onCancel = {
                    pendingSwitchCountry = null
                    pendingSwitchId = null
                    pendingSwitchDontAsk = false
                    switchingChecked = false
                },
            )
        }
    }
}
