package ru.uniautoalarm.ui.setup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import ru.uniautoalarm.R
import ru.uniautoalarm.alarm.NightlyScheduler
import ru.uniautoalarm.data.model.Institution
import ru.uniautoalarm.data.model.Institutions
import ru.uniautoalarm.data.model.Target
import ru.uniautoalarm.data.model.TargetType
import ru.uniautoalarm.data.remote.UniGroup
import ru.uniautoalarm.data.remote.UniTeacher
import ru.uniautoalarm.di.AppContainer
import ru.uniautoalarm.ui.common.LocaleHelper
import ru.uniautoalarm.ui.common.OffsetBounds

/**
 * ViewModel мастера первичной настройки: учебное заведение (0.26.0) → роль →
 * загрузка справочников расписания выбранного заведения → выбор группы/преподавателя →
 * смещение подъёма → сохранение настроек.
 *
 * Сеть выполняется в Dispatchers.IO внутри UniScheduleApi; здесь только оркестрация состояний.
 */
class SetupViewModel(private val container: AppContainer) : ViewModel() {

    // UI-17 (0.11.0): наружу — только read-only StateFlow; экран больше НЕ пишет в
    // MutableStateFlow VM (единственные точки записи — функции [pickRole]/[setQuery]).

    /** Шаг «Учебное заведение» (0.26.0): выбранное заведение; до выбора — null. */
    private val _institution = MutableStateFlow<Institution?>(null)
    val institution: StateFlow<Institution?> = _institution.asStateFlow()

    /** Шаг «Учебное заведение»: выбор из экрана. Заведение сменилось — прежние справочники чужие. */
    fun pickInstitution(inst: Institution) {
        if (_institution.value?.id == inst.id) return
        _institution.value = inst
        listsLoadedFor = null
        _groups.value = emptyList()
        _teachers.value = emptyList()
        _query.value = ""
        _error.value = null
        _selectedTarget.value = null
        // 0.28.0: у заведения может не быть открытого списка преподавателей
        // (КНИТУ) — сохранённая/выбранная роль «Преподаватель» бессмысленна,
        // сбрасываем, чтобы шаг поиска не открылся с пустым справочником
        if (!inst.hasTeachers && _role.value == TargetType.TEACHER) {
            _role.value = null
        }
    }

    /** Шаг «Роль»: выбранная роль (студент/преподаватель); до выбора — null. */
    private val _role = MutableStateFlow<TargetType?>(null)
    val role: StateFlow<TargetType?> = _role.asStateFlow()

    /** Шаг «Роль»: выбор роли из экрана (единственная внешняя точка записи роли). */
    fun pickRole(type: TargetType) {
        _role.value = type
    }

    /** Поисковый запрос на шаге поиска (фильтрация списка по подстроке имени). */
    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    /** Поисковый запрос из экрана (единственная внешняя точка записи). */
    fun setQuery(q: String) {
        _query.value = q
    }

    /** Идёт загрузка справочника. */
    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    /** Человекочитаемая ошибка загрузки (null — ошибки нет). */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** Шаг «Подъём»: за сколько минут до первой пары будить (дефолт 90). */
    private val _offsetMinutes = MutableStateFlow(DEFAULT_OFFSET_MINUTES)
    val offsetMinutes: StateFlow<Int> = _offsetMinutes.asStateFlow()

    private val _groups = MutableStateFlow<List<UniGroup>>(emptyList())
    val groups: StateFlow<List<UniGroup>> = _groups.asStateFlow()

    private val _teachers = MutableStateFlow<List<UniTeacher>>(emptyList())
    val teachers: StateFlow<List<UniTeacher>> = _teachers.asStateFlow()

    /** Для какого заведения справочники уже загружены (смена заведения сбрасывает). */
    private var listsLoadedFor: String? = null

    /** Выбранная цель (группа или преподаватель) — обязательна для завершения. */
    private val _selectedTarget = MutableStateFlow<Target?>(null)
    val selectedTarget: StateFlow<Target?> = _selectedTarget.asStateFlow()

    /** Защита от двойного тапа по «Готово». */
    private var completing = false

    init {
        // Повторный запуск мастера (кнопка «Сменить» в настройках): подтягиваем прежнее
        // смещение подъёма, чтобы «Готово» не сбрасывало его на дефолт.
        viewModelScope.launch {
            restoreSavedOffset()
        }
    }

    private suspend fun restoreSavedOffset() {
        val saved = container.settings.current().wakeOffsetMinutes
        _offsetMinutes.value = saved.coerceIn(MIN_OFFSET_MINUTES, MAX_OFFSET_MINUTES)
    }

    /**
     * Подготовка к (повторному) входу в мастер — вызывается из SetupScreen при каждой
     * композиции (UI-1). VM живёт в ViewModelStore активити ВСЮ сессию: после первого
     * завершения completing остался true, и повторный мастер («Сменить группу»)
     * наследовал мёртвый флаг — кнопка «Готово» была тихим no-op до смерти процесса.
     * Сбрасываем ход мастера и заново подтягиваем сохранённые настройки: при повторном
     * входе заведение предвыбрано из настроек (можно сменить), при первом запуске
     * (настроек нет) — заведение не выбрано, мастер попросит выбрать (0.26.0).
     */
    fun prepareForRerun() {
        completing = false
        _role.value = null
        _query.value = ""
        _error.value = null
        _loading.value = false
        _selectedTarget.value = null
        listsLoadedFor = null
        _groups.value = emptyList()
        _teachers.value = emptyList()
        viewModelScope.launch {
            val saved = container.settings.current()
            _offsetMinutes.value = saved.wakeOffsetMinutes.coerceIn(MIN_OFFSET_MINUTES, MAX_OFFSET_MINUTES)
            _institution.value = saved.institutionId?.let { Institutions.byId(it) }
        }
    }

