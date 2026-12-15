package com.impossi8le.vpnapp.vpnservice

import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.impossi8le.vpnapp.vpnengine.EngineCounters
import com.impossi8le.vpnapp.vpnengine.EngineState
import com.impossi8le.vpnapp.vpnengine.OpenVpn3Session
import com.impossi8le.vpnapp.domain.diagnostics.LogBuffer
import com.impossi8le.vpnapp.domain.tunnel.StallRecovery
import com.impossi8le.vpnapp.domain.tunnel.StallRecoveryPolicy
import com.impossi8le.vpnapp.domain.tunnel.StallRecoveryState
import com.impossi8le.vpnapp.domain.tunnel.TransportAction
import com.impossi8le.vpnapp.domain.tunnel.TransportRecoveryPolicy
import com.impossi8le.vpnapp.domain.tunnel.TransportRecoveryState
import com.impossi8le.vpnapp.domain.tunnel.TunnelCounters
import com.impossi8le.vpnapp.domain.tunnel.TunnelStallDetection
import com.impossi8le.vpnapp.domain.tunnel.parseBypassCidr
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Системное состояние сервиса, передаваемое наружу по широковещанию.
 *
 * Копия `core:tunnel.SystemState`, а не ссылка на него: `:vpnservice` не
 * зависит от `core:tunnel` и не может — это `core:tunnel` оборачивает
 * `:vpnservice` (§4.5). Дублируется ТОЛЬКО enum и строки действий, и они
 * обязаны совпадать с `TunnelStatusReceiver` дословно, иначе экран не увидит
 * сервис. Домен этот тип не видит: наружу уходит имя, а маппинг в
 * `ConnectionStatus` (никогда не зелёный) делает `core:tunnel`.
 */
enum class SystemState { IDLE, CONNECTING, RECOVERING, ESTABLISHED, LOST, FAILED }

/**
 * Текст уведомления по системному состоянию.
 *
 * `null` — «уведомление снять»: в покое держать его не за чем, а висящее
 * «Подключено» после отключения было бы ложью в шторке.
 *
 * Функция чистая и живёт вне сервиса: уведомление нельзя показать в тесте без
 * устройства, а правило «какое состояние — какой текст» проверить можно и нужно.
 */
internal fun notificationTextFor(state: SystemState): String? = when (state) {
    SystemState.IDLE -> null
    SystemState.CONNECTING -> "Подключение…"
    // Не «Подключение…»: связь уже была и пропала. Молчать об этом в шторке
    // значило бы скрыть перебои, которые пользователь и так заметил.
    SystemState.RECOVERING -> "Восстанавливаем соединение…"
    SystemState.ESTABLISHED -> "Подключено"
    SystemState.LOST -> "Соединение потеряно"
    SystemState.FAILED -> "Не удалось подключиться"
}

/**
 * Сервис туннеля.
 *
 * Здесь живёт `VpnService` и мост к ядру OpenVPN 3. Разделение с `core:tunnel`
 * как на iOS: приложение только просит поднять туннель, поднимает его сервис.
 *
 * **Про `foregroundServiceType="specialUse"`.** Тип `dataSync` для VPN
 * запрещён: Android 14 обрывает такие сервисы через шесть часов. VPN должен жить
 * дольше, поэтому в манифесте стоит `specialUse` с пояснением назначения.
 *
 * **Про `setBlocking`.** Он блокирует трафик, только пока жив интерфейс. Смерть
 * сервиса снимает блокировку, и трафик уходит открытым — это НЕ killswitch,
 * вопреки распространённому мнению. Единственная защита, переживающая такая
 * смерть, — Always-on VPN, и включает её пользователь в системных настройках.
 */
