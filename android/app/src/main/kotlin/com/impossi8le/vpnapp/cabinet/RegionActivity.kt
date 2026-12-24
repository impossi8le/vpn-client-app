package com.impossi8le.vpnapp.cabinet

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.impossi8le.vpnapp.core.ui.VpnColors
import com.impossi8le.vpnapp.core.ui.VpnRadii
import com.impossi8le.vpnapp.security.AndroidSecureBackend
import com.impossi8le.vpnapp.security.SessionStoreImpl
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

const val REGION_KEYS_TAG = "region_keys"
const val REGION_KEY_PREFIX = "region_key_"
const val REGION_COUNTRIES_TAG = "region_countries"
const val REGION_SUBMIT_TAG = "region_submit"

/**
 * Смена региона: сперва ключ, потом страна.
 *
 * Регион — не выбор строки в списке направлений, а перевыпуск конкретного ключа:
 * человек нажимает тот конфиг, который его не устраивает, и уже для него выбирает
 * страну. Старый ключ отключается после доставки нового, поэтому экран честно
 * показывает состояния «готовим», «готово», «не вышло», а не мгновенный успех.
 */
class RegionActivity : ComponentActivity() {

    private val api = CabinetApi()
    private val store by lazy { SessionStoreImpl(AndroidSecureBackend(this)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            RegionScreen(
                token = store.load()?.token,
                load = { token -> api.regions(token) },
                request = { token, target, profileId -> api.createRegion(token, target, profileId) },
                status = { token, requestId -> api.regionStatus(token, requestId) },
                onOpenCabinet = { openCabinet() },
                onClose = { finish() },
            )
        }
    }

    /** Вход в кабинет по свежему одноразовому билету, а не ручной логин в браузере. */
    private fun openCabinet() {
        val token = store.load()?.token
        if (token == null) {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://utilio.cc/login"))) }
            return
        }
        lifecycleScope.launch {
            val url = api.issueHandoff(token, "web").getOrNull()
                ?: "https://utilio.cc/login"
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        }
    }
}

private fun Throwable.regionMessage(): String = when (this) {
    is CabinetException -> when (error.code) {
        "telegram_required" -> "К этому аккаунту не привязан Telegram — смена региона доступна только аккаунту с Telegram."
        "unauthorized" -> "Сессия недействительна — войдите заново."
        "target_is_current" -> "Это уже текущий регион ключа."
        "target_unavailable" -> "Это направление сейчас недоступно."
        "limit_exceeded" -> "Лимит перевыпусков исчерпан."
        else -> error.message
    }
    else -> "Нет связи с кабинетом. Проверьте интернет."
}

