package com.impossi8le.vpnapp.feature.account

import com.impossi8le.vpnapp.core.ui.UpdateDownloadState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * После скачивания APK экран принудительного обновления обязан звать установку,
 * а не начинать загрузку заново. Раньше он знал только процент и после Ready
 * возвращал кнопку «Обновить» — путь к скачанному файлу терялся.
 */
class ForceUpdateButtonStateTest {

    @Test
    fun `ready download turns the primary button into install`() {
        val button = forceUpdateButtonState(UpdateDownloadState.Ready)

        assertEquals("Установить", button.label)
        assertEquals(ForceUpdateButtonAction.Install, button.action)
        assertTrue(button.enabled)
    }

    @Test
    fun `download in progress does not offer a second download`() {
        val button = forceUpdateButtonState(UpdateDownloadState.Downloading(60))

        assertEquals("Скачивание…", button.label)
        assertNull(button.action)
        assertFalse(button.enabled)
    }

    @Test
    fun `idle and failed downloads offer retry`() {
        listOf(
            UpdateDownloadState.Idle,
            UpdateDownloadState.Failed("скачивание не удалось"),
        ).forEach { download ->
            val button = forceUpdateButtonState(download)
            assertEquals("Обновить", button.label)
            assertEquals(ForceUpdateButtonAction.Download, button.action)
            assertTrue(button.enabled)
        }
    }

    @Test
    fun `paused download offers continue`() {
        val button = forceUpdateButtonState(UpdateDownloadState.Paused(42))

        assertEquals("Продолжить", button.label)
        assertEquals(ForceUpdateButtonAction.Download, button.action)
        assertTrue(button.enabled)
    }
}