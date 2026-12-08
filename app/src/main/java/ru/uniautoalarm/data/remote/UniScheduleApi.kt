package ru.uniautoalarm.data.remote

import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.*
import kotlinx.serialization.json.*
import okhttp3.Cache
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import ru.uniautoalarm.data.model.Target
import ru.uniautoalarm.data.model.TargetType

/** Ошибка API расписания: HTTP не 2xx либо state != 1 (сервер присылает ошибки с HTTP 200). */
class UniScheduleApiException(message: String) : Exception(message)

/**
 * Клиент открытого JSON-API расписания учебного заведения (платформа WebApp):
 * контракт одинаков у всех изначально поддержанных заведений (см. Institutions),
 * различаются только базовый URL и зона стенка-времени сервера.
 * Все запросы — синхронный OkHttp внутри withContext(Dispatchers.IO);
 * поля ответов на русском.
 *
 * 0.10.0: HTTP-кэш OkHttp (DATA-17 — повторные запросы ночного графика дешевле);
 * лимит тела ответа (SEC-4 — враждебный/побитый сервер больше не может уложить
 * приложение OOM'ом).
 * 0.26.0: базовый URL и зона времени — параметры учебного заведения (обобщение
 * DATA-13): сервер пишет стенка-время БЕЗ смещения в СВОЕЙ зоне (для большинства —
 * МСК, у ГАГУ/СибАДИ — местная), момент привязывается к ней и переводится
 * в системную зону.
 * 0.28.0: реализует [ScheduleApi] — контракт выделен в интерфейс ради второго
 * клиента другой платформы (КНИТУ, HTML-таблицы kstu.ru).
 */
