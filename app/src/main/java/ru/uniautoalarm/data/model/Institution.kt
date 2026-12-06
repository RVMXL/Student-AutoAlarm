package ru.uniautoalarm.data.model

import java.time.ZoneId

/**
 * Учебное заведение с открытым расписанием (0.26.0). Приложение больше не привязано
 * к расписанию одного вуза: заведение выбирается в мастере настройки и хранится
 * в Settings.institutionId.
 *
 * Все изначально поддержанные заведения публикуют расписание в открытом виде
 * на одной платформе (WebApp): одинаковое JSON-API (/api/raspGrouplist,
 * /api/raspTeacherlist, /api/Rasp, /api/GetRaspDates, /api/Rasp/ListYears),
 * обёртка {data, state, msg}, русские поля записей расписания. Добавить новое
 * заведение = одна запись в [Institutions.all].
 */
data class Institution(
    /** Стабильный идентификатор (хранится в настройках). */
    val id: String,
    /** Короткое имя для списка выбора (аббревиатура, как принято у заведения). */
    val shortName: String,
    /** Полное официальное название. */
    val fullName: String,
    /** Базовый URL API («https://kabinet.kgeu.ru»). */
    val baseUrl: String,
    /**
     * Зона стенка-времени сервера: сервер платформы пишет времена пар БЕЗ смещения
     * в СВОЕЙ зоне (DATA-13). Для большинства заведений это МСК; у ГАГУ
     * (Горно-Алтайск) и СибАДИ (Омск) — местные зоны. Момент пары привязывается
     * к этой зоне и переводится в зону устройства — вне зоны сервера будильник
     * не сдвигается.
     */
    val zoneId: ZoneId,
)

/** Реестр изначально поддержанных учебных заведений. */
object Institutions {

    /** Заведение по умолчанию (фолбэк, когда заведение ещё не выбрано). */
    const val DEFAULT_ID = "kgeu"

    val all: List<Institution> = listOf(
        Institution(
            id = DEFAULT_ID,
            shortName = "КГЭУ",
            fullName = "Казанский государственный энергетический университет",
            baseUrl = "https://kabinet.kgeu.ru",
            zoneId = ZoneId.of("Europe/Moscow")
        ),
        Institution(
            id = "donstu",
            shortName = "ДГТУ",
            fullName = "Донской государственный технический университет",
            baseUrl = "https://edu.donstu.ru",
            zoneId = ZoneId.of("Europe/Moscow")
        ),
        Institution(
            id = "ngpu",
            shortName = "НГПУ",
            fullName = "Набережночелнинский государственный педагогический университет",
            baseUrl = "https://std.tatngpi.ru",
            zoneId = ZoneId.of("Europe/Moscow")
        ),
        Institution(
            id = "gasu",
            shortName = "ГАГУ",
            fullName = "Горно-Алтайский государственный университет",
            baseUrl = "https://stud.gasu.ru",
            zoneId = ZoneId.of("Asia/Gorno-Altaysk")
        ),
        Institution(
            id = "ggu",
            shortName = "ГГУ",
            fullName = "Гатчинский государственный университет",
            baseUrl = "https://lk.gief.ru",
            zoneId = ZoneId.of("Europe/Moscow")
        ),
        Institution(
            id = "gmpi",
            shortName = "ГМПИ",
            fullName = "Государственный музыкально-педагогический институт им. М. М. Ипполитова-Иванова",
            baseUrl = "https://lk.ippolitovka.ru",
            zoneId = ZoneId.of("Europe/Moscow")
        ),
        Institution(
            id = "sibadi",
            shortName = "СибАДИ",
            fullName = "Сибирский государственный автомобильно-дорожный университет",
            baseUrl = "https://umu.sibadi.org",
            zoneId = ZoneId.of("Asia/Omsk")
        ),
    )

    /** Заведение по идентификатору; неизвестный/пустой — заведение по умолчанию. */
    fun byId(id: String?): Institution =
        all.firstOrNull { it.id == id } ?: all.first { it.id == DEFAULT_ID }
}
