package com.impossi8le.vpnapp.feature.auth

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.impossi8le.vpnapp.core.ui.MonoFont
import com.impossi8le.vpnapp.core.ui.VpnColors
import com.impossi8le.vpnapp.core.ui.VpnGhostButton
import com.impossi8le.vpnapp.core.ui.VpnPrimaryButton
import com.impossi8le.vpnapp.core.ui.VpnRadii

/** Теги: одна и та же строка в UI и в тестах, чтобы тест не искал по тексту. */
const val LOGIN_BUTTON_TAG = "login_button"
const val LOGIN_TITLE_TAG = "login_title"
const val LOGIN_PRIVACY_TAG = "login_privacy"
const val LOGIN_TERMS_TAG = "login_terms"
const val LOGIN_EMAIL_TAG = "login_email"

/**
 * Экран входа (макет «1. Вход»).
 *
 * Логики здесь нет и не должно быть: экран только показывает текст. Всё, что
 * имеет решение — что за шаг, какое раскрытие, — зафиксировано в разметке по
 * макету, потому что это редакторские формулировки, а не вычисления.
 *
 * Раскрытие того, что видит оператор, стоит на пути входа — ДО кнопки, чтобы
 * пользователь решал, зная это. Ссылки на политику и условия идут ПОСЛЕ кнопки.
 */
@Composable
fun LoginScreen(
    onLogin: () -> Unit,
    onPrivacyPolicy: () -> Unit,
    onTerms: () -> Unit,
    onEmailLogin: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // Прокрутка нужна ради малых экранов: без неё на низком разрешении
    // (эмулятор API 30 — 320x640) нижние строки уезжают за границу и до ссылок
    // «Политика конфиденциальности» и «Условия» дотянуться нельзя. Нашлось
    // инструментальным тестом на эмуляторе CI: на телефоне 1080x2400 всё
    // помещалось, поэтому дефект там не был виден.
    //
    // `heightIn(min = maxHeight)` сохраняет прежний вид: когда содержимое
    // помещается, колонка занимает весь экран и центрирование работает как
    // раньше; когда не помещается — включается прокрутка.
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(VpnColors.Void),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            AuthMark(tint = VpnColors.Bone)

            Text(
                text = "VPN для ваших\nприложений",
                color = VpnColors.Bone,
                fontSize = 26.sp,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 31.sp,
                modifier = Modifier
                    .padding(top = 24.dp)
                    .testTag(LOGIN_TITLE_TAG),
            )

            Text(
                text = "Сайты и приложения, которые перестали открываться, снова заработают.",
                color = VpnColors.TextSecondary,
                fontSize = 14.sp,
                lineHeight = 22.sp,
                modifier = Modifier.padding(top = 11.dp),
            )

            Column(
                modifier = Modifier.padding(top = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Step(1, "Подписка в боте")
                Step(2, "Вход тем же Telegram — ", muted = "если уже оплатили, начните отсюда")
                Step(3, "Подключение в один тап")
            }

            // Раскрытие того, что видит оператор: не спрятано в политику, а стоит на
            // пути входа. Это осознанное решение макета, а не дисклеймер «для галочки».
            LeftAccentBlock(
                accent = VpnColors.Edge,
                modifier = Modifier.padding(top = 18.dp),
            ) {
                Text(
                    text = buildAnnotatedString {
                        append("Трафик шифруется и идёт через ваш сервер. Нам видны ")
                        withStyle(SpanStyle(color = VpnColors.Mist, fontWeight = FontWeight.Medium)) {
                            append("Telegram ID")
                        }
                        append(" и список ваших подключений.")
                    },
                    color = VpnColors.TextSecondary,
                    fontSize = 12.5.sp,
                    lineHeight = 20.sp,
                )
            }

            VpnPrimaryButton(
                text = "Войти тем же Telegram",
                onClick = onLogin,
                modifier = Modifier.padding(top = 18.dp),
                testTag = LOGIN_BUTTON_TAG,
            )

            Text(
                text = buildAnnotatedString {
                    append("Откроется Telegram — бот пришлёт кнопку ")
                    withStyle(SpanStyle(color = VpnColors.Bone, fontWeight = FontWeight.Medium)) {
                        append("«Подтвердить вход»")
                    }
                    append(".")
                },
                color = VpnColors.Ash,
                fontSize = 11.5.sp,
                lineHeight = 17.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp),
            )

            VpnGhostButton(
                text = "Войти по почте",
                onClick = onEmailLogin,
                testTag = LOGIN_EMAIL_TAG,
                modifier = Modifier.padding(top = 12.dp),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = "Политика конфиденциальности",
                    color = VpnColors.Ice,
                    fontSize = 11.5.sp,
                    fontFamily = MonoFont,
                    modifier = Modifier
                        .clickable(onClick = onPrivacyPolicy)
                        .testTag(LOGIN_PRIVACY_TAG),
                )
                Text(" · ", color = VpnColors.Ash, fontSize = 11.5.sp)
                Text(
                    text = "Условия",
                    color = VpnColors.Ice,
                    fontSize = 11.5.sp,
                    modifier = Modifier
                        .clickable(onClick = onTerms)
                        .testTag(LOGIN_TERMS_TAG),
                )
            }
        }
    }
}

