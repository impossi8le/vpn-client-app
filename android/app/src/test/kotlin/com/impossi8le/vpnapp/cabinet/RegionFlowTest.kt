package com.impossi8le.vpnapp.cabinet

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Правила экрана смены региона: сперва ключ, потом страна.
 *
 * Проверяется именно то, что человек видит: какой стране принадлежит ключ, какие
 * страны ему предложат и какие он выбрать не сможет.
 */
class RegionFlowTest {

    private fun target(
        target: String,
        region: String,
        title: String,
        available: Boolean = true,
        current: Boolean = false,
    ) = RegionTarget(
        target = target,
        region = region,
        title = title,
        available = available,
        current = current,
    )

    private fun options(
        profiles: List<RegionProfile>,
        targets: List<RegionTarget>,
    ) = RegionOptions(
        currentRegion = targets.firstOrNull { it.current }?.region,
        activeProfile = profiles.firstOrNull()?.filename,
        profiles = profiles,
        targets = targets,
        allowed = 2,
        remaining = 1,
        windowDays = 7,
    )

    @Test
    fun `страна ключа читается из имени файла`() {
        assertEquals("au", regionCodeFromFilename("AUclient27.ovpn"))
        assertEquals("nl", regionCodeFromFilename("NL1client1.ovpn"))
        assertEquals("lv", regionCodeFromFilename("LVclient173"))
        assertEquals("usa", regionCodeFromFilename("USAclient9.ovpn"))
    }

    @Test
    fun `служебное имя без страны не выдаётся за страну`() {
        assertNull(regionCodeFromFilename("proxy_nl.ovpn"))
        assertNull(regionCodeFromFilename(""))
        assertNull(regionCodeFromFilename("client.ovpn"))
    }

    @Test
    fun `ключи берут страну из ответа, иначе из имени`() {
        val keys = regionKeys(
            options(
                profiles = listOf(
                    RegionProfile("17", "NLclient1.ovpn", region = "nl", expirationDate = "2026-12-01"),
                    RegionProfile("18", "AUclient27.ovpn"),
                ),
                targets = listOf(target("NL_CLUSTER", "nl", "Нидерланды", current = true)),
            ),
        )

        assertEquals(2, keys.size)
        assertEquals("nl", keys[0].region)
        assertEquals("2026-12-01", keys[0].expirationDate)
        assertEquals("au", keys[1].region)
    }

    @Test
    fun `своя страна не предлагается, а недоступная названа отдельно`() {
        val opts = options(
            profiles = listOf(RegionProfile("17", "NLclient1.ovpn")),
            targets = listOf(
                target("NL_CLUSTER", "nl", "Нидерланды", current = true),
                target("AU_CLUSTER", "au", "Австрия"),
                target("USA_CLUSTER", "usa", "США", available = false),
            ),
        )
        val key = regionKeys(opts).single()

        val choices = countryChoices(opts, key)

        assertEquals(listOf("au"), choices.map { it.region })
        assertEquals(listOf("usa"), unavailableCountries(opts, key).map { it.region })
    }

    @Test
    fun `ключ без распознанной страны не отнимает у человека все направления`() {
        val opts = options(
            profiles = listOf(RegionProfile("17", "unknown-profile.ovpn")),
            targets = listOf(
                target("NL_CLUSTER", "nl", "Нидерланды", current = true),
                target("AU_CLUSTER", "au", "Австрия"),
            ),
        )
        val key = regionKeys(opts).single()

        assertNull(key.region)
        // Своя страна неизвестна — значит, исключать нечего: пусть решает сервер,
        // а мы не прячем направления из-за того, что не разобрали имя.
        assertEquals(listOf("nl", "au"), countryChoices(opts, key).map { it.region })
    }

    @Test
    fun `название страны берётся из целей сервера`() {
        val opts = options(
            profiles = emptyList(),
            targets = listOf(target("AU_CLUSTER", "au", "Австрия")),
        )

        assertEquals("Австрия", regionTitle(opts, "au"))
        assertNull(regionTitle(opts, "ge"))
        assertNull(regionTitle(opts, null))
    }

    @Test
    fun `страна без доступной цели называется по-человечески`() {
        val opts = options(
            profiles = emptyList(),
            targets = listOf(target("GE_CLUSTER", "ge", "Германия")),
        )

        assertEquals("Германия", regionName(opts, "ge"))
        // Австрия сейчас не предлагается как цель — кодом «AU» её называть нельзя.
        assertEquals("Австрия", regionName(opts, "au"))
        assertEquals("XX", regionName(opts, "xx"))
        assertNull(regionName(opts, null))
    }

    @Test
    fun `дамп платформы не показывается как причина`() {
        assertEquals("Направление временно недоступно", humanRegionError("Направление временно недоступно"))
        assertNull(humanRegionError("......+.+......+...+.....+....+"))
        assertNull(humanRegionError("   "))
        assertNull(humanRegionError(null))
    }

    @Test
    fun `дата срока показывается по-человечески`() {
        assertEquals("09.12.2026", formatRegionDate("2026-12-09"))
        assertEquals("09.12.2026", formatRegionDate("2026-12-09T10:00:00Z"))
        assertEquals("скоро", formatRegionDate("скоро"))
        assertNull(formatRegionDate(null))
        assertTrue(formatRegionDate("") == null)
    }
}
