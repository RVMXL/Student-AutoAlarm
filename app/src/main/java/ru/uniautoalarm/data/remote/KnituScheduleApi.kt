package ru.uniautoalarm.data.remote

import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import ru.uniautoalarm.data.model.Target
import ru.uniautoalarm.data.model.TargetType

/**
 * Клиент расписания КНИТУ (kstu.ru, 0.28.0) — вторая платформа после WebApp
 * ([UniScheduleApi]): открытого JSON-API у вуза нет, расписание публикуется
 * HTML-таблицами JSP-страниц, поэтому клиент ходит по страницам и парсит разметку.
 *
 * Структура (проверена живьём 2026-12, «1 семестр 2026-2027 учебного года»):
 *  - www_GFgrid.jsp?f=<институт> — список групп института: div-карточки
 *    «onclick=form2.g.value='<id>'» с именем («161-32»), под заголовками КУРС N
 *    (ссылки www_F22grid.jsp?…&k=N) — из них берётся курс;
 *  - www_Ggrid.jsp?d=<дата>&g=<группа> — недельная сетка группы: строка = пара
 *    («1 пара 08:00-09:30»), столбцы = дни недели с ДЕЙСТВИТЕЛЬНЫМИ датами;
 *    чётность (числитель/знаменатель) сервер уже разложил по конкретной неделе —
 *    занятие в ячейке принадлежит именно этой неделе; диапазон в ячейке
 *    («2 ноя - 27 дек») — период действия, для парсинга недели он не нужен;
 *  - www_Pgrid.jsp?d=<дата>&p=<преподаватель> — та же сетка для преподавателя
 *    (в ячейке вместо преподавателя — группа), но открытого СПИСКА преподавателей
 *    на kstu.ru нет (поиск на странице «Расписание преподавателя» отключён) —
 *    teachers() возвращает пустой список;
 *  - www_GEgrid.jsp?g=<группа>&idk=<вид> — консультации/экзамены группы
 *    КОНКРЕТНЫМИ датами (сессия целиком) — включаются в полную синхронизацию
 *    и в недельную (отфильтруются неделей в репозитории), чтобы будильник на
 *    экзамен не терялся при недельном обновлении.
 *
 * Полный семестр ([ScheduleApi.rasp] без sdate): берутся границы семестра из шапки
 * недельной сетки («(<a>01.09.2026</a> - 24.01.2027)») и сетки запрашиваются
 * ПОНЕДЕЛЬНИК ЗА ПОНЕДЕЛЬНИКОМ — чётность разрешает сервер сам, парсинг недели
 * тот же, что у [ScheduleApi.rasp] с датой (отказ одной недели не валит синк).
 *
 * Границы тела ответа и User-Agent — общие с [UniScheduleApi] (SEC-4, DATA-16).
 */