    /**
     * Загрузить справочник для [role] ВЫБРАННОГО заведения (вызов перезаписывает this.role).
     * Повторный вызов при уже загруженном/грузящемся списке того же заведения — no-op,
     * поэтому безопасен и из LaunchedEffect, и из кнопки «Повторить».
     * Заведение выбирается шагом раньше, поэтому к этому шагу оно обязано быть выбрано.
     */
    fun loadLists(role: TargetType) {
        _role.value = role
        val inst = _institution.value ?: return
        if (_loading.value) return
        val alreadyLoaded = when (role) {
            TargetType.STUDENT -> _groups.value.isNotEmpty()
            TargetType.TEACHER -> _teachers.value.isNotEmpty()
        }
        if (alreadyLoaded && listsLoadedFor == inst.id) return

        viewModelScope.launch {
            _loading.value = true
            _error.value = null
            try {
                val api = container.apiFor(inst.id)
                when (role) {
                    TargetType.STUDENT -> _groups.value = api.groups()
                    TargetType.TEACHER -> _teachers.value = api.teachers()
                }
                listsLoadedFor = inst.id
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value =
                    LocaleHelper.string(container.appContext, R.string.setup_load_failed) + " " +
                    LocaleHelper.string(container.appContext, R.string.setup_check_internet)
            } finally {
                _loading.value = false
            }
        }
    }

    /** Шаг поиска: выбор группы (студент). */
    fun selectGroup(group: UniGroup) {
        _selectedTarget.value = Target(
            TargetType.STUDENT, group.id, group.name,
            _institution.value?.id ?: Institutions.DEFAULT_ID
        )
    }

    /** Шаг поиска: выбор преподавателя. */
    fun selectTeacher(teacher: UniTeacher) {
        _selectedTarget.value = Target(
            TargetType.TEACHER, teacher.id, teacher.name,
            _institution.value?.id ?: Institutions.DEFAULT_ID
        )
    }

    /** Шаг «Подъём»: смещение в минутах (защищаем диапазоном слайдера). */
    fun setOffset(minutes: Int) {
        _offsetMinutes.value = minutes.coerceIn(MIN_OFFSET_MINUTES, MAX_OFFSET_MINUTES)
    }

    /**
     * Завершить настройку. Заведение и цель обязательны: без них — no-op.
     * Порядок: заведение + цель в настройки → setupComplete/wakeOffset/autoAlarmEnabled →
     * в scope движка: неделя на ближайшие дни → будильник на ближайшее утро сразу
     * (не дожидаясь ночного тика 00:05) → ночной планировщик → полный семестр;
     * UI сеть не ждёт → onDone().
     *
     * UI-7: записи DataStore обёрнуты в try/catch — IOException больше не роняет
     * мастер; при сбое completing сбрасывается (можно нажать «Готово» снова).
     */
    fun completeSetup(onDone: () -> Unit) {
        if (completing) return
        val inst = _institution.value ?: return
        val target = _selectedTarget.value ?: return
        completing = true
        viewModelScope.launch {
            try {
                val offset = _offsetMinutes.value
                container.settings.applyTarget(target.type, target.id, target.name, inst.id)
                container.settings.update {
                    it.copy(
                        setupComplete = true,
                        wakeOffsetMinutes = offset,
                        autoAlarmEnabled = true
                    )
                }
                container.appScope.launch {
                    // неделя на ближайшие дни — чтобы сразу поставить будильник на ближайшее утро
                    runCatching { container.scheduleRepository.refreshWeek(target, LocalDate.now()) }
                    runCatching { container.scheduleRepository.refreshWeek(target, LocalDate.now().plusDays(1)) }
                    // будильник сразу после онбординга, не дожидаясь ночного тика 00:05
                    runCatching { container.alarm.setNextUpcoming() }
                    NightlyScheduler.scheduleNext(container.appContext)
                    // полный семестр — фоном, без блокировки онбординга
                    runCatching { container.scheduleRepository.refreshFull(target) }
                }
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // сбой записи настроек — не оставляем мастера «замёршим»: кнопка снова работает
                completing = false
            }
        }
    }

    companion object {
        const val DEFAULT_OFFSET_MINUTES = 90

        // SET-13 (0.11.0): границы — из единого источника ui.common.OffsetBounds
        const val MIN_OFFSET_MINUTES = OffsetBounds.WAKE_MIN
        const val MAX_OFFSET_MINUTES = OffsetBounds.WAKE_MAX
        const val OFFSET_STEP_MINUTES = OffsetBounds.STEP

        /** Пресеты шага «Подъём» (минуты). */
        val OFFSET_PRESETS = listOf(30, 45, 60, 90, 120)
    }
}
