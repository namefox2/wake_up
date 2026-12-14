package com.silentlink.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.silentlink.app.DndPrefs
import com.silentlink.app.MainActivity
import com.silentlink.app.manager.AlarmScheduler
import com.silentlink.app.manager.AudioControlManager
import com.silentlink.app.manager.DndManager
import com.silentlink.app.model.VolumeLevel
import com.silentlink.app.repository.FirebaseRepository
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

class SilentLinkService : Service() {

    private val repository = FirebaseRepository()
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        ServiceLogger.log(this, "SERVICE", "코루틴 예외: ${throwable.javaClass.simpleName}: ${throwable.message}")
    }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)
    private lateinit var audioManager: AudioControlManager
    private lateinit var alarmScheduler: AlarmScheduler
    private lateinit var dndManager: DndManager
    private val scheduledAlarmIds = mutableSetOf<String>()
    private var ringerModeReceiver: BroadcastReceiver? = null
    @Volatile private var lastSyncMs = 0L
    private var restoreJob: Job? = null
    @Volatile private var restoreLevel: VolumeLevel? = null
    @Volatile private var myAccessAllowed = true
    @Volatile private var lastKnownAlarms: List<com.silentlink.app.model.RemoteAlarm> = emptyList()
    private val alarmMutex = Mutex()

    private val servicePrefs by lazy {
        getSharedPreferences("silentlink_restore", Context.MODE_PRIVATE)
    }

    companion object {
        const val CHANNEL_ID = "silentlink_service"
        const val NOTIFICATION_ID = 1001
        private const val KEY_RESTORE_LEVEL = "restore_level"
        private const val KEY_RESTORE_AT_MS = "restore_at_ms"
        private const val KEY_LAST_CMD_SENT_AT = "last_cmd_sent_at"

        fun start(context: Context) {
            val intent = Intent(context, SilentLinkService::class.java)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                ServiceLogger.log(context, "SERVICE", "startForegroundService 실패: ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SilentLinkService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Catch any uncaught exception in this process and write it to the debug log
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            ServiceLogger.log(this, "CRASH", "${e.javaClass.simpleName} in ${t.name}: ${e.message}")
            prevHandler?.uncaughtException(t, e)
        }
        ServiceLogger.log(this, "SERVICE", "onCreate [A] 배터리최적화=${ServiceLogger.batteryOptStatus(this)}")
        audioManager = AudioControlManager(this)
        alarmScheduler = AlarmScheduler(this)
        dndManager = DndManager(this)
        ServiceLogger.log(this, "SERVICE", "onCreate [B] 매니저 초기화완료")
        createNotificationChannel()
        ServiceLogger.log(this, "SERVICE", "onCreate [C] 채널 생성완료")
        try {
            // API 34+: specialUse 타입을 명시해야 manifest 선언과 일치
            // API 28-33: 타입 없이 호출 — API 33 이하에서 manifest의 specialUse 선언과
            //   DATA_SYNC 타입 불일치로 startForeground()가 무시되어 5초 후 크래시 발생하는 문제 방지
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
            ServiceLogger.log(this, "SERVICE", "onCreate [D] startForeground 성공")
        } catch (e: Exception) {
            ServiceLogger.log(this, "SERVICE", "onCreate [D] startForeground 실패: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
            return
        }
        startListeningCommands()
        startListeningAlarms()
        startListeningMyAccess()
        startListeningControllers()
        syncActualMuteState()
        registerRingerModeReceiver()
        checkPendingRestore()
        ServiceWatchdogReceiver.schedule(this)
        ServiceLogger.log(this, "SERVICE", "onCreate [E] 완료")
    }

    // START_STICKY: OS가 서비스를 종료해도 자동으로 재시작
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val reason = if (intent == null) "START_STICKY재시작" else "명시적시작"
        ServiceLogger.log(this, "SERVICE", "onStartCommand reason=$reason flags=$flags startId=$startId")
        return START_STICKY
    }

    // Firebase Auth 초기화가 늦어질 수 있으므로 최대 10초 재시도
    private suspend fun awaitUserId(): String? {
        repeat(5) {
            repository.getCurrentUserId()?.let { return it }
            delay(2_000)
        }
        return null
    }

    private fun syncActualMuteState() {
        val now = System.currentTimeMillis()
        if (now - lastSyncMs < 500) return
        lastSyncMs = now
        scope.launch {
            val myUid = repository.getCurrentUserId() ?: awaitUserId() ?: return@launch
            runCatching { repository.updateVolumeStatus(myUid, audioManager.getCurrentVolumeLevel()) }
        }
    }

    private fun registerRingerModeReceiver() {
        ringerModeReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == AudioManager.RINGER_MODE_CHANGED_ACTION) {
                    syncActualMuteState()
                }
            }
        }
        registerReceiver(ringerModeReceiver, IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION))
    }

    private fun startListeningCommands() {
        scope.launch {
            val myUid = awaitUserId() ?: return@launch
            // 인증 완료 직후 현재 볼륨 상태를 Firebase에 확실하게 동기화
            runCatching { repository.updateVolumeStatus(myUid, audioManager.getCurrentVolumeLevel()) }
            var backoffMs = 5_000L
            while (isActive) {
                val failed = try {
                    withTimeout(10 * 60 * 1000L) {
                        repository.observeMyCommands(myUid).collect { commands ->
                            commands["setVolume"]?.let { raw ->
                                val levelName = raw as? String ?: return@let
                                // setVolumeAt: 발송 시각 — 이미 처리한 명령이면 재시작 후 재수신된 것
                                val sentAt = (commands["setVolumeAt"] as? Long) ?: 0L
                                if (sentAt > 0) {
                                    val processedAt = servicePrefs.getLong(KEY_LAST_CMD_SENT_AT, 0L)
                                    if (sentAt <= processedAt) {
                                        runCatching { repository.deleteCommands(myUid, "setVolume", "setVolumeAt") }
                                        return@let
                                    }
                                }
                                val level = runCatching {
                                    VolumeLevel.valueOf(levelName)
                                }.getOrNull() ?: return@let

                                // 방해금지 시간 중 수신된 명령은 무시하고 삭제
                                val dndConfig = DndPrefs.load(this@SilentLinkService)
                                if (dndManager.isInDndTime(dndConfig)) {
                                    runCatching { repository.deleteCommands(myUid, "setVolume", "setVolumeAt") }
                                    return@let
                                }

                                val rawRestoreMs = (commands["setVolumeRestoreMs"] as? Long) ?: (5 * 60 * 1000L)
                                // 0L은 무제한을 의미 (Long.MAX_VALUE로 변환)
                                val restoreMs = if (rawRestoreMs == 0L) Long.MAX_VALUE else rawRestoreMs
                                val original = restoreLevel ?: audioManager.getCurrentVolumeLevel()
                                val ok = audioManager.setVolumeLevel(level)
                                val actualLevel = audioManager.getCurrentVolumeLevel()
                                if (ok) {
                                    // 무음 요청인데 실제로는 진동이 된 경우 = DND 권한 없음
                                    if (level == VolumeLevel.MUTE && actualLevel != VolumeLevel.MUTE) {
                                        showDndPermissionNotification()
                                    }
                                    scheduleRestore(original, sentAt, restoreMs)
                                    showVolumeChangedNotification(restoreMs)
                                    runCatching { repository.updateVolumeStatus(myUid, actualLevel) }
                                }
                                runCatching { repository.deleteCommands(myUid, "setVolume", "setVolumeAt", "setVolumeRestoreMs") }
                            }
                        }
                    }
                    false
                } catch (_: TimeoutCancellationException) {
                    // 10분마다 주기적으로 리스너 재구독 — Firebase 연결이 조용히 끊겼을 때 복구
                    false
                } catch (e: Exception) {
                    ServiceLogger.log(this@SilentLinkService, "FIREBASE", "명령 수신 실패, ${backoffMs}ms 후 재시도")
                    true
                }
                if (isActive) {
                    delay(if (failed) backoffMs else 500L)
                    backoffMs = if (failed) minOf(backoffMs * 2, 60_000L) else 5_000L
                }
            }
        }
    }

    private fun startListeningAlarms() {
        scope.launch {
            val myUid = awaitUserId() ?: return@launch
            var backoffMs = 5_000L
            while (isActive) {
                val failed = try {
                    withTimeout(10 * 60 * 1000L) {
                        repository.observeAlarms(myUid).collect { alarms ->
                            lastKnownAlarms = alarms
                            resyncAlarms()
                        }
                    }
                    false
                } catch (_: TimeoutCancellationException) {
                    false
                } catch (e: Exception) {
                    true
                }
                if (isActive) {
                    delay(if (failed) backoffMs else 500L)
                    backoffMs = if (failed) minOf(backoffMs * 2, 60_000L) else 5_000L
                }
            }
        }
    }

    private fun startListeningMyAccess() {
        scope.launch {
            val myUid = awaitUserId() ?: return@launch
            var backoffMs = 5_000L
            while (isActive) {
                val failed = try {
                    withTimeout(10 * 60 * 1000L) {
                        repository.observeAccessAllowed(myUid).collect { allowed ->
                            if (myAccessAllowed != allowed) {
                                myAccessAllowed = allowed
                                resyncAlarms()
                            }
                        }
                    }
                    false
                } catch (_: TimeoutCancellationException) {
                    false
                } catch (e: Exception) {
                    true
                }
                if (isActive) {
                    delay(if (failed) backoffMs else 500L)
                    backoffMs = if (failed) minOf(backoffMs * 2, 60_000L) else 5_000L
                }
            }
        }
    }

    private suspend fun resyncAlarms() = alarmMutex.withLock {
        val alarms = lastKnownAlarms
        val newIds = alarms.map { it.id }.toSet()
        scheduledAlarmIds.forEach { id -> if (id !in newIds) alarmScheduler.cancel(id) }
        scheduledAlarmIds.clear()
        if (myAccessAllowed) {
            alarms.filter { it.isEnabled }.forEach { alarm ->
                alarmScheduler.schedule(alarm)
                scheduledAlarmIds.add(alarm.id)
            }
        }
    }

    private fun scheduleRestore(original: VolumeLevel, cmdSentAt: Long = 0L, restoreMs: Long = 5 * 60 * 1000L) {
        val editor = servicePrefs.edit()
        if (restoreMs == Long.MAX_VALUE) {
            // 무제한: 복원 스케줄 없음
            restoreJob?.cancel()
            restoreLevel = null
            editor.remove(KEY_RESTORE_LEVEL).remove(KEY_RESTORE_AT_MS)
        } else {
            val restoreAtMs = System.currentTimeMillis() + restoreMs
            restoreLevel = original
            editor.putString(KEY_RESTORE_LEVEL, original.name).putLong(KEY_RESTORE_AT_MS, restoreAtMs)
            restoreJob?.cancel()
            restoreJob = scope.launch {
                val delayMs = restoreAtMs - System.currentTimeMillis()
                if (delayMs > 0) delay(delayMs)
                doRestore()
            }
        }
        if (cmdSentAt > 0) editor.putLong(KEY_LAST_CMD_SENT_AT, cmdSentAt)
        editor.commit()  // commit() — 프로세스 강제 종료 시에도 prefs 유실 방지
    }

    private fun checkPendingRestore() {
        val levelName = servicePrefs.getString(KEY_RESTORE_LEVEL, null) ?: return
        val restoreAtMs = servicePrefs.getLong(KEY_RESTORE_AT_MS, 0L)
        val level = runCatching { VolumeLevel.valueOf(levelName) }.getOrNull() ?: run {
            servicePrefs.edit().remove(KEY_RESTORE_LEVEL).remove(KEY_RESTORE_AT_MS).apply()
            return
        }
        restoreLevel = level
        restoreJob?.cancel()
        // 볼륨 복원은 Firebase 초기화와 무관하게 바로 진행
        restoreJob = scope.launch {
            val delayMs = restoreAtMs - System.currentTimeMillis()
            if (delayMs > 0) delay(delayMs)
            doRestore()
        }
    }

    private suspend fun doRestore() {
        val target = restoreLevel ?: return
        restoreLevel = null
        servicePrefs.edit().remove(KEY_RESTORE_LEVEL).remove(KEY_RESTORE_AT_MS).apply()
        audioManager.setVolumeLevel(target)
        // Firebase 상태 업데이트는 비동기로 — 볼륨 복원 자체를 막지 않음
        scope.launch {
            val myUid = repository.getCurrentUserId() ?: awaitUserId() ?: return@launch
            runCatching { repository.updateVolumeStatus(myUid, audioManager.getCurrentVolumeLevel()) }
        }
    }

    private fun startListeningControllers() {
        scope.launch {
            val myUid = awaitUserId() ?: return@launch
            var initialized = false
            var prevControllers = emptySet<String>()
            var backoffMs = 5_000L
            while (isActive) {
                val failed = try {
                    withTimeout(10 * 60 * 1000L) {
                        repository.observeControllers(myUid).collect { uids ->
                            val current = uids.toSet()
                            if (initialized) {
                                val newOnes = current - prevControllers
                                if (newOnes.isNotEmpty() && (!audioManager.canSetMute() || !audioManager.canWriteSettings())) {
                                    showPermissionGuideNotification()
                                }
                            }
                            initialized = true
                            prevControllers = current
                        }
                    }
                    false
                } catch (_: TimeoutCancellationException) {
                    false
                } catch (e: Exception) {
                    true
                }
                if (isActive) {
                    delay(if (failed) backoffMs else 500L)
                    backoffMs = if (failed) minOf(backoffMs * 2, 60_000L) else 5_000L
                }
            }
        }
    }

    private fun showPermissionGuideNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channelId = "silentlink_alerts"
        val openIntent = PendingIntent.getActivity(
            this, 9003,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("navigate_to", "settings")
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("새 기기가 나를 등록했습니다")
            .setContentText("볼륨 제어를 받으려면 권한 설정이 필요합니다. 탭하여 설정하세요.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        nm.notify(9003, notification)
    }

    private fun showVolumeChangedNotification(restoreMs: Long = 5 * 60 * 1000L) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val text = if (restoreMs == Long.MAX_VALUE) "볼륨이 변경되었습니다 (자동 복원 없음)"
                   else "${restoreMs / 60000}분 후 원래 상태로 돌아갑니다"
        val notification = NotificationCompat.Builder(this, "silentlink_alerts")
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode)
            .setContentTitle("볼륨 설정 변경됨")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .build()
        nm.notify(9002, notification)
    }

    private fun showDndPermissionNotification() {
        val intent = Intent("android.settings.NOTIFICATION_POLICY_ACCESS_SETTINGS")
        val pi = PendingIntent.getActivity(
            this, 9001, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channelId = "silentlink_alerts"
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("🔕 무음 설정 불가")
            .setContentText("방해금지 접근 허용이 필요합니다. 탭하여 설정하세요.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(9001, notification)
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "깨워줘 연결 유지", NotificationManager.IMPORTANCE_LOW).apply {
                description = "상대방과의 연결을 유지합니다"
            }
        )
        // Alerts channel: created once here with HIGH importance.
        // Android ignores subsequent createNotificationChannel calls with lower importance,
        // so this must be the first (and only) registration.
        nm.createNotificationChannel(
            NotificationChannel("silentlink_alerts", "깨워줘 알림", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("깨워줘")
            .setContentText("연결 중...")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        ServiceLogger.log(this, "SERVICE", "onDestroy 배터리최적화=${ServiceLogger.batteryOptStatus(this)}")
        ringerModeReceiver?.let { runCatching { unregisterReceiver(it) } }
        ringerModeReceiver = null
        restoreJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}