@Composable
private fun RegionScreen(
    token: String?,
    load: suspend (String) -> Result<RegionOptions>,
    request: suspend (String, String, String?) -> Result<String>,
    status: suspend (String, String) -> Result<RegionStatus>,
    onOpenCabinet: () -> Unit,
    onClose: () -> Unit,
) {
    var options by remember { mutableStateOf<RegionOptions?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var step by remember { mutableStateOf<RegionStep>(RegionStep.Keys) }
    var selectedTarget by remember { mutableStateOf<String?>(null) }
    var regionStatus by remember { mutableStateOf<RegionStatus?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(token) {
        if (token == null) {
            loading = false
            error = "Сначала войдите в аккаунт."
            return@LaunchedEffect
        }
        loading = true
        load(token).fold(
            onSuccess = {
                options = it
                error = null
            },
            onFailure = { error = it.regionMessage() },
        )
        loading = false
    }

    // Системный «назад» с выбора страны возвращает к ключам: это предыдущий шаг
    // того же сценария, а не выход из приложения.
    BackHandler(enabled = step is RegionStep.Country) {
        step = RegionStep.Keys
        selectedTarget = null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(VpnColors.Void)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (step is RegionStep.Country) {
                TextButton(
                    onClick = {
                        step = RegionStep.Keys
                        selectedTarget = null
                    },
                ) { Text("‹ Другой ключ", color = VpnColors.Ice) }
            } else {
                Text("")
            }
            TextButton(onClick = onClose) { Text("Закрыть", color = VpnColors.Ice) }
        }

        Text(
            text = "Смена региона",
            color = VpnColors.Bone,
            fontSize = 25.sp,
            modifier = Modifier.padding(top = 8.dp),
        )

        when {
            loading -> Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 28.dp),
                horizontalArrangement = Arrangement.Center,
            ) { CircularProgressIndicator(color = VpnColors.Ice) }

            options == null -> Unit

            step is RegionStep.Pending -> {
                val pending = step as RegionStep.Pending
                StatusBlock(status = regionStatus, requestId = pending.requestId)
                TextButton(onClick = onOpenCabinet, modifier = Modifier.fillMaxWidth()) {
                    Text("Открыть кабинет", color = VpnColors.Ice)
                }
            }

            step is RegionStep.Country -> {
                val key = (step as RegionStep.Country).key
                CountryStep(
                    options = options!!,
                    key = key,
                    busy = busy,
                    selectedTarget = selectedTarget,
                    onSelect = { selectedTarget = it },
                    onSubmit = {
                        val target = selectedTarget ?: return@CountryStep
                        val auth = token ?: return@CountryStep
                        busy = true
                        error = null
                        scope.launch {
                            request(auth, target, key.id).fold(
                                onSuccess = { id ->
                                    step = RegionStep.Pending(id)
                                    regionStatus = null
                                    repeat(20) {
                                        delay(3_000)
                                        status(auth, id).fold(
                                            onSuccess = { regionStatus = it },
                                            onFailure = { error = it.regionMessage() },
                                        )
                                        val state = regionStatus?.status
                                        if (state == "completed" || state == "failed") {
                                            busy = false
                                            return@launch
                                        }
                                    }
                                    busy = false
                                },
                                onFailure = {
                                    error = it.regionMessage()
                                    busy = false
                                },
                            )
                        }
                    },
                )
            }

            else -> KeysStep(
                options = options!!,
                onPick = { key ->
                    selectedTarget = null
                    error = null
                    step = RegionStep.Country(key)
                },
            )
        }

        error?.let {
            Text(
                text = it,
                color = VpnColors.Red,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp),
            )
            if (it.contains("Telegram")) {
                TextButton(onClick = onOpenCabinet, modifier = Modifier.fillMaxWidth()) {
                    Text("Привязать Telegram в кабинете", color = VpnColors.Ice)
                }
            }
        }
    }
}

/** Шаг 1: какой ключ меняем. Человек нажимает конфиг, который его не устраивает. */
@Composable
private fun KeysStep(
    options: RegionOptions,
    onPick: (RegionKey) -> Unit,
) {
    Text(
        text = "Нажмите на ключ, который хотите перенести в другую страну. " +
            "Старый отключится после доставки нового, срок действия сохранится.",
        color = VpnColors.TextSecondary,
        fontSize = 13.5.sp,
        lineHeight = 20.sp,
        modifier = Modifier.padding(top = 8.dp),
    )

    val current = options.targets.firstOrNull { it.current }
    if (current != null) {
        Text(
            text = "Сейчас действует: " + current.title,
            color = VpnColors.TextSecondary,
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 16.dp),
        )
    }
    options.remaining?.let { remaining ->
        val window = options.windowDays
        Text(
            text = if (window != null) {
                "Осталось " + remaining + " из " + options.allowed + " за " + window + " дн."
            } else {
                "Осталось перевыпусков: " + remaining
            },
            color = VpnColors.Ash,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 6.dp),
        )
    }

    val keys = regionKeys(options)
    if (keys.isEmpty()) {
        Text(
            text = "Ключей нет — менять нечего. Ключ появляется после покупки подписки.",
            color = VpnColors.TextSecondary,
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 20.dp),
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp)
            .testTag(REGION_KEYS_TAG),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        keys.forEach { key ->
            val country = regionName(options, key.region)
            val expiry = formatRegionDate(key.expirationDate)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpnColors.Carbon, RoundedCornerShape(VpnRadii.Card.dp))
                    .clickable { onPick(key) }
                    .padding(16.dp)
                    .testTag(REGION_KEY_PREFIX + key.id),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = key.filename,
                        color = VpnColors.Bone,
                        fontSize = 15.sp,
                    )
                    Text(
                        text = listOfNotNull(
                            country,
                            expiry?.let { "до " + it },
                        ).joinToString(" · "),
                        color = VpnColors.TextSecondary,
                        fontSize = 12.5.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Text("›", color = VpnColors.Ice, fontSize = 20.sp)
            }
        }
    }
}