class KnituScheduleApi(
    cacheDir: File? = null,
    override val baseUrl: String = "https://www.kstu.ru",
    override val zoneId: ZoneId = ScheduleApi.DEFAULT_ZONE,
) : ScheduleApi {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .apply { if (cacheDir != null) cache(Cache(cacheDir, ScheduleApi.MAX_CACHE_BYTES)) }
        .build()

    /** Справочник групп в памяти: список стабилен в течение дня, экономим ~10 запросов. */
    @Volatile
    private var groupsCache: Pair<Long, List<UniGroup>>? = null

    override suspend fun groups(year: String?): List<UniGroup> = withContext(Dispatchers.IO) {
        val cached = groupsCache
        if (cached != null && System.currentTimeMillis() - cached.first < GROUPS_TTL_MS) {
            cached.second
        } else {
            loadGroups().also { groupsCache = System.currentTimeMillis() to it }
        }
    }

    /**
     * Открытого списка преподавателей на kstu.ru нет: страница «Расписание
     * преподавателя» (www_Pgrid.jsp?p=…) открывается только по прямой ссылке,
     * поиск по ФИО на ней отключён администраторами сайта. Расписание преподавателя
     * парсится корректно, если известен его p=<id> — но выбрать его в приложении
     * не из чего.
     */
    override suspend fun teachers(year: String?): List<UniTeacher> = emptyList()

    /** Текущий учебный год («2026-2027»); других лет kstu.ru в открытых сетках не помечает. */
    override suspend fun years(): List<String> = listOf(currentAcademicYear())

    override suspend fun rasp(target: Target, sdate: LocalDate?): List<UniRaspItem> =
        withContext(Dispatchers.IO) {
            if (sdate == null) {
                semesterItems(target)
            } else {
                // Неделя = сетка на понедельник + экзамены (репозиторий отфильтрует
                // их диапазоном недели пн–вс — записи сессии в этой неделе выживают)
                val items = mutableListOf<UniRaspItem>()
                items += parseWeekGrid(fetch(gridUrl(target, sdate)))
                if (target.type == TargetType.STUDENT) {
                    runCatching { items += parseExamGrid(fetch(examUrl(target))) }
                }
                items
            }
        }

    /** Границы семестра — из шапки недельной сетки на текущую дату. */
    override suspend fun raspDates(target: Target): UniDatesData = withContext(Dispatchers.IO) {
        val html = fetch(gridUrl(target, LocalDate.now(zoneId)))
        parseSemesterBounds(html)
            ?.let { (min, max) -> UniDatesData(minDate = min.toString(), maxDate = max.toString()) }
            ?: UniDatesData()
    }

    // --- Составление URL ---

    /** Недельная сетка цели на [date]: группа — www_Ggrid.jsp, преподаватель — www_Pgrid.jsp. */
    private fun gridUrl(target: Target, date: LocalDate): String = when (target.type) {
        TargetType.STUDENT -> buildUrl("/www_Ggrid.jsp", "d" to date.toString(), "g" to target.id.toString())
        TargetType.TEACHER -> buildUrl("/www_Pgrid.jsp", "d" to date.toString(), "p" to target.id.toString())
    }

    /** Сетка консультаций/экзаменов группы (вид 55952 «экзамены» с главной страницы). */
    private fun examUrl(target: Target): String {
        check(target.type == TargetType.STUDENT)
        return buildUrl("/www_GEgrid.jsp", "g" to target.id.toString(), "idk" to EXAM_KIND_ID)
    }

    private fun buildUrl(path: String, vararg params: Pair<String, String>): String {
        val builder = (baseUrl + path).toHttpUrl().newBuilder()
        for ((name, value) in params) builder.addQueryParameter(name, value)
        return builder.toString()
    }

    // --- Полный семестр: неделя за неделей ---

    /**
     * Весь семестр: границы из шапки → сетки всех понедельников по порядку.
     * Отказ одной недели (глюк сервера, обрыв) не валит синк — неделя просто
     * пропадает из кэша до следующего недельного обновления; полный отказ
     * (нет ни одной недели) — исключение, кэш репозитория не трогается (DATA-1).
     */
    private suspend fun semesterItems(target: Target): List<UniRaspItem> {
        val anchor = LocalDate.now(zoneId)
        val anchorHtml = fetch(gridUrl(target, anchor))
        val anchorWeek = parseWeekGrid(anchorHtml)
        val bounds = parseSemesterBounds(anchorHtml)
            ?: (anchor.minusMonths(1) to anchor.plusMonths(5))

        val items = mutableListOf<UniRaspItem>()
        items += anchorWeek
        val anchorMonday = anchor.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
        var monday = bounds.first.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
        val lastMonday = bounds.second.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
        var weeks = 0
        while (!monday.isAfter(lastMonday) && weeks < MAX_SEMESTER_WEEKS) {
            if (monday != anchorMonday) {
                runCatching { items += parseWeekGrid(fetch(gridUrl(target, monday))) }
            }
            monday = monday.plusWeeks(1)
            weeks++
        }
        if (target.type == TargetType.STUDENT) {
            runCatching { items += parseExamGrid(fetch(examUrl(target))) }
        }
        if (items.isEmpty()) {
            throw UniScheduleApiException("Семестр КНИТУ пуст: ни одна недельная сетка не распознана")
        }
        return items
    }

    // --- Парсинг HTML ---

    /**
     * Недельная сетка → записи расписания. Возвращает пустой список, если сетки
     * на странице нет («Расписания не нашлось» — штатно для недель без занятий).
     */
    internal fun parseWeekGrid(html: String): List<UniRaspItem> {
        val days = parseDayHeaders(html)
        if (days.isEmpty()) return emptyList()
        val items = mutableListOf<UniRaspItem>()
        for (row in SLOT_ROW.findAll(html)) {
            val (num, tStart, tEnd, cellsHtml) = row.destructured
            val start = runCatching { LocalTime.parse(tStart) }.getOrNull() ?: continue
            val end = runCatching { LocalTime.parse(tEnd) }.getOrDefault(start)
            // Ячейка 0 — сама пара («N пара HH:MM-HH:MM»), уже съедена SLOT_ROW;
            // дальше — дни недели по порядку
            val cells = CELL_DIV.findAll(cellsHtml)
                .map { it.groupValues[1] }
                .toList()
            cells.forEachIndexed { index, cellHtml ->
                val day = days.getOrNull(index) ?: return@forEachIndexed
                parseCellChunks(cellHtml).forEach { chunk ->
                    items += chunk.toItem(day, start, end, num.toIntOrNull())
                }
            }
        }
        // Страница дублирует сетку мобильной версткой — снимаем возможные дубли
        return items.distinctBy {
            Triple(it.startDateTime to it.startTime, it.subject to it.room, it.group)
        }
    }

    /**
     * Даты дней недели из шапки сетки («07.12.2026 ПОНЕДЕЛЬНИК …»). Шапка
     * дублируется мобильной версткой — берём первые уникальные даты (до 7 дней);
     * порядок совпадает с порядком столбцов строк-пар.
     */
    private fun parseDayHeaders(html: String): List<LocalDate> {
        val out = mutableListOf<LocalDate>()
        for (m in DAY_HEADER.findAll(html)) {
            val date = runCatching { parseDottedDate(m.groupValues[1]) }.getOrNull() ?: continue
            if (date in out) break // вторая копия шапки началась
            out += date
            if (out.size >= 7) break
        }
        return out
    }

    /**
     * Ячейка дня → под-занятия. Ячейка может содержать НЕСКОЛЬКО занятий
     * (подгруппы: «<b>И3-272,273 (37)</b><br/>Промышленная экология (ЛР)<br>2 ноя - 27 дек<br>…»):
     * каждый <b>аудитория</b> открывает новый блок. Строки после аудитории:
     * дисциплина (тип пары в скобках в конце), диапазон действия (пропускаем),
     * преподаватели-ссылки (сетка группы) или группа (сетка преподавателя).
     */
    internal fun parseCellChunks(cellHtml: String): List<CellChunk> {
        val chunks = mutableListOf<CellChunk>()
        for (m in CHUNK.findAll(cellHtml)) {
            val room = cleanText(m.groupValues[1])
            val rest = m.groupValues[2]
            // Преподаватели — ссылки: текст ссылки не должен попасть в «строки»
            // ячейки (иначе ФИО прилипает подписью группы в сетке преподавателя)
            val restNoLinks = TEACHER_LINK.replace(rest, "")
            val teachers = TEACHER_LINK.findAll(rest)
                .map { cleanText(it.groupValues[1]) }
                .filter { it.isNotBlank() }
                .joinToString(", ")
            val lines = cleanText(restNoLinks).split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            val subject = lines.firstOrNull { !RANGE_LINE.matches(it) } ?: ""
            if (subject.isBlank()) continue // пустая ячейка («<b></b><br/><br>»)
            // остаток после дисциплины и диапазона — подпись (группа в сетке преподавателя)
            val label = lines.filter { it != subject && !RANGE_LINE.matches(it) }
                .firstOrNull()
            chunks += CellChunk(room, subject, teachers, label)
        }
        return chunks
    }

    private fun CellChunk.toItem(day: LocalDate, start: LocalTime, end: LocalTime, num: Int?): UniRaspItem =
        UniRaspItem(
            startDateTime = "${day}T$start",
            endDateTime = "${day}T$end",
            startTime = start.toString(),
            endTime = end.toString(),
            subject = subject,
            teacher = teacher.takeIf { it.isNotBlank() },
            room = room.takeIf { it.isNotBlank() },
            dayName = null,
            isReplacement = false,
            group = label?.takeIf { it.isNotBlank() },
            topic = null,
            lessonNumber = num
        )

    /**
     * Границы семестра из шапки сетки: «(<a …>01.09.2026</a>  - 24.01.2027)».
     * null — шапки нет (страница «Расписания не нашлось»).
     */
    internal fun parseSemesterBounds(html: String): Pair<LocalDate, LocalDate>? {
        val m = SEMESTER_BOUNDS.find(html) ?: return null
        val min = runCatching { parseDottedDate(m.groupValues[1]) }.getOrNull() ?: return null
        val max = runCatching { parseDottedDate(m.groupValues[2]) }.getOrNull() ?: return null
        return if (max.isBefore(min)) null else min to max
    }

    /** Справочник групп: институты главной страницы → страницы институтов → карточки групп. */
    private suspend fun loadGroups(): List<UniGroup> = withContext(Dispatchers.IO) {
        val base = fetch(buildUrl("/www_GFgrid.jsp"))
        val faculties = parseFaculties(base).toMutableList()
        // Полный список институтов шире главной страницы (филиалы есть только в
        // селекте недельной сетки www_F22grid.jsp) — дополняем из него (не критично)
        runCatching {
            val f22 = fetch(buildUrl("/www_F22grid.jsp", "d" to LocalDate.now(zoneId).toString(), "f" to "210", "l" to "40420", "t" to "20773", "k" to "1"))
            for ((id, name) in parseFacultyOptions(f22)) {
                if (faculties.none { it.first == id }) faculties += id to name
            }
        }
        if (faculties.isEmpty()) throw UniScheduleApiException("Список институтов КНИТУ пуст")
        val groups = mutableListOf<UniGroup>()
        for ((facultyId, facultyName) in faculties) {
            runCatching {
                val html = fetch(buildUrl("/www_GFgrid.jsp", "f" to facultyId))
                groups += parseGroups(html, facultyName)
            }
        }
        if (groups.isEmpty()) throw UniScheduleApiException("Список групп КНИТУ пуст")
        groups
    }

    /** Институты главной страницы: «<b>ИХТИ</b>&nbsp; Инженерный …» → (210, «ИХТИ»). */
    internal fun parseFaculties(html: String): List<Pair<String, String>> =
        FACULTY_DIV.findAll(html).mapNotNull { m ->
            val id = m.groupValues[1]
            val text = cleanText(m.groupValues[2]).split(' ').firstOrNull { it.isNotBlank() }
            if (id.isBlank() || text.isNullOrBlank()) null else id to text
        }.toList()

    /** Институты из селекта недельной сетки (полные названия — без аббревиатур). */
    internal fun parseFacultyOptions(html: String): List<Pair<String, String>> {
        val select = FACULTY_SELECT.find(html)?.groupValues?.get(1) ?: return emptyList()
        return FACULTY_OPTION.findAll(select).mapNotNull { m ->
            val id = m.groupValues[1]
            val name = cleanText(m.groupValues[2])
            if (id == "0" || name.isBlank()) null else id to name
        }.toList()
    }

    /**
     * Группы страницы института. Курс берётся из заголовков КУРС N, под которыми
     * идут карточки групп (ссылки www_F22grid.jsp?…&k=N); сами карточки —
     * «onclick=form2.g.value='<id>'» с именем («161-32»).
     */
    internal fun parseGroups(html: String, facultyName: String): List<UniGroup> {
        val out = mutableListOf<UniGroup>()
        var kurs = 0
        for (m in SECTION_OR_GROUP.findAll(html)) {
            val kursGroup = m.groups[1]
            val idGroup = m.groups[2]
            if (kursGroup != null) {
                kurs = kursGroup.value.toIntOrNull() ?: 0
            } else if (idGroup != null) {
                val id = idGroup.value.toIntOrNull() ?: continue
                val name = m.groupValues[3].trim()
                if (name.isBlank()) continue
                out += UniGroup(
                    id = id,
                    name = name,
                    kurs = kurs.takeIf { it > 0 },
                    facul = facultyName.takeIf { it.isNotBlank() },
                    yearName = null
                )
            }
        }
        return out
    }

    /** Консультации/экзамены группы конкретными датами: строка = 6 колонок-дивов. */
    internal fun parseExamGrid(html: String): List<UniRaspItem> {
        val items = mutableListOf<UniRaspItem>()
        for (row in TR_ROW.findAll(html)) {
            val cells = EXAM_ROW.findAll(row.groupValues[1]).map { cleanText(it.groupValues[1]) }.toList()
            if (cells.size < 4) continue
            val date = DATE_STRICT.find(cells[0])?.value?.let { runCatching { parseDottedDate(it) }.getOrNull() } ?: continue
            val (tStart, tEnd) = TIME_RANGE.find(cells[1])?.destructured ?: continue
            val start = runCatching { LocalTime.parse(tStart) }.getOrNull() ?: continue
            val end = runCatching { LocalTime.parse(tEnd) }.getOrDefault(start)
            val subject = cells[2]
            if (subject.isBlank()) continue
            // вид («Консультация», «Экзамен») — в скобках, как тип пары в недельной сетке
            val kind = cells[3].ifBlank { null }
            val teacher = cells.getOrNull(4)?.takeIf { it.isNotBlank() }
            val room = cells.getOrNull(5)?.takeIf { it.isNotBlank() }
            items += UniRaspItem(
                startDateTime = "${date}T$start",
                endDateTime = "${date}T$end",
                startTime = start.toString(),
                endTime = end.toString(),
                subject = if (kind != null) "$subject ($kind)" else subject,
                teacher = teacher,
                room = room,
                dayName = null,
                isReplacement = false,
                group = null,
                topic = null,
                lessonNumber = null
            )
        }
        return items
    }

    // --- Вспомогательное ---

    /** GET с браузероподобным User-Agent; лимит тела (SEC-4); use() закрывает Response. */
    private fun fetch(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ScheduleApi.USER_AGENT)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw UniScheduleApiException("HTTP ${response.code} ${response.message}")
            val declared = response.body?.contentLength() ?: -1L
            if (declared > ScheduleApi.MAX_BODY_BYTES) {
                throw UniScheduleApiException("Response too large: $declared bytes")
            }
            // Технические тексты здесь на английском: попадают в снекбар при любом языке интерфейса
            val bytes = response.body?.source()?.readByteArray()
                ?: throw UniScheduleApiException("Empty response from server")
            if (bytes.size > ScheduleApi.MAX_BODY_BYTES) {
                throw UniScheduleApiException("Response too large: ${bytes.size} bytes")
            }
            return String(bytes, Charsets.UTF_8)
        }
    }

    /** Текст без разметки: <br> → перевод строки, теги прочь, &nbsp;/&amp; прочь. */
    private fun cleanText(html: String): String = html
        .replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(Regex("<[^>]+>"), "")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace('\u00A0', ' ')

    /** «2026-12-08» → «2026-2027» (учебный год начинается с августа... сентября). */
    private fun currentAcademicYear(): String {
        val today = LocalDate.now(zoneId)
        val startYear = if (today.monthValue >= 8) today.year else today.year - 1
        return "$startYear-${startYear + 1}"
    }

    private fun parseDottedDate(raw: String): LocalDate {
        val parts = raw.split('.')
        require(parts.size == 3)
        return LocalDate.of(parts[2].toInt(), parts[1].toInt(), parts[0].toInt())
    }

    /** Под-занятие ячейки: аудитория + дисциплина (+ преподаватели / группа). */
    internal data class CellChunk(
        val room: String,
        val subject: String,
        val teacher: String,
        val label: String?
    )

    companion object {
        /** Вид «экзамены» с главной страницы расписания (селект v). */
        private const val EXAM_KIND_ID = "55952"

        /** TTL справочника групп в памяти (список стабилен в течение дня). */
        private const val GROUPS_TTL_MS = 6L * 60 * 60 * 1000

        /** Предохранитель полной синхронизации: максимум недель на семестр. */
        private const val MAX_SEMESTER_WEEKS = 30

        // --- Разметка kstu.ru (JSP-шаблон стабилен годами; страницы дублируются
        // --- мобильной версткой — см. комментарии у соответствующих парсеров) ---

        /** Институт на главной: div с onclick form3.f.value='…' (заголовок «Получаем список групп»). */
        private val FACULTY_DIV = Regex(
            """<div[^>]*onclick="document\.form3\.f\.value='(\d+)';[^"]*"[^>]*>(.*?)</div>""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )

        /** Селект институтов на недельной сетке (точечно name="f" — рядом селекты курса/формы). */
        private val FACULTY_SELECT = Regex(
            """<select[^>]*name="f"[^>]*>(.*?)</select>""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )

        /** Опция селекта: <option value="210"> Инженерный химико-технологический институт </option>. */
        private val FACULTY_OPTION = Regex("""<option value="(\d+)"[^>]*>([^<]+)</option>""")

        /** Заголовок «КУРС N» (курс) ИЛИ карточка группы (id + имя) — одна альтернатива для порядка. */
        private val SECTION_OR_GROUP = Regex(
            """href="www_F22grid\.jsp\?[^"]*?k=(\d+)[^"]*"[^>]*>\s*КУРС""" +
                """|onclick="form2\.action='www_Ggrid\.jsp';\s*document\.form2\.g\.value='(\d+)';[^"]*"[^>]*>\s*([^<]*?)\s*</div>"""
        )

        /** Дата дня в шапке сетки: «07.12.2026&nbsp;<font size=-1> ПОНЕДЕЛЬНИК</font>». */
        private val DAY_HEADER = Regex("""(\d{2}\.\d{2}\.\d{4})&nbsp;\s*<font size=-1>\s*([А-ЯЁ ]+)\s*</font>""")

        /**
         * Строка-пара ДЕСКТОПНОЙ сетки: «<td width="100"><div class="col-12">1 пара<br>
         * 08:00-09:30</div></td>…до </tr>». Мобильная копия без width="100" не матчится.
         */
        private val SLOT_ROW = Regex(
            """<td width="100">\s*<div class="col-12">\s*(\d+)\s*пара<br>\s*(\d{1,2}:\d{2})-(\d{1,2}:\d{2})\s*</div>\s*</td>(.*?)</tr>""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )

        /** Ячейка дня: <td …><div …>контент</div></td> (без вложенных div в контенте). */
        private val CELL_DIV = Regex(
            """<td[^>]*>\s*<div[^>]*>(.*?)</div>\s*</td>""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )

        /** Под-занятие ячейки: аудитория <b>…</b> и всё до следующей аудитории. */
        private val CHUNK = Regex(
            """<b>([^<]*)</b>(.*?)(?=<b>|$)""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )

        /** Преподаватель в ячейке: ссылка целиком (<a href="/www_Pgrid.jsp?p=…">ФИО</a>) —
         *  матч от <a, иначе после замены останется висячий «<a» в тексте ячейки. */
        private val TEACHER_LINK = Regex("""<a[^>]*href="/www_Pgrid\.jsp\?p=\d+[^"]*"[^>]*>([^<]+)</a>""")

        /** Диапазон действия занятия («2 ноя - 27 дек», «01.09 - 30.12») — не парсится. */
        private val RANGE_LINE = Regex(
            """^\d{1,2}\.\d{2}(\.\d{4})?\s*-\s*\d{1,2}\.\d{2}(\.\d{4})?$""" +
                """|^\d{1,2}\s*[а-яё]+\s*-\s*\d{1,2}\s*[а-яё]+$"""
        )

        /** Границы семестра в шапке: «(<a …>01.09.2026</a>  - 24.01.2027)». */
        private val SEMESTER_BOUNDS = Regex("""<a[^>]*>(\d{2}\.\d{2}\.\d{4})</a>\s*-\s*(\d{2}\.\d{2}\.\d{4})""")

        /** Строка таблицы экзаменов <tr><td>…</td></tr> (внутри — колонки-дивы). */
        private val TR_ROW = Regex("""<tr><td>(.*?)</td></tr>""", setOf(RegexOption.DOT_MATCHES_ALL))

        /** Колонка строки экзамена: Дата / Время / Дисциплина / Вид / Преподаватель / Аудитория. */
        private val EXAM_ROW = Regex(
            """<div class="col-(?:6|12) col-md-2 my_td">(.*?)</div>""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )

        /** Дата строго dd.MM.yyyy (для колонки «Дата» строки экзамена). */
        private val DATE_STRICT = Regex("""\d{2}\.\d{2}\.\d{4}""")

        /** Время «10:00-11:00» (колонка «Время» строки экзамена). */
        private val TIME_RANGE = Regex("""(\d{1,2}:\d{2})\s*-\s*(\d{1,2}:\d{2})""")
    }
}