class VpnTunnelService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // @Volatile — потому что чтение идёт из onStartCommand (главный поток), а
    // запись — из корутины на Dispatchers.IO. Без него главный поток мог бы не
    // увидеть поднятую сессию, и гонка «отключение пропустило старт» стала бы
    // ещё реальнее.
    @Volatile
    private var session: OpenVpn3Session? = null

    /**
     * Подключение в работе. Отменяется при отключении.
     *
     * Гонка настоящая: отключение может прийти, пока профиль ещё читается с
     * диска или пока ядро дозванивается. Без общей ручки отмены туннель поднялся
     * бы уже после того, как пользователь велел отключиться.
     */
    @Volatile
    private var connectJob: Job? = null

    /**
     * Отмену подключения запоминаем отдельно.
     *
     * Отмена корутины доставляет `CancellationException` только на следующей
     * точке приостановки. Между чтением файла и `start()` их нет, так что
     * `isActive` ещё остаётся true, и одинокая проверка пропустила бы отмену —
     * ядро подняло бы туннель уже после приказа «отключить». Флаг взводится
     * синхронно в момент отмены и не зависит от планировщика.
     */
    @Volatile
    private var connectCancelled = false

    /**
     * Идёт установление туннеля.
     *
     * Отдельный флаг, а не `connectJob?.isActive`: корутина `start()` блокируется
     * на ВСЁ время жизни соединения, поэтому её `isActive` значит «туннель ещё не
     * кончился», а не «идёт подъём». По этому флагу сетевое событие не трогает
     * сессию, пока ядро само устанавливает соединение.
     */
    @Volatile
    private var establishing = false

    /**
     * Номер попытки подключения.
     *
     * Старая корутина `start()` может вернуться уже после того, как поднята
     * новая. Без номера её `finally` снял бы `establishing` у ЧУЖОЙ попытки, а
     * проверка отмены увидела бы `connectCancelled = false` новой и подняла
     * туннель после «Отключить».
     */
    @Volatile
    private var connectGeneration = 0

    /**
     * Счётчик попыток сторожа залипания, переживающий перезапуски.
     *
     * Живёт в сервисе, потому что цикл сторожа пересоздаётся на каждый
     * `Connected`. Локальный счётчик обнулялся бы при каждом reconnect, и предел
     * [StallRecoveryPolicy.MAX_ATTEMPTS] не наступал бы никогда — на практике это
     * давало перезапуски каждые две минуты часами вместо честного отказа.
     */
    private var stallRecovery = StallRecoveryState.Initial

    /** Туннель остановлен: поздние события ядра не должны оживлять уведомление. */
    @Volatile
    private var stopped = false

    /**
     * Сколько исключений обходов РЕАЛЬНО применено.
     *
     * Не число строк в файле обходов: часть строк может быть битой, а на
     * API < 33 `excludeRoute` не существует вовсе. Экран обязан показать именно
     * применённое число, иначе он заявит об обходе, которого нет, — недоказанное
     * утверждение в обход инварианта §6. Сбрасывается в 0 при остановке, как
     * [stopped].
     */
    private var appliedBypassCount = 0

    /**
     * Причина последнего сбоя, словами для экрана.
     *
     * Пишется из колбэка ядра (JNI-поток), читается при отправке состояния —
     * `@Volatile` достаточно: значение целиком заменяется, а не меняется по частям.
     */
    @Volatile
    private var lastFailureReason: String? = null

    /** Последнее опубликованное состояние — чтобы досылать к нему причину. */
    @Volatile
    private var lastState: SystemState = SystemState.IDLE

    /**
     * Схлопывание повторов журнала ядра.
     *
     * Один экземпляр на сервис, а не на сессию: после перезапуска поток строк
     * продолжается, и новый объект начал бы счётчик заново — в отчёте оказалось
     * бы два «повторено N раз» вместо одного.
     */
    private val repeatCollapser = com.impossi8le.vpnapp.domain.diagnostics.LogRepeatCollapser()

    /**
     * Буфер логов ядра — тот же экземпляр, что держит граф приложения.
     *
     * Через extras его не передать: `LogBuffer` не `Parcelable`, а сериализовать
     * его в намерение значило бы сделать две копии буфера — сервис писал бы в
     * одну, а экран читал из другой, и логи просто не появлялись бы в отчёте.
     * Поэтому экземпляр один и живёт в [sharedLogBuffer] на процесс: сервис и
     * приложение разделяют процесс (в манифесте нет `android:process`), и это
     * ровно тот же приём, что у процесса-синглтона. Путь к профилю так передать
     * было нельзя (это данные), а здесь передаётся ссылка на общий объект.
     */
    private val logBuffer: LogBuffer get() = sharedLogBuffer

    private lateinit var connectivity: ConnectivityManager

    /**
     * Наблюдение за залипанием: опрос счётчиков ядра и перезапуск соединения.
     *
     * **Почему в сервисе, а не в UI.** Туннель живёт дольше экрана, а залипание
     * случается именно тогда, когда приложение свёрнуто, — это и есть сценарий
     * «подключено, а ничего не открывается».
     *
     * **Почему это не даёт права на «защищено».** Перезапуск — про ТУННЕЛЬ, а не
     * про защиту. Он не доказывает, что трафик идёт: доказательство даёт только
     * замер (§6). Здесь перезапускаем и ничего не обещаем.
     */
    private var stallWatcher: Job? = null

    /** Профиль и обходы последнего запуска — нужны, чтобы переподнять соединение. */
    private var lastProfilePath: String? = null
    private var lastBypassPath: String? = null

    /**
     * Следит за сетью и сообщает слушателю о её смене.
     *
     * Инвариант §6 требует сбрасывать зелёное при смене сети, и этого нельзя
     * выразить через состояние туннеля: `StateFlow` схлопывает одинаковые
     * значения, поэтому «тот же статус, другая сеть» через него не проходит.
     * Отсюда отдельное событие. Снимается в [onDestroy] обязательно — иначе
     * система держит ссылку на сервис после его смерти, и это утечка.
     */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) = notifyNetworkChanged()

        override fun onAvailable(network: Network) = notifyNetworkChanged()
    }

    /**
     * Физические сети под туннелем — отдельно от сети по умолчанию.
     *
     * Пока VPN поднят, сеть по умолчанию — наша же, поэтому
     * `registerDefaultNetworkCallback` о переезде Wi-Fi → LTE может не сообщить
     * вовсе. Здесь слушается запрос с `INTERNET` без VPN: его колбэки приходят
     * на каждую физическую сеть, и по ним видно, что транспорту пора
     * переподключиться.
     *
     * Множество и счётчик трогаются только в колбэках на главном Looper; счётчик
     * читают IO-корутины, поэтому он `@Volatile`.
     */
    private val physicalNetworks = mutableSetOf<Network>()

    @Volatile
    private var physicalNetworkCount = 0

    /** Состояние правила [TransportRecoveryPolicy]; меняется под [transportLock]. */
    private var transportRecovery = TransportRecoveryState.Initial

    private val transportLock = Any()

    /** Отложенная пауза «сети нет»: отменяется, когда сеть возвращается. */
    private var networkPauseJob: Job? = null

    /**
     * Когда в последний раз видели жалобу ядра на мёртвый сокет.
     *
     * Сигнал приходит из JNI-потока, то есть с ТОГО ЖЕ потока, где выполняется
     * `connect()`. Звать `reconnect()` оттуда нельзя: ядро принимает команды
     * только «из чужого потока», и вызов молча ничего не сделал бы. Поэтому
     * сначала дешёвая защёлка (чтобы тысячи строк не породили тысячи корутин),
     * а сама команда уходит в IO-корутину.
     */
    private val deadSocketSignal = AtomicLong(0L)

    /**
     * Сколько раз ядро не смогло защитить транспортный сокет в текущей сессии.
     *
     * `VpnService.protect()` — локальный отказ, а не проблема сервера. Ядро в
     * ответ на него перезапускает транспорт каждые две секунды; в отчёте 22.11
     * таких кругов было 268 подряд. Бесконечный цикл жжёт батарею и ничего не
     * лечит, поэтому после [MAX_SOCKET_PROTECT_FAILURES] сервис честно
     * останавливается и оставляет причину на экране.
     */
    private val socketProtectFailures = AtomicInteger(0)

    private val transportNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (isVpn(network)) return
            // Тот же network может прийти повторно: его onAvailable не должен
            // каждый раз считаться новой сменой сети и слать reconnect.
            if (!physicalNetworks.add(network)) return
            physicalNetworkCount = physicalNetworks.size
            logBuffer.add("Сеть доступна: ${networkLabel(network)}; физических — $physicalNetworkCount")
            onTransportNetworkAvailable()
        }

        override fun onLost(network: Network) {
            if (!physicalNetworks.remove(network)) return
            physicalNetworkCount = physicalNetworks.size
            logBuffer.add("Сеть пропала: ${networkLabel(network)}; физических — $physicalNetworkCount")
            if (physicalNetworkCount == 0) onTransportNetworkLost() else onTransportNetworkMoved()
        }
    }

    /**
     * VPN-сеть не физическая и не должна считаться сменой пути транспорта.
     *
     * Если система не отдала capabilities, тоже считаем сеть неподходящей:
     * принять VPN за физическую опаснее, чем пропустить одно событие (ядро
     * всё равно подскажет о мёртвом сокете).
     */
    private fun isVpn(network: Network): Boolean {
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return true
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    /** Короткое описание сети для журнала: транспорт и интернет-способность. */
    private fun networkLabel(network: Network): String {
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return "capabilities=null"
        val transports = buildList {
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cell")
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("eth")
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("bt")
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
        }.joinToString("+").ifEmpty { "other" }
        val internet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val notVpn = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        return "$transports/internet=$internet/notVpn=$notVpn"
    }

    /**
     * Физическая сеть появилась (в том числе после полного отсутствия).
     *
     * Если сессия была приостановлена, её нужно РАЗБУДИТЬ: `resume()` сам
     * пересоздаст транспорт. Иначе просим `reconnect`, который сохраняет TUN.
     */
    private fun onTransportNetworkAvailable() {
        networkPauseJob?.cancel()
        networkPauseJob = null

        val active = session ?: return
        if (lastState != SystemState.ESTABLISHED &&
            lastState != SystemState.LOST &&
            lastState != SystemState.RECOVERING
        ) return

        val outcome = synchronized(transportLock) {
            TransportRecoveryPolicy
                .onNetworkAvailable(transportRecovery, SystemClock.elapsedRealtime())
                .also { transportRecovery = it.state }
        }
        applyTransport(outcome.action, active, "сеть появилась")
    }

    /** Одна физическая сеть уступила другой: транспорт точно надо пересоздать. */
    private fun onTransportNetworkMoved() {
        networkPauseJob?.cancel()
        networkPauseJob = null

        val active = session ?: return
        if (lastState != SystemState.ESTABLISHED &&
            lastState != SystemState.LOST &&
            lastState != SystemState.RECOVERING
        ) return

        val outcome = synchronized(transportLock) {
            TransportRecoveryPolicy
                .onNetworkMoved(transportRecovery, SystemClock.elapsedRealtime())
                .also { transportRecovery = it.state }
        }
        applyTransport(outcome.action, active, "сеть сменилась")
    }

    /**
     * Физических сетей не осталось.
     *
     * Сразу не рвём: короткий переезд — норма, а `pause()` стоит одного
     * `resume()`. Ждём [TransportRecoveryPolicy.PAUSE_AFTER_NETWORK_LOST_MILLIS];
     * если сеть вернётся, отложенная задача отменяется.
     */
    private fun onTransportNetworkLost() {
        val active = session ?: return
        // Во время подъёма сети может не быть по определению: пауза здесь
        // помешала бы ядру самому сообщить об ошибке.
        if (lastState != SystemState.ESTABLISHED &&
            lastState != SystemState.LOST &&
            lastState != SystemState.RECOVERING
        ) return
        synchronized(transportLock) {
            transportRecovery = TransportRecoveryPolicy
                .onNetworkLost(transportRecovery, SystemClock.elapsedRealtime())
                .state
        }

        networkPauseJob?.cancel()
        networkPauseJob = scope.launch {
            delay(TransportRecoveryPolicy.PAUSE_AFTER_NETWORK_LOST_MILLIS)
            if (physicalNetworkCount > 0 || session !== active || stopped) return@launch

            val outcome = synchronized(transportLock) {
                TransportRecoveryPolicy
                    .onTick(transportRecovery, SystemClock.elapsedRealtime(), hasNetwork = false)
                    .also { transportRecovery = it.state }
            }
            applyTransport(outcome.action, active, "сеть пропала")
        }
    }

    /**
     * Ядро пишет в сокет сети, которой уже нет.
     *
     * Запасной путь к тому же `reconnect`: колбэк ConnectivityManager обычно
     * приходит раньше, но при активном VPN сеть по умолчанию — наша же, и
     * событие «сменилась сеть» может не сработать (issue #66). Дебаунс живёт в
     * [TransportRecoveryPolicy], поэтому сотни одинаковых строк не превращаются
     * в сотни переподключений.
     */
    private fun onEngineWroteToDeadSocket() {
        if (physicalNetworkCount == 0) return
        val active = session ?: return
        if (lastState != SystemState.ESTABLISHED &&
            lastState != SystemState.LOST &&
            lastState != SystemState.RECOVERING
        ) return

        val outcome = synchronized(transportLock) {
            TransportRecoveryPolicy
                .onDeadSocket(transportRecovery, SystemClock.elapsedRealtime())
                .also { transportRecovery = it.state }
        }
        applyTransport(outcome.action, active, "ядро пишет в мёртвый сокет")
    }

    /**
     * Выполнить решение правила.
     *
     * Проверка `session !== active` обязательна: пока правило считало, сервис
     * мог остановиться или поднять новую сессию, и трогать чужую нельзя.
     */
    private fun applyTransport(action: TransportAction, active: OpenVpn3Session, reason: String) {
        if (stopped || session !== active) return
        if (action != TransportAction.None &&
            lastState != SystemState.ESTABLISHED &&
            lastState != SystemState.LOST &&
            lastState != SystemState.RECOVERING
        ) return

        when (action) {
            TransportAction.None -> Unit

            TransportAction.Reconnect -> {
                // Подъём уже идёт: `reconnect` сбросил бы рукопожатие, которое
                // и так использует новую сеть.
                if (lastState != SystemState.ESTABLISHED &&
                    lastState != SystemState.LOST &&
                    lastState != SystemState.RECOVERING
                ) return

                // Счётчики во время переподключения обнуляются, и старый
                // сторож принял бы это за залипание и перезапустил бы туннель.
                stopStallWatcher()
                logBuffer.add("Смена сети ($reason): переподключаем транспорт без разбора TUN")
                if (lastState != SystemState.RECOVERING) notifyState(SystemState.RECOVERING)
                if (!active.reconnect(RECONNECT_AFTER_SECONDS)) {
                    logBuffer.add("Ядро не приняло reconnect — туннель оставлен сторожу")
                }
            }

            TransportAction.Resume -> {
                stopStallWatcher()
                logBuffer.add("Сеть вернулась: возобновляем приостановленную сессию")
                if (active.resume() && lastState != SystemState.RECOVERING) {
                    notifyState(SystemState.RECOVERING)
                }
            }

            TransportAction.Pause -> {
                // Пока сессия на паузе, счётчиков нет — сторож только зря
                // перезапустил бы туннель, которого сейчас нет.
                stopStallWatcher()
                if (active.pause("нет сети")) {
                    logBuffer.add("Сети нет: сессия приостановлена, TUN сохранён")
                    if (lastState != SystemState.RECOVERING) notifyState(SystemState.RECOVERING)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // `getSystemService(Class)` в Kotlin nullable: отсутствие сервиса —
        // аварийная ситуация, и лучше упасть на старте, чем уронить onDestroy
        // поздним обращением к неназначенному полю.
        connectivity = getSystemService(ConnectivityManager::class.java)
            ?: error("ConnectivityManager недоступен")
        // registerDefaultNetworkCallback доступен с API 24, наш minSdk 26 — можно.
        connectivity.registerDefaultNetworkCallback(networkCallback)

        // Отдельный запрос на физические сети: пока туннель поднят, сеть по
        // умолчанию — наша, и переезд Wi-Fi → LTE по ней не виден (см. поле
        // [physicalNetworks]). Ошибку регистрации не превращаем в падение:
        // без неё остаются колбэк по умолчанию и запасной путь из журнала ядра.
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                // Без NOT_VPN запрос совпадает и с нашей VPN-сетью. Тогда её
                // onAvailable/onLost раздувают physicalNetworks и вызывают
                // повторный reconnect сразу после каждого CONNECTED (отчёт 15.12).
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            connectivity.registerNetworkCallback(
                request,
                transportNetworkCallback,
                Handler(Looper.getMainLooper()),
            )
        }.onFailure {
            logBuffer.add("Не удалось следить за физическими сетями: ${it.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                // Читаем ПУТЬ, а не текст: содержимое профиля с приватным ключом
                // в extras намерения было бы видно системе. Чтение — на IO.
                val path = intent.getStringExtra(EXTRA_PROFILE)
                if (path.isNullOrBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startTunnel(path, intent.getStringExtra(EXTRA_BYPASS_FILE))
            }

            ACTION_DISCONNECT -> stopTunnel()
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(
        profilePath: String,
        bypassFilePath: String?,
        /**
         * Подъём после нашего же перезапуска (залипание, смена сети).
         *
         * Счётчик попыток сторожа при этом не сбрасывается: иначе предел
         * [StallRecoveryPolicy.MAX_ATTEMPTS] не наступал бы никогда — каждый
         * reconnect начинал бы с нуля и перезапуски шли бы бесконечно.
         */
        restart: Boolean = false,
    ) {
        // Идемпотентно: повторный CONNECT не должен поднимать второй туннель.
        // Проверяем и сессию, и незавершённое подключение: во время чтения файла
        // сессия ещё null, и без второй проверки второй CONNECT стартовал бы
        // параллельно.
        if (session != null || connectJob?.isActive == true) return

        stopped = false
        // Подъём идёт: смена сети в эти секунды — часть установления туннеля,
        // а не повод пересоздавать транспорт (см. `applyTransport`).
        establishing = true
        val generation = ++connectGeneration
        connectCancelled = false
        socketProtectFailures.set(0)
        // Свежее пользовательское подключение начинает счёт попыток заново;
        // наш собственный перезапуск — продолжает прежний (см. `restart`).
        if (!restart) {
            stallRecovery = StallRecoveryState.Initial
            synchronized(transportLock) {
                transportRecovery = TransportRecoveryState.Initial
            }
        }
        // Новая попытка начинается с чистого листа: прошлая причина не должна
        // висеть над свежим подключением.
        lastFailureReason = null

        // Запоминаем для перезапуска при залипании: поднимать соединение с
        // другими настройками, чем были, нельзя.
        lastProfilePath = profilePath
        lastBypassPath = bypassFilePath

        // startForeground ОБЯЗАТЕЛЕН и вызывается ПЕРВЫМ делом.
        //
        // Контроллер стартует сервис через startForegroundService(), а такой
        // запуск требует, чтобы сервис в течение нескольких секунд вызвал
        // startForeground() с уведомлением. Иначе система убивает его, и на
        // Android 8+ это выглядит как падение приложения сразу после нажатия
        // «Подключить» — без внятной причины в логах.
        //
        // Отдельно: тип сервиса в манифесте — `specialUse`, а не `dataSync`.
        // `dataSync` для VPN запрещён: Android 14 обрывает такие сервисы через
        // шесть часов, а туннель должен жить дольше.
        startForeground(
            NOTIFICATION_ID,
            buildNotification(notificationTextFor(SystemState.CONNECTING) ?: "Подключение…"),
        )

        notifyState(SystemState.CONNECTING)
        connectJob = scope.launch {
            // Файл читается здесь, на IO, и уже ПОСЛЕ старта: `start()` ядра
            // блокирующий, поэтому и чтение, и запуск живут в одной корутине.
            // Отказ честный — сервис сообщает FAILED, а не делает вид, что
            // туннель поднимается.
            val profileText = runCatching { File(profilePath).readText() }.getOrNull()
            // Пока читали файл, могла начаться новая попытка: старая не имеет
            // права ни сообщать FAILED, ни гасить флаг чужого подъёма.
            if (connectGeneration != generation) return@launch
            if (profileText.isNullOrBlank()) {
                establishing = false
                notifyState(SystemState.FAILED)
                // Обнуляем ручку подключения, чтобы последовавший onDestroy не
                // перекрыл FAILED'ом-наоборот: stopTunnel иначе счёл бы работу
                // активной и прислал IDLE поверх честного отказа.
                connectJob = null
                stopSelf()
                return@launch
            }

            val builder = Builder()
                .setSession(SESSION_NAME)
                // Блокировка на время жизни интерфейса. Не killswitch: см. doc-класс.
                .setBlocking(true)
                .setMtu(DEFAULT_MTU)

            val tun = VpnServiceTunBuilder(this@VpnTunnelService, builder)

            // Обходы применяются ДО establish(): маршрут добавляется к уже
            // существующему списку исключений интерфейса. Число применённых
            // исключений запоминаем: экран обязан показать именно его, а не
            // количество строк в файле (см. [appliedBypassCount]).
            appliedBypassCount = applyBypassRoutes(tun, bypassFilePath)

            val newSession = OpenVpn3Session(tun)
            // Состояние ядра переводим в SystemState и отдаём слушателю: домен
            // получит его через toConnectionStatus(), который зелёного не вернёт.
            // Сессию передаём явно: по ней [onEngineState] отличит упавший туннель
            // от уже перезапущенного.
            newSession.onState = { state -> onEngineState(newSession, state) }

            // Логи ядра идут в буфер ВСЕГДА, включая релиз: иначе в релизной
            // сборке собирать нечего, и причина сбоя на чужом телефоне остаётся
            // невидимой. В logcat — только в отладке: строки содержат адреса
            // серверов и имена профилей. Приватного ключа там не будет: `verb`
            // понижен до 1, а PEM печатаются начиная с 3, и вторая линия —
            // LogScrubber на входе буфера.
            newSession.onLog = { line ->
                // Повторы схлопываем ПЕРЕД записью: при потере сети ядро сыплет
                // одной строкой сотни раз, и она вытесняет из буфера рукопожатие,
                // смену узлов и причину обрыва (issue #66).
                repeatCollapser.accept(line)?.let(logBuffer::add)
                // Причина сбоя — для экрана, а не только для отчёта. Ядро уже
                // знает, что случилось; раньше это знание оставалось в логе, и
                // человек видел «Не подключено» без объяснения (issue #64).
                com.impossi8le.vpnapp.domain.diagnostics.describeEngineFailure(line)?.let { reason ->
                    if (reason != lastFailureReason) {
                        lastFailureReason = reason
                        // Ядро часто сообщает причину ПОСЛЕ события обрыва, когда
                        // состояние уже отправлено. Без повторной публикации
                        // экран причину не увидит вовсе.
                        if (lastState != SystemState.ESTABLISHED) notifyState(lastState)
                    }
                }
                // Ядро не смогло защитить сокет. Это локальный отказ (нет
                // согласия/интерфейса), и ядро будет повторять его каждые 2 с.
                // После разумного предела прекращаем цикл и говорим причину.
                if (line.contains("socket_protect error", ignoreCase = true) &&
                    session === newSession
                ) {
                    val failures = socketProtectFailures.incrementAndGet()
                    if (failures == MAX_SOCKET_PROTECT_FAILURES) {
                        logBuffer.add(
                            "Прекращаем попытки: система не даёт защитить сокет " +
                                "($failures отказов подряд)",
                        )
                        scope.launch { stopTunnel() }
                    }
                }
                // Ядро пишет в мёртвый сокет — запасной сигнал к переподключению.
                // Колбэк ConnectivityManager обычно приходит раньше, но при
                // активном VPN сеть по умолчанию наша, и переезд может не дать
                // события (issue #66). Частоту ограничивает TransportRecoveryPolicy.
                if (line.contains("Network is unreachable", ignoreCase = true)) {
                    val now = SystemClock.elapsedRealtime()
                    val previous = deadSocketSignal.get()
                    if (now - previous >= TransportRecoveryPolicy.RECONNECT_DEBOUNCE_MILLIS &&
                        deadSocketSignal.compareAndSet(previous, now)
                    ) {
                        // Команду ядру даём из IO-корутины, а не из JNI-потока:
                        // см. комментарий у [deadSocketSignal].
                        scope.launch { onEngineWroteToDeadSocket() }
                    }
                }
                if (BuildConfig.DEBUG) android.util.Log.d(TAG, line)
            }

            // Перепроверяем отмену ПЕРЕД подъёмом: отмена могла прийти между
            // чтением и этой строкой, где нет точек приостановки.
            if (connectCancelled || connectGeneration != generation) {
                if (connectGeneration == generation) establishing = false
                return@launch
            }
            session = newSession
            // Флаг снимаем по исходу от ядра ИЛИ по возврату вызова: `start()`
            // блокирующий и возвращается только вместе с концом соединения,
            // поэтому «вернулось» уже не значит «ещё поднимаемся».
            try {
                newSession.start(profileText)
            } finally {
                // Только своя попытка: иначе запоздавший `connect()` снял бы
                // `establishing` у той, что уже поднимается.
                if (connectGeneration == generation) establishing = false
            }
        }
    }

    private fun stopTunnel() {
        // Наблюдение за залипанием не должно пережить туннель: опрашивать
        // счётчики нечего, а отложенный перезапуск поднял бы соединение после
        // того, как пользователь его отключил.
        stopStallWatcher()
        networkPauseJob?.cancel()
        networkPauseJob = null

        // Запоминаем ДО обнуления: иначе проверка «было что останавливать»
        // всегда ложна.
        val wasActive = session != null || connectJob?.isActive == true
        // Гасим уведомление от поздних событий ядра: `session.stop()` ниже может
        // синхронно вернуть Disconnected, и без этого флага в шторке осталась бы
        // карточка уже остановленного туннеля.
        stopped = true
        establishing = false
        // Старая корутина, вернувшись из `connect()`, больше не «своя»: её
        // `finally` не должен трогать флаги следующей попытки.
        connectGeneration++
        // Обходов после остановки нет: счётчик обязан обнулиться вместе со
        // всем остальным, иначе экран при следующем подключении подхватил бы
        // число от прошлого туннеля и заявил об обходе, которого нет.
        appliedBypassCount = 0
        // Отменяем незавершённое подключение, иначе оно поднимет туннель уже
        // после отключения. Синхронный флаг взводим ДО cancel(): он виден
        // корутине даже там, где точек приостановки нет.
        connectCancelled = true
        connectJob?.cancel()
        connectJob = null
        session?.stop()
        session = null
        // Хвост про последнюю серию повторов: без него «… повторено N раз» за
        // последнюю строку теряется, и отчёт обрывается на полуслове.
        repeatCollapser.flush()?.let(logBuffer::add)
        // IDLE сообщаем только если было что останавливать: иначе onDestroy
        // после честного FAILED прислал бы IDLE и стёр бы причину отказа.
        if (wasActive) notifyState(SystemState.IDLE)
        // Снимаем карточку сами: сервис живёт до остановки системы, а `stopForeground`
        // здесь не вызывался — уведомление висело бы, обещая связь, которой нет.
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /**
     * Исключить из туннеля подсети обхода.
     *
     * Файла нет или строки битые — просто меньше исключений: подключение и
     * защита от этого не страдают. Неудача исключения (API < 33) сообщается
     * экрану отдельно — здесь только факт.
     *
     * Возвращает число исключений, которые `excludeRoute` принял (`true`).
     * Строка может не разобраться ([parseBypassCidr] вернёт `null` на мусоре и
     * на чрезмерно широких подсетях), а сам `excludeRoute` — отказать (API < 33
     * или отказ системы), и тогда исключения нет. Экран, показавший число строк
     * файла, заявил бы об обходе, которого на устройстве нет: это недоказанное
     * утверждение, запрещённое §6. Поэтому считаем именно состоявшиеся вызовы.
     */
    private fun applyBypassRoutes(tun: VpnServiceTunBuilder, path: String?): Int {
        if (path == null) return 0
        val lines = runCatching { File(path).readLines() }.getOrDefault(emptyList())
        var applied = 0
        for (line in lines) {
            val route = parseBypassCidr(line.trim()) ?: continue
            if (tun.excludeRoute(route.network, route.prefixLength, ipv6 = false)) applied++
        }
        return applied
    }

    /**
     * Перевод состояния ядра в системное.
     *
     * `Connected` даёт ESTABLISHED, а не зелёное: поднятый интерфейс не
     * доказывает, что трафик идёт через него, и решать это будет `ProtectionGate`.
     * `Disconnected` — это LOST: связь с сервером потеряна, прежний замер больше
     * не описывает действительность. `Reconnecting` — RECOVERING: ядро уже
     * работает над возвратом, и «отключено» здесь было бы ложью.
     */
    private fun onEngineState(source: OpenVpn3Session, state: EngineState) {
        // После остановки события ядра — эхо, а не новость. `connect()` к тому же
        // возвращается ошибкой уже ПОСЛЕ отключения; без этого экран после
        // «Отключить» перекрашивался в «не удалось подключиться», и кнопка
        // выглядела неработающей.
        if (stopped) return
        // Подъём заканчивает не любое событие: некритичный сбой ядро переживает
        // само, и снимать `establishing` из-за него значило бы разрешить
        // сетевому колбэку дёргать сессию посреди рукопожатия.
        if (state != EngineState.Connecting &&
            !(state is EngineState.Failed && !state.fatal)
        ) {
            establishing = false
        }
        when (state) {
            // Во время нашего переподключения не сбрасываем экран в
            // «Подключение…»: человек уже видел «Подключено», и ему важно
            // понимать, что это восстановление после перебоя, а не первый вход.
            EngineState.Connecting -> notifyState(
                if (lastState == SystemState.RECOVERING) {
                    SystemState.RECOVERING
                } else {
                    SystemState.CONNECTING
                },
            )
            EngineState.Connected -> {
                // Транспорт снова живой: снимаем паузу и ожидание сети, иначе
                // следующая смена сети не переподключит сессию (issue #58).
                synchronized(transportLock) {
                    // Не только снять паузу, но и заново открыть окно debounce:
                    // сетевые колбэки в ответ на этот самый CONNECTED не должны
                    // немедленно просить ещё один reconnect (бесконечный цикл).
                    transportRecovery = TransportRecoveryPolicy.onConnected(
                        transportRecovery,
                        SystemClock.elapsedRealtime(),
                    )
                }
                notifyState(SystemState.ESTABLISHED)
                // Наблюдение стартует только на установленном соединении: до
                // него счётчиков ещё нет, а после него залипание как раз и
                // случается — когда приложение свёрнуто и никто не смотрит.
                startStallWatcher()
            }
            // `Reconnecting` — не «соединения нет»: ядро уже пересоздаёт
            // транспорт, обычно по нашей же команде. RECOVERING честно говорит
            // и о перебое, и о том, что работа идёт.
            EngineState.Reconnecting -> notifyState(SystemState.RECOVERING)
            EngineState.Disconnected -> {
                stopStallWatcher()
                notifyState(SystemState.LOST)
            }
            is EngineState.Failed -> {
                if (state.fatal) {
                    stopStallWatcher()
                    notifyState(SystemState.FAILED)
                } else {
                    // Ядро жалуется на один `remote`, но продолжает обход и
                    // может подняться со следующего. Показывать «не удалось»
                    // здесь — та самая преждевременная капитуляция: человек
                    // видит отказ, хотя через пару секунд туннель поднимется.
                    logBuffer.add(
                        "Ядро сообщило о сбое, но продолжает: ${state.reason}",
                    )
                    notifyState(
                        if (lastState == SystemState.ESTABLISHED ||
                            lastState == SystemState.RECOVERING ||
                            lastState == SystemState.LOST
                        ) {
                            SystemState.RECOVERING
                        } else {
                            SystemState.CONNECTING
                        },
                    )
                }
            }
            EngineState.Idle -> {
                stopStallWatcher()
                notifyState(SystemState.IDLE)
            }
        }

        // Сессия завершилась без нового CONNECT: обнуляем ссылку, иначе мёртвая
        // сессия в поле навсегда заблокирует переподключение — проверка
        // `session != null` в [startTunnel] будет истинной вечно.
        // Сверяем ИМЕННО эту сессию: если пользователь уже начал новый CONNECT,
        // в поле лежит другая, и трогать её нельзя.
        if ((state is EngineState.Failed && state.fatal) ||
            state == EngineState.Disconnected ||
            state == EngineState.Idle
        ) {
            if (session === source) session = null
        }
    }

    /**
     * Запустить наблюдение за залипанием.
     *
     * Правило живёт в [TunnelStallDetection] и [StallRecoveryPolicy] и проверено
     * на JVM; здесь только опрос и действие. Иначе логику «когда перезапускать»
     * нельзя было бы проверить иначе как на телефоне с настоящим залипанием.
     */
    private fun startStallWatcher() {
        stopStallWatcher()
        stallWatcher = scope.launch {
            // Счётчик живёт в сервисе: цикл пересоздаётся на каждый `Connected`,
            // и локальная копия обнулялась бы ровно там, где пора сдаваться.
            var recovery = stallRecovery
            // Снимок вместе с моментом съёмки: время нужно самому детектору, а
            // `EngineCounters` его не несёт — это счётчики ядра, а не наш замер.
            var previous: Pair<EngineCounters, Long>? = null
            var lastRestartAt = 0L

            while (isActive) {
                delay(StallRecoveryPolicy.POLL_INTERVAL_MILLIS)
                val active = session ?: continue
                val now = System.currentTimeMillis()
                val counters = active.counters(now)
                if (counters == null) {
                    previous = null
                    continue
                }

                val before = previous
                previous = counters to now
                if (before == null) continue

                // Свежий туннель сравнивать не с чем: после перезапуска счётчики
                // начинаются заново, и рост «с нуля» выглядел бы как трафик.
                if (lastRestartAt > before.second) continue

                val health = TunnelStallDetection.evaluate(
                    before = before.first.toDomain(before.second),
                    after = counters.toDomain(now),
                    stallAfterMillis = StallRecoveryPolicy.STALL_AFTER_MILLIS,
                )
                val outcome = StallRecoveryPolicy.decide(health, recovery, now)
                recovery = outcome.state
                // Переживает пересоздание цикла на следующем `Connected`.
                stallRecovery = recovery

                when (outcome.decision) {
                    StallRecovery.Restart -> {
                        // Перезапускаем ЗДЕСЬ, а не через UI: пользователь видит
                        // проблему только когда ничего не открывается, и ждать
                        // его действия значит оставить его с мёртвым туннелем.
                        lastRestartAt = now
                        previous = null
                        restartTunnel()
                    }

                    is StallRecovery.Exhausted -> {
                        // Сдаёмся и говорим правду: соединение не оживает само.
                        // Молчать нельзя — пользователь решит, что всё хорошо.
                        val attempts = (outcome.decision as StallRecovery.Exhausted).attempts
                        logBuffer.add("Туннель не отвечает после $attempts перезапусков")
                        // И на экране тоже: без этого состояния экран застыл бы
                        // на «Восстанавливаем соединение», то есть обещал бы
                        // возвращение, которого уже не будет.
                        notifyState(SystemState.FAILED)
                        return@launch
                    }

                    StallRecovery.Wait -> Unit
                }
            }
        }
    }

    /** Остановить наблюдение за залипанием, если оно идёт. */
    private fun stopStallWatcher() {
        stallWatcher?.cancel()
        stallWatcher = null
    }

    /**
     * Перезапустить соединение на том же профиле.
     *
     * Профиль и обходы берутся из последнего запуска: перезапуск не должен
     * поднимать соединение с другими настройками, чем были.
     */
    private fun restartTunnel() {
        val profile = lastProfilePath ?: return
        scope.launch {
            // Хвост прошлой попытки должен закончиться ДО новой: иначе его
            // `finally` снял бы `establishing` у свежего подъёма, а старый
            // `connect()` мог бы вернуться уже после старта нового.
            val previous = connectJob
            stopTunnel()
            val afterStop = connectGeneration
            withTimeoutOrNull(RESTART_JOIN_TIMEOUT_MILLIS) { previous?.join() }
            // Пока ждали, пользователь мог нажать «Отключить»: `stopTunnel`
            // тогда снова сменил поколение, и поднимать туннель нельзя.
            if (stopped || connectGeneration != afterStop) return@launch
            // Не `Connect`: `stopTunnel` увёл состояние в IDLE, и без этой строки
            // экран показал бы «Не подключено» — пользователь увидел бы, что
            // соединение пропало, и не узнал, что оно возвращается. `Recovering`
            // говорит и о перебое, и о том, что работа идёт.
            notifyState(SystemState.RECOVERING)
            delay(RESTART_PAUSE_MILLIS)
            if (stopped || connectGeneration != afterStop) return@launch
            startTunnel(profile, lastBypassPath, restart = true)
        }
    }

    private fun EngineCounters.toDomain(nowMillis: Long) =
        TunnelCounters(
            bytesOut = bytesOut,
            bytesIn = bytesIn,
            lastPacketReceivedAtMillis = lastPacketReceivedAtMillis,
            errorsOut = errorsOut,
            takenAtMillis = nowMillis,
        )

    private fun notifyState(state: SystemState) {
        // Запоминаем, что объявлено: причина сбоя приходит из лога отдельно и
        // должна досылаться именно с тем состоянием, которое сейчас на экране.
        lastState = state
        // Общий источник правды: его читает и экран (через широковещание ниже),
        // и плитка «Быстрых настроек» (напрямую — она не может спросить состояние
        // у сервиса, а шторку открывают в произвольный момент, когда вещание уже
        // улетело). Пишем ДО broadcast и ИМЕННО туда же, откуда читает плитка:
        // так экран и плитка видят одно состояние, а не два похожих.
        TunnelStateSnapshot.publish(state.name)

        sendBroadcast(
            Intent(ACTION_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_STATE, state.name)
                // Число РЕАЛЬНО применённых обходов едет вместе с состоянием:
                // экран показывает его вместо количества строк в файле, чтобы не
                // заявить об обходе, которого на устройстве нет (§6).
                .putExtra(EXTRA_BYPASS_APPLIED, appliedBypassCount)
                // Причина последнего сбоя: экран покажет её, только когда
                // туннеля нет. Для «подключено» она не нужна и не читается.
                .putExtra(EXTRA_REASON, lastFailureReason),
        )
        if (!stopped) updateNotification(state)
    }

    /**
     * Привести уведомление в соответствие с состоянием.
     *
     * `startForeground` вызывается один раз при старте, и без этого обновления
     * в шторке навсегда остался бы стартовый текст. В покое уведомление не
     * снимаем через `cancel` — его снимает `stopTunnel` своим
     * `stopForeground(STOP_FOREGROUND_REMOVE)`; здесь достаточно не
     * перерисовывать его текстом «подключено».
     */
    private fun updateNotification(state: SystemState) {
        val text = notificationTextFor(state) ?: return
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun notifyNetworkChanged() {
        sendBroadcast(Intent(ACTION_NETWORK_CHANGED).setPackage(packageName))
    }

    override fun onRevoke() {
        // Система отозвала разрешение VPN: останавливаемся немедленно и честно.
        // Здесь нельзя пытаться «дожать» блокировку — интерфейса уже не будет.
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        // Снимаем callback до остановки туннеля: после смерти сервиса система не
        // должна дёргать его методы.
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        runCatching { connectivity.unregisterNetworkCallback(transportNetworkCallback) }
        stopTunnel()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Уведомление foreground-сервиса.
     *
     * Без него система убивает сервис, поднятый через `startForegroundService`.
     * Канал создаётся здесь же, а не в приложении: сервис должен уметь показать
     * уведомление, даже если приложение уже выгружено, — а VPN живёт именно так.
     *
     * Текст намеренно без адреса сервера и имени профиля: уведомление видно на
     * экране блокировки, и в нём не должно быть того, что пользователь не готов
     * показывать.
     */
    private fun buildNotification(text: String): android.app.Notification {
        val channelId = NOTIFICATION_CHANNEL_ID
        val manager = getSystemService(NotificationManager::class.java)
        if (manager?.getNotificationChannel(channelId) == null) {
            manager?.createNotificationChannel(
                android.app.NotificationChannel(
                    channelId,
                    "Состояние VPN",
                    // IMPORTANCE_LOW: состояние туннеля — это не событие, ради
                    // которого стоит звонить и вибрировать.
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }

        return android.app.Notification.Builder(this, channelId)
            .setContentTitle("VPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .build()
    }

    /** Дескриптор интерфейса, созданный мостом. Закрывается при остановке. */
    internal var tunDescriptor: ParcelFileDescriptor? = null

    companion object {
        const val ACTION_CONNECT = "com.impossi8le.vpnapp.vpnservice.CONNECT"
        const val ACTION_DISCONNECT = "com.impossi8le.vpnapp.vpnservice.DISCONNECT"

        /**
         * Единственный на процесс буфер логов ядра.
         *
         * Отдаётся наружу аксессором, а не гоняется в extras: сервис и экран
         * обязаны писать и читать ОДИН объект (иначе логи не дойдут до отчёта).
         * Грузится лениво при первом обращении — и из сервиса при подключении, и
         * из графа на экране, и оба получат тот же экземпляр.
         */
        val sharedLogBuffer: LogBuffer by lazy { LogBuffer() }

        /**
         * Путь к файлу `.ovpn`, а не его текст.
         *
         * Раньше сюда клали содержимое профиля, и приватный ключ уезжал в extras
         * намерения — то есть в поле, видимое системе. Extras не место для
         * секретов, поэтому передаётся путь, а читает файл уже сервис.
         */
        const val EXTRA_PROFILE = "profile"

        /** Путь к файлу со списком обходов (по строке `network/prefix`). */
        const val EXTRA_BYPASS_FILE = "bypass_file"

        // Контракт широковещательных сообщений.
        //
        // ВАЖНО: приёмник живёт в `:core:tunnel` (TunnelStatusReceiver), а
        // этот модуль от него не зависит и зависеть не может — `core:tunnel`
        // сам оборачивает `:vpnservice` (§4.5). Поэтому строки продублированы
        // ЗДЕСЬ, а не взяты из приёмника, и обязаны совпадать с его
        // константами дословно. Разъедется — экран перестанет видеть сервис.
        const val ACTION_STATE = "com.impossi8le.vpnapp.tunnel.STATE"
        const val ACTION_NETWORK_CHANGED = "com.impossi8le.vpnapp.tunnel.NETWORK_CHANGED"
        const val EXTRA_STATE = "state"

        /**
         * Число применённых обходов, приложенное к широковещанию состояния.
         *
         * Дублирует строку в `TunnelStatusReceiver.EXTRA_BYPASS_APPLIED` — по
         * той же причине, что и остальные строки контракта (см. выше): приёмник
         * живёт в `core:tunnel`, а этот модуль от него не зависит.
         */
        const val EXTRA_BYPASS_APPLIED = "bypass_applied"

        /**
         * Причина последнего сбоя в широковещании состояния.
         *
         * Строка обязана совпадать с `TunnelStatusReceiver.EXTRA_REASON`: модули
         * не зависят друг от друга, и контракт держится на этих двух строках.
         */
        const val EXTRA_REASON = "reason"

        private const val SESSION_NAME = "VPN"
        private const val TAG = "VpnTunnel"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_CHANNEL_ID = "vpn_status"
        private const val DEFAULT_MTU = 1400

        /**
         * Пауза между остановкой и повторным подъёмом при перезапуске.
         *
         * Не ноль: интерфейс и сокет должны успеть освободиться, иначе ядро
         * получит «адрес занят» и перезапуск превратится в отказ.
         */
        private const val RESTART_PAUSE_MILLIS = 1_000L

        /**
         * Сколько ждать возврата старого `connect()` при перезапуске.
         *
         * `stop()` ядра обычно возвращает вызов сразу; таймаут нужен на случай
         * зависшего JNI, чтобы сервис не остался в RECOVERING навсегда.
         */
        private const val RESTART_JOIN_TIMEOUT_MILLIS = 5_000L

        /**
         * Задержка перед переподключением транспорта.
         *
         * Не ноль: системе нужно несколько мгновений, чтобы новая сеть стала
         * сетью по умолчанию. Секунда не рвёт TUN и почти незаметна человеку.
         */
        private const val RECONNECT_AFTER_SECONDS = 1

        /**
         * Предел подряд идущих отказов `VpnService.protect()`.
         *
         * Восемь — с запасом на пару коротких переездов: настоящий локальный
         * отказ не лечится повтором, а транзиентный успевает пройти раньше.
         */
        private const val MAX_SOCKET_PROTECT_FAILURES = 8
    }
}
