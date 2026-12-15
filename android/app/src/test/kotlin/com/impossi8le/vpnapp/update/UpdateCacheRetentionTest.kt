package com.impossi8le.vpnapp.update

import com.impossi8le.vpnapp.core.ui.UpdateUiState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Регрессия 15.12.2026: на экране принудительного обновления после 100% человек
 * нажимал «Я обновился — проверить снова». Состояние становилось Checking,
 * эффект очистки вызывал clearStale(установленная), и скачанный APK удалялся.
 * После ответа проверки предлагать установку было уже нечего.
 */
class UpdateCacheRetentionTest {

    @Test
    fun `successful available check keeps both installed and offered versions`() {
        val keep = updateCacheKeepVersions(UpdateUiState.Available(167, required = true), installedVersionCode = 166)

        assertEquals(setOf(166, 167), keep)
    }

    @Test
    fun `checking does not allow deleting the downloaded apk`() {
        assertNull(updateCacheKeepVersions(UpdateUiState.Checking, installedVersionCode = 166))
    }

    @Test
    fun `failed check does not allow deleting the downloaded apk`() {
        assertNull(updateCacheKeepVersions(UpdateUiState.Failed("нет связи"), installedVersionCode = 166))
    }

    @Test
    fun `idle does not allow deleting the downloaded apk`() {
        assertNull(updateCacheKeepVersions(UpdateUiState.Idle, installedVersionCode = 166))
    }

    @Test
    fun `up to date check may remove old update files`() {
        assertEquals(setOf(166), updateCacheKeepVersions(UpdateUiState.UpToDate, installedVersionCode = 166))
    }
}