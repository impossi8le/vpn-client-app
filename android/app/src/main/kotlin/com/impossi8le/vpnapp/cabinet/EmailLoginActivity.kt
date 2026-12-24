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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.impossi8le.vpnapp.MainActivity
import com.impossi8le.vpnapp.core.ui.VpnColors
import com.impossi8le.vpnapp.domain.auth.Session
import com.impossi8le.vpnapp.security.AndroidSecureBackend
import com.impossi8le.vpnapp.security.SessionStoreImpl
import kotlinx.coroutines.launch

/**
 * Вход по почте — нативно, через тот же `/api/v1/auth/email/...`, что у кабинета.
 *
 * После успеха сессия сохраняется как обычная сессия приложения: токен один и
 * тот же (таблица `client_sessions`), поэтому `/me` и конфиги работают без
 * второго входа. Если у аккаунта ещё нет Telegram, VPN-ключи ему не выдаются —
 * это ограничение бэкенда, и экран говорит о нём прямо, а не притворяется
 * успешным входом.
 */
class EmailLoginActivity : ComponentActivity() {

    private val api = CabinetApi()
    private val store by lazy { SessionStoreImpl(AndroidSecureBackend(this)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            EmailLoginScreen(
                requestCode = { mail, onDone, onError ->
                    lifecycleScope.launch {
                        api.requestCode(mail).fold(
                            onSuccess = { onDone() },
                            onFailure = { onError(it.userMessage()) },
                        )
                    }
                },
                verifyCode = { mail, code, onDone, onError ->
                    lifecycleScope.launch {
                        api.verify(mail, code).fold(
                            onSuccess = { session ->
                                // Сессию без Telegram не сохраняем: client-api
                                // отдаёт по ней 401, и приложение сразу
                                // разлогинило бы человека. Такому аккаунту
                                // сначала нужна привязка Telegram.
                                if (session.chatId != null) {
                                    store.save(
                                        Session(
                                            token = session.token,
                                            expiresAtEpochSeconds = session.expiresAtEpochSeconds,
                                        ),
                                    )
                                }
                                onDone(session.chatId != null)
                            },
                            onFailure = { onError(it.userMessage()) },
                        )
                    }
                },
                onOpenCabinet = { openCabinet() },
                onClose = { finish() },
                onContinue = { startMain() },
            )
        }
    }

    private fun startMain() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        finish()
    }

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

private fun Throwable.userMessage(): String = when (this) {
    is CabinetException -> when (error.code) {
        "invalid_code" -> "Код не подошёл. Попробуйте ещё раз."
        "rate_limited" -> error.retryAfterSeconds?.let { "Слишком часто. Повторите через $it с." }
            ?: "Слишком часто. Повторите позже."
        "telegram_required" -> "К этому аккаунту не привязан Telegram."
        "unauthorized" -> "Сессия недействительна — войдите заново."
        else -> error.message
    }
    else -> "Нет связи с кабинетом. Проверьте интернет."
}

/**
 * Цвета поля ввода под тёмную тему.
 *
 * Без них Material3 берёт цвета светлой схемы, и введённый текст оказывается
 * почти чёрным на почти чёрном фоне — человек видит пустое поле, хотя буквы
 * там есть. Это и был «тёмный шрифт» на экране почты.
 */
@Composable
private fun cabinetFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = VpnColors.Bone,
    unfocusedTextColor = VpnColors.Bone,
    disabledTextColor = VpnColors.Ash,
    cursorColor = VpnColors.Ice,
    focusedBorderColor = VpnColors.Ice,
    unfocusedBorderColor = VpnColors.Edge,
    focusedLabelColor = VpnColors.Ice,
    unfocusedLabelColor = VpnColors.TextSecondary,
    focusedContainerColor = Color.Transparent,
    unfocusedContainerColor = Color.Transparent,
)

