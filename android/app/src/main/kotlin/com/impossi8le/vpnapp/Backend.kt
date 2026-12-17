package com.impossi8le.vpnapp

/**
 * Адрес бэкенда — в одном месте.
 *
 * 2026-12-17: переехали на домен `utilio.cc`. Префикс `/api/android/v1` —
 * отдельная зона Android-клиентского API за nginx на utilio.cc (внутри
 * отдаётся как /api/v1); на том же домене живёт кабинет со своим /api/v1,
 * поэтому общий корень брать нельзя.
 *
 * Домен не кодирует IP, поэтому адрес для исключения из туннеля и для
 * PinnedDns задан явно ([com.impossi8le.vpnapp.domain.tunnel.apiServerRouteOf]).
 * При переезде сервера обновить и `API_SERVER_IP` рядом с apiServerRouteOf.
 * TLS — обычный Let's Encrypt на utilio.cc, отключать проверку нельзя.
 */
const val API_BASE_URL = "https://utilio.cc/api/android/v1"
