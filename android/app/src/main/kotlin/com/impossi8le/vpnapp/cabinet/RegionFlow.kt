package com.impossi8le.vpnapp.cabinet

/**
 * Смена региона: сперва ключ, потом страна.
 *
 * Почему не наоборот. У активного клиента десятки ключей, и «перевыпустить в
 * Австрии» без указания ключа означает «перевыпустить первый попавшийся» —
 * приложение именно так и делало, а человек в этот момент думал, что меняет тот
 * ключ, который видит. Поэтому экран начинается со списка ключей: человек
 * нажимает именно тот конфиг, который его не устраивает, и только потом выбирает
 * страну.
 *
 * Здесь только правила выбора, без Compose и без сети: их проверяют JVM-тесты,
 * а экран остаётся тонким.
 */

/** Ключ в том виде, в каком его видит человек: имя файла, страна, срок. */
data class RegionKey(
    val id: String,
    val filename: String,
    /** Код страны из имени файла ("au"), либо null, если имя не разобралось. */
    val region: String?,
    val expirationDate: String?,
)

/**
 * Шаг экрана. Два шага и результат — не одно состояние с флагом: у каждого свой
 * набор действий, и «назад» с выбора страны возвращает к ключам, а не закрывает
 * экран.
 */
sealed interface RegionStep {
    data object Keys : RegionStep
    data class Country(val key: RegionKey) : RegionStep
    data class Pending(val requestId: String) : RegionStep
}

/**
 * Код страны из имени профиля: "AUclient27.ovpn" -> "au", "NL1client1.ovpn" -> "nl".
 *
 * Правило то же, что у платформы и бота: буквы перед "client", цифры после букв
 * отбрасываются. Поле users.region для этого не годится — оно расходится с
 * именем файла (161 строка из 1492 на 2026-10-13), а имя совпадает с кластером,
 * к которому профиль действительно привязан.
 */
fun regionCodeFromFilename(filename: String): String? {
    val base = filename.trim().substringBefore('.').trim()
    if (base.isEmpty()) return null
    val match = FILENAME_REGION.matchEntire(base) ?: return null
    return match.groupValues[1].lowercase()
}

private val FILENAME_REGION = Regex("([A-Za-z]+)[0-9]*client[0-9]+", RegexOption.IGNORE_CASE)

/**
 * Ключи из ответа /api/v1/regions.
 *
 * Порядок ответа не пересортировывается: платформа отдаёт действующий профиль
 * первым, и это единственный признак активного ключа в контракте.
 */
fun regionKeys(options: RegionOptions): List<RegionKey> = options.profiles.map { profile ->
    RegionKey(
        id = profile.id,
        filename = profile.filename,
        region = profile.region ?: regionCodeFromFilename(profile.filename),
        expirationDate = profile.expirationDate,
    )
}

/** Человеческое название страны по коду — из тех же целей, что пришли с сервера. */
fun regionTitle(options: RegionOptions, region: String?): String? {
    if (region == null) return null
    return options.targets.firstOrNull { it.region == region }?.title
}

/**
 * Название страны для ключа, даже если она не предлагается как цель.
 *
 * Цели от сервера содержат только доступные направления: ключ в выключенном
 * регионе иначе подписывался бы кодом «AU» вместо «Австрия». Названия — те же,
 * что у бота, чтобы одна страна называлась одинаково на всех экранах.
 */
fun regionName(options: RegionOptions, region: String?): String? {
    if (region == null) return null
    return regionTitle(options, region) ?: REGION_NAMES[region] ?: region.uppercase()
}

private val REGION_NAMES = mapOf(
    "nl" to "Нидерланды",
    "au" to "Австрия",
    "ge" to "Германия",
    "lv" to "Латвия",
    "usa" to "США",
    "fn" to "Финляндия",
    "sw" to "Швеция",
)

/**
 * Куда можно переехать из выбранного ключа.
 *
 * Своя страна исключена: платформа отвечает на неё target_is_current, и
 * показывать её кнопкой — обещать действие, которого не будет. Своя страна
 * берётся только из имени выбранного ключа: подставлять сюда страну активного
 * профиля значило бы прятать направления из-за того, что имя не разобралось.
 * Недоступные узлы тоже не предлагаются, но остаются в [unavailableCountries],
 * чтобы человек прочитал «временно недоступно», а не гадал, куда делась страна.
 */
fun countryChoices(options: RegionOptions, key: RegionKey): List<RegionTarget> {
    val own = key.region
    return options.targets.filter { target ->
        target.available && (own == null || target.region != own)
    }
}

/** Страны, которые сейчас нельзя выбрать. Показываются строкой, а не кнопками. */
fun unavailableCountries(options: RegionOptions, key: RegionKey): List<RegionTarget> {
    val own = key.region
    return options.targets.filter { target ->
        !target.available && (own == null || target.region != own)
    }
}

/**
 * Ошибка платформы, пригодная для экрана.
 *
 * Платформа кладёт в error то, что оказалось в stderr утилиты: при сбое выпуска
 * это прогресс openssl ("......+.+......") — точки и плюсы. Показывать такой дамп
 * человеку значит сообщать «не удалось» на непонятном языке; null означает
 * «причина не для человека», и экран говорит только «перевыпуск не удался».
 */
fun humanRegionError(text: String?): String? {
    val value = text?.trim().orEmpty()
    if (value.isEmpty()) return null
    if (value.count { it.isLetter() } < 3) return null
    return value
}

/** "2026-12-09" -> "09.12.2026"; неразобранное возвращается как есть. */
fun formatRegionDate(value: String?): String? {
    val text = value?.trim().orEmpty()
    if (text.length < 10) return text.ifEmpty { null }
    val date = text.take(10)
    if (date[4] != '-' || date[7] != '-') return text
    return date.substring(8, 10) + "." + date.substring(5, 7) + "." + date.substring(0, 4)
}