@Composable
private fun EmailLoginScreen(
    requestCode: (String, () -> Unit, (String) -> Unit) -> Unit,
    verifyCode: (String, String, (Boolean) -> Unit, (String) -> Unit) -> Unit,
    onOpenCabinet: () -> Unit,
    onClose: () -> Unit,
    onContinue: () -> Unit,
) {
    var mail by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var codeSent by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var linked by remember { mutableStateOf<Boolean?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(VpnColors.Void)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onClose) { Text("Закрыть", color = VpnColors.Ice) }
        }

        Text(
            text = "Вход по почте",
            color = VpnColors.Bone,
            fontSize = 26.sp,
            modifier = Modifier.padding(top = 28.dp),
        )
        Text(
            text = "Пришлём код на адрес. Тот же аккаунт, что в кабинете: подписки и ключи останутся на месте.",
            color = VpnColors.TextSecondary,
            fontSize = 14.sp,
            lineHeight = 21.sp,
            modifier = Modifier.padding(top = 10.dp),
        )

        if (linked == null) {
            OutlinedTextField(
                value = mail,
                onValueChange = { mail = it.trim(); error = null },
                label = { Text("Почта") },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                colors = cabinetFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 24.dp),
            )

            if (!codeSent) {
                Button(
                    onClick = {
                        val address = mail.trim()
                        if (!address.contains('@')) {
                            error = "Введите адрес почты"
                            return@Button
                        }
                        busy = true
                        error = null
                        requestCode(address, {
                            busy = false
                            codeSent = true
                        }, {
                            busy = false
                            error = it
                        })
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = VpnColors.Ice),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp)
                        .height(52.dp),
                ) {
                    Text(if (busy) "Отправляем…" else "Получить код", color = VpnColors.Void)
                }
            } else {
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.filter(Char::isDigit).take(6); error = null },
                    label = { Text("Код из письма") },
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = cabinetFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp),
                )
                Button(
                    onClick = {
                        if (code.length < 6) {
                            error = "Введите шесть цифр из письма"
                            return@Button
                        }
                        busy = true
                        error = null
                        verifyCode(mail.trim(), code, { hasTelegram ->
                            busy = false
                            linked = hasTelegram
                        }, {
                            busy = false
                            error = it
                        })
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = VpnColors.Ice),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp)
                        .height(52.dp),
                ) {
                    Text(if (busy) "Проверяем…" else "Войти", color = VpnColors.Void)
                }
                TextButton(
                    onClick = { codeSent = false; code = ""; error = null },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Изменить почту", color = VpnColors.Ice)
                }
            }
        } else if (linked == true) {
            Text(
                text = "Готово. Аккаунт привязан к Telegram — можно возвращаться в приложение.",
                color = VpnColors.Bone,
                fontSize = 15.sp,
                lineHeight = 22.sp,
                modifier = Modifier.padding(top = 28.dp),
            )
            Button(
                onClick = onContinue,
                colors = ButtonDefaults.buttonColors(containerColor = VpnColors.Ice),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 18.dp)
                    .height(52.dp),
            ) {
                Text("Продолжить", color = VpnColors.Void)
            }
        } else {
            Text(
                text = "Вход выполнен, но к аккаунту не привязан Telegram. VPN-ключи выдаются только аккаунту с Telegram — привяжите его в кабинете.",
                color = VpnColors.Bone,
                fontSize = 15.sp,
                lineHeight = 22.sp,
                modifier = Modifier.padding(top = 28.dp),
            )
            Button(
                onClick = onOpenCabinet,
                colors = ButtonDefaults.buttonColors(containerColor = VpnColors.Ice),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 18.dp)
                    .height(52.dp),
            ) {
                Text("Открыть кабинет", color = VpnColors.Void)
            }
        }

        error?.let {
            Text(
                text = it,
                color = VpnColors.Red,
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp),
            )
        }

        Spacer(Modifier.height(24.dp))
    }
}
