package com.impossi8le.vpnapp.cabinet

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.impossi8le.vpnapp.core.ui.VpnColors
import com.impossi8le.vpnapp.security.AndroidSecureBackend
import com.impossi8le.vpnapp.security.SessionStoreImpl
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Смена региона: заявка на перевыпуск ключа, как в кабинете.
 *
 * Регион — не выбор строки в списке конфигов, а асинхронная заявка платформе:
 * старый ключ отключается после доставки нового. Поэтому экран честно
 * показывает состояния «готовим», «готово», «не вышло», а не рисует мгновенный
 * успех.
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
                onOpenCabinet = {
                    runCatching {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://utilio.cc/region")),
                        )
                    }
                },
                onClose = { finish() },
            )
        }
    }
}

private fun Throwable.regionMessage(): String = when (this) {
    is CabinetException -> when (error.code) {
        "telegram_required" -> "К этому аккаунту не привязан Telegram — смена региона доступна только аккаунту с Telegram."
        "unauthorized" -> "Сессия недействительна — войдите заново."
        "target_is_current" -> "Это уже текущий регион."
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
    var selectedTarget by remember { mutableStateOf<String?>(null) }
    var requestId by remember { mutableStateOf<String?>(null) }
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
                selectedTarget = it.targets.firstOrNull { target ->
                    target.available && !target.current
                }?.target
                error = null
            },
            onFailure = { error = it.regionMessage() },
        )
        loading = false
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
            TextButton(onClick = onClose) { Text("Закрыть", color = VpnColors.Ice) }
        }

        Text(
            text = "Смена региона",
            color = VpnColors.Bone,
            fontSize = 25.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
        Text(
            text = "Ключ перевыпускается в другом регионе. Старый отключится после доставки нового, срок действия сохранится.",
            color = VpnColors.TextSecondary,
            fontSize = 13.5.sp,
            lineHeight = 20.sp,
            modifier = Modifier.padding(top = 8.dp),
        )

        when {
            loading -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 28.dp),
                    horizontalArrangement = Arrangement.Center,
                ) { CircularProgressIndicator(color = VpnColors.Ice) }
            }

            requestId != null -> {
                StatusBlock(status = regionStatus, requestId = requestId.orEmpty())
                TextButton(onClick = onOpenCabinet, modifier = Modifier.fillMaxWidth()) {
                    Text("Открыть кабинет", color = VpnColors.Ice)
                }
            }

            options != null -> {
                val current = options!!.targets.firstOrNull { it.current }
                current?.let {
                    Text(
                        text = "Сейчас: " + it.title,
                        color = VpnColors.TextSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 20.dp),
                    )
                }
                options!!.remaining?.let { remaining ->
                    Text(
                        text = "Осталось $remaining перевыпусков",
                        color = VpnColors.Ash,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }

                Text(
                    text = "Направление",
                    color = VpnColors.Bone,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(top = 20.dp),
                )
                val available = options!!.targets.filter { it.available && !it.current }
                if (available.isEmpty()) {
                    Text(
                        text = "Сейчас переехать некуда — доступных направлений нет.",
                        color = VpnColors.TextSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
                available.forEach { target ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = selectedTarget == target.target,
                                onClick = { selectedTarget = target.target },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = selectedTarget == target.target,
                            onClick = { selectedTarget = target.target },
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

                val blocked = options!!.targets.filter { !it.available }
                if (blocked.isNotEmpty()) {
                    Text(
                        text = "Недоступны сейчас: " + blocked.joinToString(", ") { it.title },
                        color = VpnColors.Ash,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }

                Button(
                    onClick = {
                        val target = selectedTarget ?: return@Button
                        val auth = token ?: return@Button
                        busy = true
                        error = null
                        scope.launch {
                            request(auth, target, options!!.profiles.firstOrNull()?.id).fold(
                                onSuccess = { id ->
                                    requestId = id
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
                                },
                                onFailure = { error = it.regionMessage() },
                            )
                            busy = false
                        }
                    },
                    enabled = !busy && selectedTarget != null,
                    colors = ButtonDefaults.buttonColors(containerColor = VpnColors.Ice),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 20.dp)
                        .height(52.dp),
                ) {
                    Text(if (busy) "Отправляем…" else "Перевыпустить ключ", color = VpnColors.Void)
                }
            }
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

@Composable
private fun StatusBlock(status: RegionStatus?, requestId: String) {
    Column(modifier = Modifier.padding(top = 24.dp)) {
        when (status?.status) {
            "completed" -> {
                Text("Готово", color = VpnColors.Green, fontSize = 20.sp)
                status.newFilename?.let {
                    Text(
                        "Новый файл: $it",
                        color = VpnColors.Mist,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                status.expirationDate?.let {
                    Text(
                        "Действует до: $it",
                        color = VpnColors.TextSecondary,
                        fontSize = 13.sp,
                    )
                }
            }

            "failed" -> {
                Text("Перевыпуск не удался", color = VpnColors.Red, fontSize = 20.sp)
                status.error?.let {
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
                    "Заявка $requestId принята. Обновляем состояние каждые 3 секунды.",
                    color = VpnColors.TextSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}
