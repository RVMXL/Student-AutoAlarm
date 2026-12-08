package ru.uniautoalarm.data.model

import java.time.ZoneId

/**
 * Платформа расписания заведения (0.28.0): определяет, каким клиентом читать его
 * расписание. Раньше все заведения публиковали расписание на одной платформе
 * (WebApp, JSON-API) — теперь есть КНИТУ с HTML-таблицами JSP-страниц.
 */
enum class InstitutionKind {
    /** JSON-API платформы WebApp (/api/raspGrouplist, /api/Rasp, …) — [UniScheduleApi]. */
    WEBAPP,

    /** HTML-таблицы JSP-страниц kstu.ru (www_GFgrid/www_Ggrid/www_Pgrid/www_GEgrid) — [KnituScheduleApi]. */
    KNITU
}

/**
 * Учебное заведение с открытым расписанием (0.26.0). Приложение больше не привязано
 * к расписанию одного вуза: заведение выбирается в мастере настройки и хранится
 * в Settings.institutionId.
 *
 * Все изначально поддержанные заведения публикуют расписание в открытом виде
 * на одной платформе (WebApp): одинаковое JSON-API (/api/raspGrouplist,
 * /api/raspTeacherlist, /api/Rasp, /api/GetRaspDates, /api/Rasp/ListYears),
 * обёртка {data, state, msg}, русские поля записей расписания. Добавить новое
 * заведение этой платформы = одна запись в [Institutions.all]. Заведения другой
 * платформы (0.28.0 — КНИТУ) помечаются [kind] и обслуживаются своим клиентом.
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

    /** Платформа расписания — определяет клиента API (0.28.0). */
    val kind: InstitutionKind = InstitutionKind.WEBAPP,

    /**
     * Есть ли у заведения открытый СПИСОК преподавателей (0.28.0). У КНИТУ сетка
     * преподавателя (www_Pgrid.jsp?p=…) жива, но справочника нет — поиск по ФИО
     * на сайте отключён; шаг «Роль» не показывает вариант «Преподаватель».
     */
    val hasTeachers: Boolean = true,
)

/** Реестр изначально поддержанных учебных заведений. */
object Institutions {

    /** Заведение по умолчанию (фолбэк, когда заведение ещё не выбрано). */
    const val DEFAULT_ID = "kgeu"

    /**
     * Резолвер зоны с защитой от неизвестных идентификаторов (0.26.1): не всякое
     * «очевидное» имя существует в tzdb (в IANA НЕТ Asia/Gorno-Altaysk — Алтайский
     * регион с 2016-го покрыт Asia/Barnaul), и до 0.26.1 неизвестный ID в этом
     * реестре ронял приложение ZoneRulesException'ом ровно при нажатии «Начать»
     * в мастере: на свежей установке первое касание [all] происходит на шаге
     * «Учебное заведение», а до того встречался только константный DEFAULT_ID
     * (инлайнится, класс не инициализирует) — краш был детерминированным и «молчаливым».
     * Фолбэк — системная зона устройства: для пользователя из региона заведения
     * это практически всегда правильное стенка-время сервера.
     */
    private fun zone(id: String): ZoneId =
        runCatching { ZoneId.of(id) }.getOrElse { ZoneId.systemDefault() }

    val all: List<Institution> = listOf(
        Institution(
            id = DEFAULT_ID,
            shortName = "КГЭУ",
            fullName = "Казанский государственный энергетический университет",
            baseUrl = "https://kabinet.kgeu.ru",
            zoneId = zone("Europe/Moscow")
        ),
        Institution(
            id = "donstu",
            shortName = "ДГТУ",
            fullName = "Донской государственный технический университет",
            baseUrl = "https://edu.donstu.ru",
            zoneId = zone("Europe/Moscow")
        ),
        Institution(
            id = "ngpu",
            shortName = "НГПУ",
            fullName = "Набережночелнинский государственный педагогический университет",
            baseUrl = "https://std.tatngpi.ru",
            zoneId = zone("Europe/Moscow")
        ),
        Institution(
            id = "gasu",
            shortName = "ГАГУ",
            fullName = "Горно-Алтайский государственный университет",
            baseUrl = "https://stud.gasu.ru",
            // IANA tzdb не содержит Asia/Gorno-Altaysk: Горно-Алтайск с 2016-03-27
            // в одной зоне с Алтайским краем — Asia/Barnaul (UTC+7, MSK+4, переходов
            // больше нет). Раньше здесь стояло ZoneId.of("Asia/Gorno-Altaysk") —
            // ZoneRulesException в <clinit> реестра молча ронял мастер настройки
            // при нажатии «Начать» (фидбек 0.26.0; фикс 0.26.1).
            zoneId = zone("Asia/Barnaul")
        ),
        Institution(
            id = "ggu",
            shortName = "ГГУ",
            fullName = "Гатчинский государственный университет",
            baseUrl = "https://lk.gief.ru",
            zoneId = zone("Europe/Moscow")
        ),
        Institution(
            id = "gmpi",
            shortName = "ГМПИ",
            fullName = "Государственный музыкально-педагогический институт им. М. М. Ипполитова-Иванова",
            baseUrl = "https://lk.ippolitovka.ru",
            zoneId = zone("Europe/Moscow")
        ),
        Institution(
            id = "mgri",
            shortName = "МГРИ",
            fullName = "Московский государственный геологоразведочный университет им. Серго Орджоникидзе",
            baseUrl = "https://stud.mgri.ru",
            zoneId = zone("Europe/Moscow")
        ),
        Institution(
            id = "sibadi",
            shortName = "СибАДИ",
            fullName = "Сибирский государственный автомобильно-дорожный университет",
            baseUrl = "https://umu.sibadi.org",
            zoneId = zone("Asia/Omsk")
        ),
        Institution(
            id = "knitu",
            shortName = "КНИТУ",
            fullName = "Казанский национальный исследовательский технологический университет",
            baseUrl = "https://www.kstu.ru",
            zoneId = zone("Europe/Moscow"),
            kind = InstitutionKind.KNITU,
            hasTeachers = false
        ),
    )

    /** Заведение по идентификатору; неизвестный/пустой — заведение по умолчанию. */
    fun byId(id: String?): Institution =
        all.firstOrNull { it.id == id } ?: all.first { it.id == DEFAULT_ID }
}
