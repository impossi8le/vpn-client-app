package com.impossi8le.vpnapp.feature.account

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.impossi8le.vpnapp.core.ui.SectionLabel
import com.impossi8le.vpnapp.core.ui.Tone
import com.impossi8le.vpnapp.core.ui.UpdateDownloadState
import com.impossi8le.vpnapp.core.ui.UpdateUiState
import com.impossi8le.vpnapp.core.ui.VpnCard
import com.impossi8le.vpnapp.core.ui.VpnColors
import com.impossi8le.vpnapp.core.ui.VpnNotice
import com.impossi8le.vpnapp.core.ui.VpnPrimaryButton
import com.impossi8le.vpnapp.core.ui.VpnRow

const val FORCE_UPDATE_TAG = "force_update"
const val FORCE_UPDATE_RECHECK_TAG = "force_update_recheck"
const val FORCE_UPDATE_INSTALL_TAG = "force_update_install"

enum class ForceUpdateButtonAction { Download, Install }

data class ForceUpdateButtonState(
    val label: String,
    val action: ForceUpdateButtonAction?,
    val enabled: Boolean,
)

/**
 * Главная кнопка по состоянию загрузки. Вынесено из Compose, чтобы проверить
 * JVM-тестом главное правило: после [UpdateDownloadState.Ready] нужна установка,
 * а не повторная загрузка того же APK. Пока файл качается, кнопка не должна
 * запускать вторую загрузку.
 */
fun forceUpdateButtonState(download: UpdateDownloadState): ForceUpdateButtonState =
    when (download) {
        UpdateDownloadState.Idle,
        is UpdateDownloadState.Failed -> ForceUpdateButtonState(
            label = "Обновить",
            action = ForceUpdateButtonAction.Download,
            enabled = true,
        )
        is UpdateDownloadState.Downloading -> ForceUpdateButtonState(
            label = "Скачивание…",
            action = null,
            enabled = false,
        )
        is UpdateDownloadState.Paused -> ForceUpdateButtonState(
            label = "Продолжить",
            action = ForceUpdateButtonAction.Download,
            enabled = true,
        )
        UpdateDownloadState.Ready -> ForceUpdateButtonState(
            label = "Установить",
            action = ForceUpdateButtonAction.Install,
            enabled = true,
        )
    }

/**
 * Экран, который нельзя обойти: сборка ниже поддерживаемой.
 *
 * Нужен, когда версия клиента разошлась с сервером настолько, что старая уже не
 * работает. Показывается вместо рабочего экрана, а не поверх него, — иначе
 * пользователь упёрся бы в кнопку, которая ничего не делает.
 *
 * Тексты не обещают несуществующих гарантий: сказано ровно то, что известно —
 * версия ниже поддерживаемой и её нужно обновить. Причины (закрытая дыра,
 * сменившийся протокол) не выдумываются.
 */
@Composable
fun ForceUpdateScreen(
    installedVersionName: String,
    update: UpdateUiState.Available,
    updateDownload: UpdateDownloadState,
    updateMessage: String?,
    onDownloadUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onCheckUpdate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(VpnColors.Void)
            .padding(horizontal = 18.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Нужно обновить приложение",
            color = VpnColors.Bone,
            fontSize = 22.sp,
        )

        Spacer(modifier = Modifier.height(10.dp))

        Text(
            text = "Эта версия больше не поддерживается. Обновитесь, чтобы продолжить пользоваться подключением.",
            color = VpnColors.TextSecondary,
            fontSize = 14.sp,
        )

        Spacer(modifier = Modifier.height(18.dp))

        VpnCard {
            Column {
                VpnRow(key = "Установлена", value = installedVersionName, valueMono = true)
                VpnRow(
                    key = "Требуется",
                    value = "1.0.${update.versionCode}",
                    valueMono = true,
                )
            }
        }

        val progress = when (updateDownload) {
            is UpdateDownloadState.Downloading -> updateDownload.percent
            is UpdateDownloadState.Paused -> updateDownload.percent
            else -> null
        }
        if (progress != null) {
            Spacer(modifier = Modifier.height(14.dp))
            VpnRow(
                key = "Скачивание обновления",
                value = "$progress%",
                valueMono = true,
            )
        }

        if (updateDownload is UpdateDownloadState.Ready) {
            Spacer(modifier = Modifier.height(14.dp))
            VpnRow(
                key = "Обновление",
                value = "скачано",
                valueMono = true,
            )
        }

        // Причина отказа — рядом с кнопкой, а не вместо неё: повторить попытку
        // пользователь должен мочь, не перезапуская приложение.
        val notice = updateMessage ?: (updateDownload as? UpdateDownloadState.Failed)?.reason
        if (notice != null) {
            Spacer(modifier = Modifier.height(14.dp))
            VpnNotice(text = notice, tone = Tone.Warning, testTag = FORCE_UPDATE_TAG)
        }

        Spacer(modifier = Modifier.height(18.dp))

        SectionLabel(text = "Обновление")

        val button = forceUpdateButtonState(updateDownload)
        VpnPrimaryButton(
            text = button.label,
            onClick = {
                when (button.action) {
                    ForceUpdateButtonAction.Download -> onDownloadUpdate()
                    ForceUpdateButtonAction.Install -> onInstallUpdate()
                    null -> Unit
                }
            },
            enabled = button.enabled,
            testTag = if (button.action == ForceUpdateButtonAction.Install) {
                FORCE_UPDATE_INSTALL_TAG
            } else {
                FORCE_UPDATE_TAG
            },
        )

        Spacer(modifier = Modifier.height(10.dp))

        // На случай, если пользователь обновился другим способом (через бота,
        // из релиза) — проверить заново, не перезапуская приложение.
        LinkAction("Я обновился — проверить снова ›", onCheckUpdate, FORCE_UPDATE_RECHECK_TAG)
    }
}
