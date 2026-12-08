package com.impossi8le.vpnapp.feature.account

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.impossi8le.vpnapp.core.ui.MinTouchTarget
import com.impossi8le.vpnapp.core.ui.MonoFont
import com.impossi8le.vpnapp.core.ui.SectionLabel
import com.impossi8le.vpnapp.core.ui.VpnCard
import com.impossi8le.vpnapp.core.ui.VpnColors
import com.impossi8le.vpnapp.core.ui.VpnGhostButton
import com.impossi8le.vpnapp.core.ui.VpnRow
import com.impossi8le.vpnapp.core.ui.VpnSwitch

const val ACCOUNT_BACK_TAG = "account_back"
const val ACCOUNT_REVEAL_ID_TAG = "account_reveal_id"
const val ACCOUNT_CONFIRM_SWITCH_TAG = "account_confirm_switch"
const val ACCOUNT_REGION_TAG = "account_region"
const val ACCOUNT_SUPPORT_CHAT_TAG = "account_support_chat"
const val ACCOUNT_SEND_DIAGNOSTICS_TAG = "account_send_diagnostics"
const val ACCOUNT_FEEDBACK_TAG = "account_feedback"
const val ACCOUNT_ABOUT_TAG = "account_about"
const val ACCOUNT_DELETE_TAG = "account_delete"
const val ACCOUNT_LOGOUT_TAG = "account_logout"

/**
 * Маска вместо номера.
 *
 * Живёт в разметке, а не в модели: это чисто визуальное решение, и оно должно
 * оставаться рядом с местом, где показывается. Полный ID — только по кнопке:
 * скриншот в поддержку не должен отдавать профиль аккаунта.
 *
 * Показывается только когда ID известен: маска поверх отсутствующего значения
 * выглядела бы как «есть, но скрыто», а данных нет.
 */
private const val MASKED_TELEGRAM_ID = "••••••••"

/** Прочерк для отсутствующего ID — «данных нет», а не пустая строка. */
private const val TELEGRAM_ID_UNKNOWN = "—"

/**
 * Состояние экрана аккаунта.
 *
 * Плоские поля, а не вложенные структуры: экран только показывает их, решений
 * на их основе не принимает. Любая логика (что считать «истекло», какую дату
 * форматировать) остаётся во ViewModel, иначе её не проверить тестом без рендера.
 */
data class AccountScreenState(
    val telegramId: String?,
    val telegramIdRevealed: Boolean,
    val activeConnections: Int,
    val totalConnections: Int,
    val expiredConnections: Int,
    val subscriptionUntil: String,
    val confirmCountrySwitch: Boolean,
)

/**
 * Что показать в строке «Telegram ID».
 *
 * Три состояния, а не два: ID известен и раскрыт — показываем его; известен, но
 * скрыт — маску; неизвестен — прочерк. Маска на неизвестном значении означала бы
 * «есть, но скрыто», и пользователь нажал бы «Показать», получив пустоту.
 */
internal fun telegramIdDisplay(state: AccountScreenState): String = when {
    state.telegramId == null -> TELEGRAM_ID_UNKNOWN
    state.telegramIdRevealed -> state.telegramId
    else -> MASKED_TELEGRAM_ID
}

/**
 * Экран аккаунта (§11 макета).
 *
 * Порядок блоков отражает частоту обращения: сначала данные, потом настройки
 * подключения, потом поддержка, и только в самом низу — необратимые действия.
 * Выход убран под разделитель «Опасное действие», хотя сам по себе не опасен:
 * красный контур достаётся только удалению, а выход — нейтральная ghost-кнопка.
 * Иначе уборка карточки выглядела бы так же, как рабочая кнопка.
 */