/** Шаг 2: куда переехать. Список стран — только те, что реально доступны. */
@Composable
private fun CountryStep(
    options: RegionOptions,
    key: RegionKey,
    busy: Boolean,
    selectedTarget: String?,
    onSelect: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    val country = regionName(options, key.region) ?: "регион не указан"
    Text(
        text = "Ключ " + key.filename,
        color = VpnColors.Bone,
        fontSize = 15.sp,
        modifier = Modifier.padding(top = 8.dp),
    )
    Text(
        text = "Сейчас: " + country + ". Срок действия сохранится, старый ключ отключится " +
            "после доставки нового.",
        color = VpnColors.TextSecondary,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        modifier = Modifier.padding(top = 4.dp),
    )

    Text(
        text = "Куда переехать",
        color = VpnColors.Bone,
        fontSize = 16.sp,
        modifier = Modifier.padding(top = 20.dp),
    )

    val choices = countryChoices(options, key)
    val unavailable = unavailableCountries(options, key)
    if (choices.isEmpty()) {
        Text(
            text = "Сейчас переехать некуда — доступных стран нет.",
            color = VpnColors.TextSecondary,
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 10.dp),
        )
    }
    Column(modifier = Modifier.testTag(REGION_COUNTRIES_TAG)) {
        choices.forEach { target ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = selectedTarget == target.target,
                        onClick = { onSelect(target.target) },
                    )
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = selectedTarget == target.target,
                    onClick = { onSelect(target.target) },
                    colors = RadioButtonDefaults.colors(selectedColor = VpnColors.Ice),
                )
                Text(
                    text = target.title,
                    color = VpnColors.Mist,
                    fontSize = 15.sp,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
        }
    }

    if (unavailable.isNotEmpty()) {
        Text(
            text = "Недоступны сейчас: " + unavailable.joinToString(", ") { it.title },
            color = VpnColors.Ash,
            fontSize = 11.5.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
    }

    Button(
        onClick = onSubmit,
        enabled = !busy && selectedTarget != null,
        colors = ButtonDefaults.buttonColors(containerColor = VpnColors.Ice),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 20.dp)
            .height(52.dp)
            .testTag(REGION_SUBMIT_TAG),
    ) {
        Text(if (busy) "Отправляем…" else "Перевыпустить ключ", color = VpnColors.Void)
    }
}

@Composable
private fun StatusBlock(status: RegionStatus?, requestId: String) {
    Column(modifier = Modifier.padding(top = 24.dp)) {
        when (status?.status) {
            "completed" -> {
                Text("Готово", color = VpnColors.Green, fontSize = 20.sp)
                status.newFilename?.let {
                    Text(
                        "Новый файл: " + it,
                        color = VpnColors.Mist,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                status.expirationDate?.let {
                    Text(
                        "Действует до: " + it,
                        color = VpnColors.TextSecondary,
                        fontSize = 13.sp,
                    )
                }
            }

            "failed" -> {
                Text("Перевыпуск не удался", color = VpnColors.Red, fontSize = 20.sp)
                humanRegionError(status.error)?.let {
                    Text(
                        it,
                        color = VpnColors.TextSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }

            else -> {
                Text("Готовим ключ", color = VpnColors.Bone, fontSize = 20.sp)
                Text(
                    "Заявка " + requestId + " принята. Обновляем состояние каждые 3 секунды.",
                    color = VpnColors.TextSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}