class UniScheduleApi(
    cacheDir: File? = null,
    /** Базовый URL API учебного заведения («https://kabinet.<вуз>.ru»). */
    override val baseUrl: String,
    /** Зона стенка-времени сервера (см. Institution.zoneId). */
    override val zoneId: ZoneId,
) : ScheduleApi {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .apply { if (cacheDir != null) cache(Cache(cacheDir, MAX_CACHE_BYTES)) }
        .build()

    private val json = JSON

    /** Список групп; [year] — учебный год «YYYY-YYYY», без него — текущий. */
    override suspend fun groups(year: String?): List<UniGroup> = withContext(Dispatchers.IO) {
        val raw = fetch(buildUrl("/api/raspGrouplist", "year" to year))
        val env = json.decodeFromString<UniListEnvelope<UniGroup>>(raw)
        requireState(env.state, env.msg)
        env.data
    }

    /** Список преподавателей; [year] — учебный год «YYYY-YYYY». */
    override suspend fun teachers(year: String?): List<UniTeacher> = withContext(Dispatchers.IO) {
        val raw = fetch(buildUrl("/api/raspTeacherlist", "year" to year))
        val env = json.decodeFromString<UniListEnvelope<UniTeacher>>(raw)
        requireState(env.state, env.msg)
        env.data
    }

    /** Учебные годы («2026-2027», …). Эндпоинт отдаёт «голый» массив — поддержим и конверт. */
    override suspend fun years(): List<String> = withContext(Dispatchers.IO) {
        val raw = fetch(buildUrl("/api/Rasp/ListYears"))
        parseYears(raw)
    }

    /**
     * Записи расписания цели (группа/преподаватель).
     * [sdate] == null → весь семестр одним ответом; иначе — неделя (пн–вс), содержащая дату.
     */
    override suspend fun rasp(target: Target, sdate: LocalDate?): List<UniRaspItem> = withContext(Dispatchers.IO) {
        val idParam = idQueryParam(target)
        val raw = fetch(buildUrl("/api/Rasp", idParam, "sdate" to sdate?.toString()))
        val env = json.decodeFromString<UniObjectEnvelope<UniRaspData>>(raw)
        requireState(env.state, env.msg)
        env.data?.rasp ?: emptyList()
    }

    /** Границы семестра (minDate/maxDate) и все даты с занятиями. */
    override suspend fun raspDates(target: Target): UniDatesData = withContext(Dispatchers.IO) {
        val raw = fetch(buildUrl("/api/GetRaspDates", idQueryParam(target)))
        val env = json.decodeFromString<UniObjectEnvelope<UniDatesData>>(raw)
        requireState(env.state, env.msg)
        env.data ?: UniDatesData()
    }

    // --- Внутреннее ---

    /** Параметр цели: idGroup для студента/группы, idTeacher для преподавателя. */
    private fun idQueryParam(target: Target): Pair<String, String> = when (target.type) {
        TargetType.STUDENT -> "idGroup" to target.id.toString()
        TargetType.TEACHER -> "idTeacher" to target.id.toString()
    }

    /** GET с браузероподобным User-Agent; use() гарантирует закрытие Response. */
    private fun fetch(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw UniScheduleApiException("HTTP ${response.code} ${response.message}")
            // SEC-4: тело больше лимита — не читаем вовсе (OOM-защита от враждебного сервера)
            val declared = response.body?.contentLength() ?: -1L
            if (declared > MAX_BODY_BYTES) {
                throw UniScheduleApiException("Response too large: $declared bytes")
            }
            // Технические тексты здесь на английском: они попадают в снекбар
            // «Ошибка обновления: …» при ЛЮБОМ языке интерфейса (i18n 0.5.0)
            val bytes = response.body?.source()?.readByteArray()
                ?: throw UniScheduleApiException("Empty response from server")
            if (bytes.size > MAX_BODY_BYTES) {
                throw UniScheduleApiException("Response too large: ${bytes.size} bytes")
            }
            return String(bytes, Charsets.UTF_8)
        }
    }

    private fun buildUrl(path: String, vararg params: Pair<String, String?>): String {
        val builder = (baseUrl + path).toHttpUrl().newBuilder()
        for ((name, value) in params) if (value != null) builder.addQueryParameter(name, value)
        return builder.toString()
    }

    /** Успех = state:1; иначе человекочитаемая ошибка сервера в msg. */
    private fun requireState(state: Int, msg: String?) = Companion.requireState(state, msg)

    companion object {
        // DATA-16 (0.10.0): User-Agent соответствует фактической версии приложения
        // 0.28.0: константы переехали в ScheduleApi (общие с KnituScheduleApi)
        private const val USER_AGENT = ScheduleApi.USER_AGENT

        /** SEC-4: максимум тела ответа (полный семестр ~300 КБ — запас ×16). */
        private const val MAX_BODY_BYTES = ScheduleApi.MAX_BODY_BYTES

        /** DATA-17: объём HTTP-кэша OkHttp. */
        private const val MAX_CACHE_BYTES = ScheduleApi.MAX_CACHE_BYTES

        /** Зона стенка-времени по умолчанию (МСК) — для golden-тестов парсера. */
        private val DEFAULT_ZONE: ZoneId = ScheduleApi.DEFAULT_ZONE

        /** Единая конфигурация JSON — и для сети, и для golden-тестов парсера. */
        internal val JSON = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        /** Успех = state:1; иначе человекочитаемая ошибка сервера в msg. */
        internal fun requireState(state: Int, msg: String?) {
            if (state != 1) throw UniScheduleApiException(msg ?: "Schedule API error (state=$state)")
        }

        /**
         * Парсинг ответа /api/Rasp/ListYears (выделен для golden-тестов).
         * Инстансы платформы отвечают по-разному (проверено 0.27.0):
         * «голый» массив ["2026-2027"], конверт {data:[…]} или объект
         * {"years":[…],"showPreviousYears":…} — поддержаны все три.
         */
        internal fun parseYears(raw: String): List<String> {
            val el = try {
                JSON.parseToJsonElement(raw)
            } catch (e: SerializationException) {
                null
            }
            val arr: JsonArray? = when (el) {
                is JsonArray -> el
                is JsonObject -> when (el["data"]) {
                    is JsonArray -> el["data"]!!.jsonArray
                    else -> el["years"] as? JsonArray
                }
                else -> null
            }
            if (arr != null) return arr.map { it.jsonPrimitive.content }
            val env = JSON.decodeFromString<UniListEnvelope<String>>(raw)
            requireState(env.state, env.msg)
            return env.data
        }

        /**
         * Парсинг ответа /api/Rasp (выделен для golden-тестов, см. UniScheduleApiParseTest).
         * Контракт (живьём проверен, DATA-1): несуществующий idGroup отвечает
         * state:1 + rasp:[] — ШТАТНО, без ошибки; data может быть null.
         * «Пустой ответ ≠ успех-очистка» решается guard'ом в ScheduleRepository.
         */
        internal fun parseRaspResponse(raw: String): List<UniRaspItem> {
            val env = JSON.decodeFromString<UniObjectEnvelope<UniRaspData>>(raw)
            requireState(env.state, env.msg)
            return env.data?.rasp ?: emptyList()
        }

        /**
         * «2026-10-12T08:00:00» → LocalDateTime в СИСТЕМНОЙ зоне; пустая/битая строка → null.
         *
         * DATA-13 (0.10.0), обобщено в 0.26.0: сервер платформы пишет стенка-время
         * БЕЗ смещения в СВОЕЙ зоне ([zone]; по умолчанию — МСК). Раньше строка
         * парсилась как локальная — вне UTC+3 будильник сдвигался на разницу зон.
         * Момент привязывается к зоне сервера и переводится в системную зону.
         */
        fun parseIsoDateTime(raw: String?, zone: ZoneId = DEFAULT_ZONE): LocalDateTime? =
            if (raw.isNullOrBlank()) null
            else try {
                LocalDateTime.parse(raw)
                    .atZone(zone)
                    .withZoneSameInstant(ZoneId.systemDefault())
                    .toLocalDateTime()
            } catch (e: DateTimeParseException) {
                null
            }
    }
}