@Composable
fun AccountScreen(
    state: AccountScreenState,
    appVersion: String,
    onBack: () -> Unit,
    onToggleTelegramId: () -> Unit,
    onConfirmCountrySwitchChange: (Boolean) -> Unit,
    onRegionChange: () -> Unit = {},
    onSupportChat: () -> Unit,
    onSendDiagnostics: () -> Unit,
    onOpenFeedback: () -> Unit,
    onOpenAbout: () -> Unit,
    onDeleteAccount: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(VpnColors.Void)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp)
            .padding(top = 8.dp, bottom = 24.dp),
    ) {
        AccountNavBar(title = "Аккаунт", onBack = onBack, testTag = ACCOUNT_BACK_TAG)

        VpnCard {
            Column {
                VpnRow(
                    key = "Аккаунт",
                    sub = "Привязан к Telegram",
                    value = "Telegram",
                    valueColor = VpnColors.TextSecondary,
                )
                VpnRow(
                    key = "Telegram ID",
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = telegramIdDisplay(state),
                                color = VpnColors.Bone,
                                fontSize = 12.5.sp,
                                fontFamily = MonoFont,
                            )
                            // Кнопка раскрытия — только когда есть что раскрывать:
                            // переключать прочерк бессмысленно и вводит в заблуждение.
                            if (state.telegramId != null) {
                                LinkAction(
                                    text = if (state.telegramIdRevealed) "Скрыть" else "Показать ›",
                                    onClick = onToggleTelegramId,
                                    testTag = ACCOUNT_REVEAL_ID_TAG,
                                )
                            }
                        }
                    },
                )
                VpnRow(
                    key = "Подключений активно",
                    sub = "${state.expiredConnections} истекли",
                    value = "${state.activeConnections} из ${state.totalConnections}",
                )
                VpnRow(
                    key = "Версия приложения",
                    // Подпись говорит о том, что это тестовая сборка, а не о
                    // чужом канале: на Android сборок TestFlight нет.
                    sub = "Сборка для тестирования",
                    value = appVersion,
                    valueMono = true,
                )
                VpnRow(
                    key = "Подписка",
                    value = "до ${state.subscriptionUntil}",
                    valueMono = true,
                )
            }
        }

        SectionLabel(text = "Подключение")

        VpnCard {
            Column {
                VpnRow(
                    key = "Подтверждать смену страны",
                    sub = "Показывать предупреждение перед переключением",
                    trailing = {
                        VpnSwitch(
                            checked = state.confirmCountrySwitch,
                            onCheckedChange = onConfirmCountrySwitchChange,
                            testTag = ACCOUNT_CONFIRM_SWITCH_TAG,
                        )
                    },
                )
                VpnRow(
                    key = "Смена региона",
                    sub = "Перевыпуск ключа в другой стране",
                    trailing = {
                        LinkAction("Сменить ›", onRegionChange, ACCOUNT_REGION_TAG)
                    },
                )
            }
        }

        UpdateSpacing()

        VpnCard {
            Column {
                VpnRow(
                    key = "Техподдержка",
                    sub = "Чат в Telegram",
                    trailing = { LinkAction("Написать ›", onSupportChat, ACCOUNT_SUPPORT_CHAT_TAG) },
                )
            }
        }

        // Кнопка не «копирует код», а собирает отчёт и открывает бота: подпись
        // говорит, что произойдёт, а не как это устроено внутри.
        VpnGhostButton(
            text = "Отправить отчёт в поддержку",
            onClick = onSendDiagnostics,
            testTag = ACCOUNT_SEND_DIAGNOSTICS_TAG,
            modifier = Modifier.padding(top = 12.dp),
        )
        Text(
            text = "Отчёт без личных данных — вставится в чат поддержки.",
            color = VpnColors.Ash,
            fontSize = 11.5.sp,
            lineHeight = 17.sp,
            modifier = Modifier.padding(top = 7.dp, start = 2.dp),
        )

        // Пожелания — не обращение в поддержку: там ждут сломанное, здесь —
        // «чего не хватает». Поэтому это отдельный путь, а не ещё одна строка
        // рядом с «Техподдержка».
        VpnGhostButton(
            text = "Пожелания и предложения",
            onClick = onOpenFeedback,
            testTag = ACCOUNT_FEEDBACK_TAG,
            modifier = Modifier.padding(top = 12.dp),
        )

        VpnGhostButton(
            text = "О сервисе",
            onClick = onOpenAbout,
            testTag = ACCOUNT_ABOUT_TAG,
            modifier = Modifier.padding(top = 12.dp),
        )

        // Разделитель перед необратимыми действиями: он отделяет их от всего
        // остального экрана, чтобы стирание аккаунта не стояло в одном ряду с
        // настройками.
        Box(
            modifier = Modifier
                .padding(top = 22.dp)
                .fillMaxWidth()
                .height(0.5.dp)
                .background(VpnColors.Hairline),
        )

        SectionLabel(text = "Опасное действие")

        // Деструктивное действие — прозрачная кнопка с красным контуром и красным
        // текстом (макет: `.btn-destr`), а не белая: заливка притягивала бы взгляд
        // сильнее, чем главные кнопки, хотя удаление не должно быть самым заметным
        // на экране.
        VpnGhostButton(
            text = "Удалить аккаунт",
            onClick = onDeleteAccount,
            testTag = ACCOUNT_DELETE_TAG,
            borderColor = VpnColors.Red,
            contentColor = VpnColors.Red,
        )
        VpnGhostButton(
            text = "Выйти из аккаунта",
            onClick = onSignOut,
            testTag = ACCOUNT_LOGOUT_TAG,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

/** Отбивка между карточками одного потока. Вынесена, чтобы значения не разъезжались. */
@Composable
private fun UpdateSpacing() {
    Spacer(Modifier.height(8.dp))
}

/** Верхняя навигация: назад, центрированный заголовок, симметричный отступ справа. */
@Composable
internal fun AccountNavBar(title: String, onBack: () -> Unit, testTag: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .heightIn(min = MinTouchTarget)
                .testTag(testTag)
                .clickable(onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = "‹ Назад", color = VpnColors.Ice, fontSize = 14.5.sp)
        }
        Text(
            text = title,
            color = VpnColors.Bone,
            fontSize = 16.5.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(48.dp))
    }
}

/** Небольшая текстовая ссылка. Зона ≥44pt: попасть в строку 13sp пальцем трудно. */
@Composable
internal fun LinkAction(text: String, onClick: () -> Unit, testTag: String? = null) {
    Box(
        modifier = Modifier
            .heightIn(min = MinTouchTarget)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, color = VpnColors.Ice, fontSize = 13.5.sp)
    }
}

