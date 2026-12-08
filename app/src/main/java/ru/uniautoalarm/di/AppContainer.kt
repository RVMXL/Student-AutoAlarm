package ru.uniautoalarm.di

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import ru.uniautoalarm.alarm.AlarmGateway
import ru.uniautoalarm.alarm.InAppAlarmScheduler
import ru.uniautoalarm.alarm.StockAlarmSetter
import ru.uniautoalarm.data.db.AppDatabase
import ru.uniautoalarm.data.model.Institutions
import ru.uniautoalarm.data.model.InstitutionKind
import ru.uniautoalarm.data.remote.KnituScheduleApi
import ru.uniautoalarm.data.remote.ScheduleApi
import ru.uniautoalarm.data.remote.UniScheduleApi
import ru.uniautoalarm.data.repository.ScheduleRepository
import ru.uniautoalarm.data.repository.SettingsRepository
import ru.uniautoalarm.domain.AlarmPlanner

/** Ручной DI: один контейнер зависимостей на процесс, живёт в AutoAlarmApp. */
class AppContainer(context: Context) {

    /** Application-контекст: для планировщиков/репозиториев вне экранов. */
    val appContext: Context = context.applicationContext

    /** Глобальный scope движка: переживает экраны, ошибка одного ребёнка не роняет остальных. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val database by lazy { AppDatabase.getInstance(context) }
    val settings by lazy { SettingsRepository(context) }

    /**
     * Клиенты API по учебным заведениям (0.26.0): один OkHttp-клиент с HTTP-кэшем
     * на заведение (DATA-17), лениво по требованию. Заведение меняется в мастере
     * настройки — клиенты накапливаются по одному на выбранное заведение (их немного).
     * 0.28.0: платформа заведения ([Institution.kind]) выбирает клиента —
     * WebApp-JSON ([UniScheduleApi]) или HTML-таблицы КНИТУ ([KnituScheduleApi]).
     */
    private val apiCache = ConcurrentHashMap<String, ScheduleApi>()

    /** Клиент API расписания для [institutionId] (null/неизвестно — заведение по умолчанию). */
    fun apiFor(institutionId: String?): ScheduleApi {
        val inst = Institutions.byId(institutionId)
        return apiCache.computeIfAbsent(inst.id) {
            when (inst.kind) {
                InstitutionKind.WEBAPP -> UniScheduleApi(File(appContext.cacheDir, "http"), inst.baseUrl, inst.zoneId)
                InstitutionKind.KNITU -> KnituScheduleApi(File(appContext.cacheDir, "http"), inst.baseUrl, inst.zoneId)
            }
        }
    }

    // appContext нужен репозиторию для уведомления «проверьте группу» (DATA-1)
    val scheduleRepository by lazy {
        ScheduleRepository(
            db = database,
            apiFor = { id -> apiFor(id) },
            settings = settings,
            appScope = appScope,
            appContext = appContext
        )
    }
    val planner by lazy { AlarmPlanner(settings, scheduleRepository, database.customEventDao(), database.exceptionDao()) }
    val stockAlarms by lazy { StockAlarmSetter(context.applicationContext, planner, settings) }
    val inAppAlarms by lazy { InAppAlarmScheduler(appContext) }

    /** Единая точка постановки/снятия: маршрутизирует по Settings.alarmTarget (0.7.0). */
    val alarm by lazy { AlarmGateway(appContext, settings, stockAlarms, inAppAlarms, planner) }
}
