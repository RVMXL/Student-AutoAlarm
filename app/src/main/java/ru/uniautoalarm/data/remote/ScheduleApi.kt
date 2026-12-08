package ru.uniautoalarm.data.remote

import java.time.LocalDate
import java.time.ZoneId
import ru.uniautoalarm.data.model.Target

/**
 * Единый контракт клиента расписания учебного заведения (0.28.0).
 *
 * Раньше всё приложение говорило только на JSON-контракте платформы WebApp
 * ([UniScheduleApi]); КНИТУ публикует расписание иначе — HTML-таблицы JSP-страниц
 * (kstu.ru, www_GFgrid/www_Ggrid/www_Pgrid/www_GEgrid), поэтому появился второй
 * клиент с той же поверхностью ([KnituScheduleApi]). Репозиторий и мастер настройки
 * работают только с интерфейсом — добавление платформы не трогает их.
 *
 * Контракт тот же, что описан в [UniScheduleApi]: группы/преподаватели — справочники,
 * rasp(target, sdate) — неделя (пн–вс), содержащая [sdate], либо весь семестр при
 * sdate == null; raspDates — границы семестра; parseIsoDateTime — общий парсер
 * стенка-времени сервера ([zoneId]).
 */
interface ScheduleApi {

    /** Базовый URL («https://www.kstu.ru») — для диагностики и кэша. */
    val baseUrl: String

    /** Зона стенка-времени сервера (см. Institution.zoneId). */
    val zoneId: ZoneId

    /** Список групп; [year] — учебный год «YYYY-YYYY», без него — текущий. */
    suspend fun groups(year: String? = null): List<UniGroup>

    /** Список преподавателей; [year] — учебный год «YYYY-YYYY». */
    suspend fun teachers(year: String? = null): List<UniTeacher>

    /** Учебные годы («2026-2027», …). Не используется движком (справочно). */
    suspend fun years(): List<String>

    /**
     * Записи расписания цели (группа/преподаватель).
     * [sdate] == null → весь семестр одним ответом; иначе — неделя (пн–вс),
     * содержащая дату.
     */
    suspend fun rasp(target: Target, sdate: LocalDate?): List<UniRaspItem>

    /** Границы семестра (minDate/maxDate) и все даты с занятиями. */
    suspend fun raspDates(target: Target): UniDatesData

    companion object {
        /**
         * Браузероподобный User-Agent с версией приложения (DATA-16): серверы
         * вузов отдают мобильные версии страниц и режут ботов по пустому UA.
         */
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android) UniAutoAlarm/0.28.0"

        /** SEC-4: максимум тела ответа (HTML-сетки недели ~60 КБ — запас ×64). */
        const val MAX_BODY_BYTES = 5L * 1024 * 1024

        /** DATA-17: объём HTTP-кэша OkHttp. */
        const val MAX_CACHE_BYTES = 5L * 1024 * 1024

        /** Зона стенка-времени по умолчанию (МСК) — для golden-тестов парсера. */
        val DEFAULT_ZONE: ZoneId = ZoneId.of("Europe/Moscow")
    }
}
