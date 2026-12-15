package com.impossi8le.vpnapp.update

import com.impossi8le.vpnapp.core.ui.UpdateUiState

/**
 * Какие версии обновления оставить в кеше для текущего состояния проверки.
 *
 * `null` значит «ничего не удалять». Раньше [com.impossi8le.vpnapp.MainActivity]
 * на время `Checking` передавал только установленную версию, и нажатие
 * «Я обновился — проверить снова» стирало уже скачанный APK предложенной
 * версии. После ответа проверки кнопка «Установить» пропадала, хотя файл был.
 *
 * Успешная проверка с версией обновления сохраняет и установленную версию
 * (её огрызок нужен), и предложенную (готовый файл или огрызок). `UpToDate`
 * значит, что обновления нет и старые файлы можно убрать. `Checking`,
 * `Failed` и `Idle` — не повод для удаления.
 */
fun updateCacheKeepVersions(update: UpdateUiState, installedVersionCode: Int): Set<Int>? =
    when (update) {
        is UpdateUiState.Available -> setOf(installedVersionCode, update.versionCode)
        UpdateUiState.UpToDate -> setOf(installedVersionCode)
        else -> null
    }