/** Нумерованный шаг. [muted] — продолжение строки приглушённым цветом, как в макете. */
@Composable
internal fun Step(number: Int, text: String, muted: String? = null) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(17.dp)
                .clip(CircleShape)
                .border(0.5.dp, VpnColors.Edge, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "$number",
                color = VpnColors.TextSecondary,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        Text(
            text = buildAnnotatedString {
                append(text)
                if (muted != null) {
                    withStyle(SpanStyle(color = VpnColors.TextSecondary)) { append(muted) }
                }
            },
            color = VpnColors.Mist,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            modifier = Modifier.padding(start = 10.dp),
        )
    }
}

/**
 * Блок с левой акцентной полосой (`.disc` в макете).
 *
 * `IntrinsicSize.Min` по высоте — иначе полоса либо короче текста, либо тянется на
 * весь экран. Высота берётся от содержимого.
 */
@Composable
internal fun LeftAccentBlock(
    accent: Color,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
    ) {
        Box(
            modifier = Modifier
                .width(2.dp)
                .fillMaxHeight()
                .background(accent),
        )
        Box(modifier = Modifier.padding(start = 12.dp, top = 2.dp, bottom = 2.dp)) {
            content()
        }
    }
}

/** Значок-щит в квадрате. Тот же силуэт, что в макете, но нарисован канвой. */
@Composable
internal fun AuthMark(tint: Color) {
    Box(
        modifier = Modifier
            .size(54.dp)
            .clip(RoundedCornerShape(15.dp))
            // Градиент макета (#1d2331 → #141a24) заменён плоским Obsidian: это
            // ближайший токен палитры, и он не вводит новый цвет в систему.
            .background(VpnColors.Obsidian)
            .border(0.5.dp, VpnColors.Hairline, RoundedCornerShape(15.dp)),
        contentAlignment = Alignment.Center,
    ) {
        ShieldGlyph(tint = tint, modifier = Modifier.size(25.dp))
    }
}

/**
 * Щит контуром.
 *
 * Рисуется канвой, а не эмодзи: эмодзи-щит выглядит по-разному на прошивках, а
 * контур повторяет макет один в один.
 */
@Composable
internal fun ShieldGlyph(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val u = size.minDimension / 24f
        val shield = Path().apply {
            moveTo(12f * u, 3f * u)
            lineTo(19f * u, 7f * u)
            lineTo(19f * u, 12f * u)
            cubicTo(19f * u, 16.2f * u, 16.1f * u, 19.6f * u, 12f * u, 20.6f * u)
            cubicTo(7.9f * u, 19.6f * u, 5f * u, 16.2f * u, 5f * u, 12f * u)
            lineTo(5f * u, 7f * u)
            close()
        }
        drawPath(shield, color = tint, style = Stroke(width = 1.7f * u))
    }
}
