package com.notificationmaster.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.IBinder
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.room.withTransaction
import com.notificationmaster.R
import com.notificationmaster.NotificationMasterApp
import com.notificationmaster.ui.widget.NotificationWidgetProvider
import com.notificationmaster.core.InitialReconciler
import com.notificationmaster.core.NotificationExtractor
import com.notificationmaster.core.RankingProcessor
import com.notificationmaster.core.debug.ProfileLogger
import com.notificationmaster.core.cache.PendingIntentCache
import com.notificationmaster.core.alert.AlertData
import com.notificationmaster.core.alert.PersistentAlertManager
import com.notificationmaster.core.action.ClipboardCopyHelper
import com.notificationmaster.core.content.ExportDetailLevel
import com.notificationmaster.core.content.NotificationContentHelper
import com.notificationmaster.core.filter.ActionType
import com.notificationmaster.core.filter.MatchContext
import com.notificationmaster.core.filter.Matcher
import com.notificationmaster.core.filter.RuleAction
import com.notificationmaster.core.filter.RuleEngine
import com.notificationmaster.core.filter.RuleRepository
import com.notificationmaster.core.compat.ApiVersionHelper
import com.notificationmaster.data.db.NotificationDatabase
import com.notificationmaster.data.db.entity.AppSourceEntity
import com.notificationmaster.data.db.entity.ChannelEntity
import com.notificationmaster.data.db.entity.EventType
import com.notificationmaster.data.db.entity.NotificationEventEntity
import com.notificationmaster.data.db.entity.NotificationRecordEntity
import com.notificationmaster.data.db.entity.ObservationSource
import com.notificationmaster.core.capture.DeviceStateCapture
import com.notificationmaster.core.media.MediaExtractor
import com.notificationmaster.core.prefs.AppPreferences
import com.notificationmaster.debug.DebugDumper
import com.notificationmaster.export.calendar.CalendarExporter
import com.notificationmaster.export.calendar.CalendarExportLog
import com.notificationmaster.ui.common.NotificationDisplay
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 通知擷取服務
 * 繼承 NotificationListenerService，攔截所有系統通知
 */
class NotificationCaptureService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var database: NotificationDatabase
    private lateinit var extractor: NotificationExtractor
    private lateinit var rankingProcessor: RankingProcessor
    private lateinit var initialReconciler: InitialReconciler
    private lateinit var debugDumper: DebugDumper
    private lateinit var deviceStateCapture: DeviceStateCapture
    private lateinit var mediaExtractor: MediaExtractor
    private lateinit var calendarExporter: CalendarExporter
    private lateinit var alertManager: PersistentAlertManager

    /** 追蹤延遲清除的排程任務，key = notification key */
    private val pendingDismissJobs = ConcurrentHashMap<String, Job>()

    /**
     * 防止 onListenerConnected 與 captureActiveNotifications 並行進入
     * processInitialNotifications 造成 race：兩個 task 都讀到 record == null
     * 然後都進 processNotification 各寫一筆 INITIAL event。
     */
    private val initialProcessingMutex = Mutex()

    /**
     * 追蹤即時日曆匯出的事件 ID，key = notification key，value = (calendarId, eventId) list。
     *
     * 一則通知可能同時匹配多條 CALENDAR_EXPORT 規則，每條規則寫入不同日曆 ⇒
     * 同 notificationKey 對應多筆 (calendarId, eventId)。REMOVED 時對所有 entry 各自更新 endTime。
     */
    private val calendarExportMap = ConcurrentHashMap<String, MutableList<Pair<Long, Long>>>()

    companion object {
        private const val TAG = "NotificationCapture"
        private const val RANKING_TRIGGER_NOTIFICATION_ID = 900_002
        /** W25g：IN (...) 批次查詢每批 key 數（低於 SQLite 舊版 999 變數上限） */
        private const val SQL_IN_CHUNK_SIZE = 500

        @Volatile
        var isConnected = false
            private set

        /** RankingMap 是否已被填充（至少收到一次非空 RankingMap） */
        @Volatile
        var isRankingMapPopulated = false
            private set

        /**
         * RankingMap 警告橫幅狀態（事件驅動）
         * true = 已連線但 RankingMap 尚未填充（API 24+）
         * false = 未連線、或 RankingMap 已填充
         */
        val showRankingBanner = androidx.lifecycle.MutableLiveData(false)

        /**
         * Phase 21：Service 端 INITIAL 處理狀態（mutex 內序列寫入）。
         * - true：onListenerConnected / captureActiveNotifications 觸發的批次正在執行
         * - false：閒置
         * UI 觀察此 StateFlow 顯示「Service 正在補抓系統通知」的指示（如 SwipeRefresh 圓圈），
         * 與 ViewModel.awaitingInitialData（DAO 載入狀態）獨立。
         */
        private val _isProcessingInitial = kotlinx.coroutines.flow.MutableStateFlow(false)
        val isProcessingInitial: kotlinx.coroutines.flow.StateFlow<Boolean> =
            _isProcessingInitial.asStateFlow()

        // 用於 UI 層查詢服務狀態
        private var instance: NotificationCaptureService? = null

        fun getInstance(): NotificationCaptureService? = instance
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Service created")
        // W25f：冷啟時間軸（與 App / MainActivity / Timeline 的 Startup log 對照）
        ProfileLogger.append("Startup", "NLS onCreate")

        database = NotificationMasterApp.getInstance().database
        extractor = NotificationExtractor(this)
        rankingProcessor = RankingProcessor(database)
        initialReconciler = InitialReconciler(database)
        debugDumper = DebugDumper(this)
        deviceStateCapture = DeviceStateCapture(this)
        mediaExtractor = MediaExtractor(this)
        calendarExporter = CalendarExporter(this)
        // 帳號資訊已由 per-rule calendarId 取代全域設定，每次寫入時依日曆即時查詢設定
        alertManager = PersistentAlertManager(this)
        RuleRepository.load(this)
        instance = this

        // RankingMap 探針（debug 模式限定）
        if (debugDumper.isEnabled) {
            serviceScope.launch {
                val createTime = System.currentTimeMillis()
                var i = 0
                while (true) {
                    kotlinx.coroutines.delay(5_000)
                    i++
                    val elapsed = System.currentTimeMillis() - createTime
                    val probeMap = try { getCurrentRanking() } catch (_: Exception) { null }
                    val entries = probeMap?.orderedKeys?.size ?: -1
                    val connected = isConnected
                    val status = when {
                        probeMap == null -> "null"
                        entries == 0 -> "0 entries"
                        else -> "$entries entries"
                    }
                    Log.d(TAG, "RankingMap probe #$i: ${elapsed}ms, connected=$connected, $status")
                    if (probeMap != null && entries > 0) {
                        dumpRankingMap(probeMap, "probe_${elapsed}ms")
                        break
                    } else if (com.notificationmaster.core.prefs.AppPreferences.isDumpTypeEnabled(
                            this@NotificationCaptureService,
                            com.notificationmaster.core.prefs.AppPreferences.DumpType.CHANNEL)) {
                        // W14：channel 類型獨立 toggle（同 dumpRankingMap）
                        val dumpDir = com.notificationmaster.core.debug.DebugPaths
                            .resolve(this@NotificationCaptureService, com.notificationmaster.core.debug.DebugPaths.Sink.EVENT_DUMP)
                        val ts = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US).format(java.util.Date())
                        java.io.File(dumpDir, "channel_probe_${elapsed}ms_$ts.txt")
                            .writeText("source=probe #$i\nelapsed=${elapsed}ms\nisConnected=$connected\ngetCurrentRanking()=$status\n")
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d(TAG, "Service destroyed")
        ProfileLogger.append("Startup", "NLS onDestroy")

        alertManager.stopAlert()
        pendingDismissJobs.values.forEach { it.cancel() }
        pendingDismissJobs.clear()
        calendarExportMap.clear()
        PendingIntentCache.clear()
        instance = null
        isConnected = false
        serviceScope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? {
        Log.d(TAG, "Service bound")
        ProfileLogger.append("Startup", "NLS onBind action=${intent?.action}")
        return super.onBind(intent)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        ProfileLogger.append("Startup", "NLS onUnbind")
        return super.onUnbind(intent)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "Listener connected")
        ProfileLogger.append("Startup", "NLS onListenerConnected")
        isConnected = true

        // 同步捕獲快照（在回呼的 binder thread 上，此時 activeNotifications 一定可用）
        val snapshot = try { activeNotifications?.toList() ?: emptyList() } catch (_: Exception) { emptyList() }
        val rankingSnapshot = try { getCurrentRanking() } catch (_: Exception) { null }

        // RankingMap 狀態檢查
        if (!isRankingMapPopulated && rankingSnapshot?.orderedKeys?.isNotEmpty() == true) {
            isRankingMapPopulated = true
            showRankingBanner.postValue(false)
            Log.i(TAG, "RankingMap populated (via onListenerConnected)")
        }
        // 連線後若 RankingMap 仍為空（OEM 異常），通知 UI 顯示警告
        if (Build.VERSION.SDK_INT >= 24 && !isRankingMapPopulated) {
            showRankingBanner.postValue(true)
        }
        rankingSnapshot?.let { dumpRankingMap(it, "listener_connected") }

        // Debug dump
        debugDumper.dumpActiveNotifications(snapshot.toTypedArray(), rankingSnapshot)

        // 若保活已開啟，確保前景服務運行中
        if (AppPreferences.isNlsKeepaliveEnabled(this)) {
            NlsKeepaliveService.start(this)
        }

        // 擷取所有現有通知（標記為 INITIAL），使用快照而非重新呼叫 getter
        Log.i(TAG, "Processing ${snapshot.size} existing notifications")
        ProfileLogger.append("Startup", "NLS connected handled snapshot=${snapshot.size}")
        serviceScope.launch {
            processInitialNotifications(snapshot, rankingSnapshot, "onListenerConnected")
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.w(TAG, "Listener disconnected")
        ProfileLogger.append("Startup", "NLS onListenerDisconnected")
        PendingIntentCache.clear()
        isConnected = false
        isRankingMapPopulated = false
        showRankingBanner.postValue(false)
    }

    /**
     * 備援：擷取目前所有活躍通知（冪等）
     * 供下拉刷新和 ensureServiceConnected 呼叫
     */
    fun captureActiveNotifications() {
        if (!isConnected) {
            Log.w(TAG, "captureActiveNotifications: service not connected, skip")
            return
        }
        serviceScope.launch {
            val notifications = try {
                (activeNotifications ?: emptyArray()).toList()
            } catch (e: Exception) {
                Log.e(TAG, "captureActiveNotifications: failed to get active notifications", e)
                emptyList()
            }
            if (notifications.isEmpty()) return@launch

            val rankingMap = try { getCurrentRanking() } catch (_: Exception) { null }
            rankingMap?.let { dumpRankingMap(it, "capture_active") }
            // Phase 31b：補上 debug dump（之前漏寫，跟 onListenerConnected 對齊）
            debugDumper.dumpActiveNotifications(notifications.toTypedArray(), rankingMap)
            // 有通知但 RankingMap 仍為空 → 補發 banner（OEM 提前綁定後授權再下拉的情境）
            if (Build.VERSION.SDK_INT >= 24 && !isRankingMapPopulated
                && (rankingMap == null || rankingMap.orderedKeys.isEmpty())) {
                showRankingBanner.postValue(true)
            }
            processInitialNotifications(notifications, rankingMap, "captureActiveNotifications")
        }
    }

    /**
     * 透過發送自身通知觸發 POSTED callback，使系統填充 mRankingMap。
     * 用於 OEM 裝置在 onListenerConnected 時未提供 RankingMap 的 workaround。
     */
    fun triggerRankingMapUpdate() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val notification = androidx.core.app.NotificationCompat.Builder(this, NlsKeepaliveService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.ranking_trigger_notification_text))
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_MIN)
            .setOngoing(false)
            .build()
        nm.notify(RANKING_TRIGGER_NOTIFICATION_ID, notification)
        Log.i(TAG, "triggerRankingMapUpdate: notification sent")
    }

    /**
     * 共用的 INITIAL 事件處理（冪等）
     *
     * - 以 NotificationRecord.existsByKey 跳過已存在的記錄
     * - 完成 INITIAL upsert 後跑 [InitialReconciler]（Plan 2 §K）：對「本機 active 但 INITIAL 未列出」
     *   的 record 補一筆 REMOVED event（reason=-100）
     * - onListenerConnected 和 captureActiveNotifications 共用此方法
     */
    private suspend fun processInitialNotifications(
        notifications: List<StatusBarNotification>,
        rankingMap: RankingMap?,
        caller: String
    ): Unit = initialProcessingMutex.withLock {
        _isProcessingInitial.value = true
        val initialT0 = System.currentTimeMillis()
        ProfileLogger.append("Startup", "INITIAL start caller=$caller n=${notifications.size}")
        try {
        var newCount = 0
        var skipCount = 0
        val initialKeys = mutableSetOf<String>()
        var revivedCount = 0

        // W25g：批次預取 record 存在性 / 最新事件型別 / channel，取代逐筆 getByKey +
        // getLatestEventByKey + getByPackageAndChannelId（400 則 ≈ 1200 次往返）。
        // 預取只當篩子：要寫入的少數（new / revived）寫前再逐筆確認，避免 POSTED
        // 在預取後才建 record 而多寫一筆 INITIAL。
        val allKeys = notifications.map { ApiVersionHelper.getNotificationKey(it) }.distinct()
        val existingKeys = HashSet<String>()
        val latestTypes = HashMap<String, EventType>()
        for (chunk in allKeys.chunked(SQL_IN_CHUNK_SIZE)) {
            for (row in database.notificationEventDao().getRecordLatestTypeByKeysSync(chunk)) {
                existingKeys.add(row.notificationKey)
                latestTypes[row.notificationKey] = row.eventType
            }
        }
        val channelsByKey = if (ApiVersionHelper.supportsNotificationChannel() && rankingMap != null) {
            database.channelDao().getAllChannelsSync().associateBy { "${it.packageName}|${it.channelId}" }
        } else emptyMap()
        val prefetchMs = System.currentTimeMillis() - initialT0

        for (sbn in notifications) {
            try {
                val key = ApiVersionHelper.getNotificationKey(sbn)
                initialKeys.add(key)
                // PendingIntentCache 僅存於 in-memory，process 重啟後必須無條件重建。
                // record 去重只保證不重複寫 DB，不能連帶讓 cache 也跳過，否則
                // 舊通知在 Detail 頁會全部顯示灰燈（即便 token 仍在 shade 中有效）。
                cachePendingIntents(sbn)

                if (key in existingKeys) {
                    // Phase 31u：record 已存在但檢查 lastEvent 是否 REMOVED — 若是表示
                    // 本機認為已移除但 sbn 仍在系統內（重啟 / 沒電 / OEM 凍結後復活、
                    // 或 Android 系統允許「dismiss 後同 key 又出現」）→ 寫新 INITIAL
                    // event 「復活」，否則 timeline 永遠顯示已移除。
                    if (latestTypes[key] == EventType.REMOVED &&
                        database.notificationEventDao().getLatestEventByKey(key)?.eventType == EventType.REMOVED
                    ) {
                        processNotification(sbn, EventType.INITIAL, rankingMap)
                        latestTypes[key] = EventType.INITIAL
                        revivedCount++
                    } else {
                        skipCount++
                        // 補齊 channel 資料（已存在的通知可能 channel name 為 null）
                        val chId = if (ApiVersionHelper.supportsNotificationChannel()) sbn.notification.channelId else null
                        if (rankingMap != null && chId != null &&
                            channelsByKey["${sbn.packageName}|$chId"]?.channelName == null
                        ) {
                            refreshChannelFromRanking(sbn, rankingMap, System.currentTimeMillis())
                        }
                    }
                } else if (database.notificationRecordDao().getByKey(key) == null) {
                    processNotification(sbn, EventType.INITIAL, rankingMap)
                    existingKeys.add(key)
                    latestTypes[key] = EventType.INITIAL
                    newCount++
                } else {
                    // 預取後才由 POSTED 建立 → 視同已存在
                    existingKeys.add(key)
                    skipCount++
                }
            } catch (e: Exception) {
                Log.e(TAG, "$caller: error processing ${sbn.packageName}", e)
            }
        }
        Log.i(TAG, "$caller complete: $newCount new, $revivedCount revived (was REMOVED), $skipCount skipped")
        val loopMs = System.currentTimeMillis() - initialT0 - prefetchMs

        // Phase 31o：INITIAL 結束後全面同步 rankingMap 帶來的 channel（INITIAL 期間
        // rankingMap 可能有也可能沒 — 有的話這裡確保所有 record 對應 channel 都拿到最新
        // metadata，不需等之後 RANKING_UPDATE）。W25g：INITIAL 內的 processNotification
        // 不再逐則觸發，統一在此跑一次。
        val syncT0 = System.currentTimeMillis()
        syncRankingMapChannels(rankingMap, syncT0)
        val syncMs = System.currentTimeMillis() - syncT0

        // Reconciliation：補登錄漏接的 REMOVED（OEM 凍結 / 服務瞬斷情境）
        // 安全保護在 InitialReconciler 內：activeKeys 非空但 initialKeys 為空時跳過
        val reconcileT0 = System.currentTimeMillis()
        try {
            val reconciled = initialReconciler.reconcile(initialKeys, System.currentTimeMillis())
            if (reconciled > 0) {
                Log.i(TAG, "$caller reconciliation: $reconciled missing REMOVED補登錄")
            }
        } catch (e: Exception) {
            Log.e(TAG, "$caller: reconciliation failed", e)
        }
        ProfileLogger.append(
            "Startup",
            "INITIAL phases caller=$caller new=$newCount revived=$revivedCount skip=$skipCount " +
                "prefetch=${prefetchMs}ms loop=${loopMs}ms channelSync=${syncMs}ms " +
                "reconcile=${System.currentTimeMillis() - reconcileT0}ms"
        )
        } finally {
            _isProcessingInitial.value = false
            ProfileLogger.append(
                "Startup",
                "INITIAL done caller=$caller took=${System.currentTimeMillis() - initialT0}ms"
            )
        }
    }

    /**
     * 補齊 channel 資料（只補空缺）
     * 當 ChannelEntity 存在但 channelName 為 null 時，從 ranking.channel 取得並更新。
     */
    private suspend fun refreshChannelFromRanking(
        sbn: StatusBarNotification,
        rankingMap: RankingMap,
        captureTime: Long
    ) {
        if (Build.VERSION.SDK_INT < 26) return
        val channelId = sbn.notification.channelId ?: return
        val existing = database.channelDao().getByPackageAndChannelId(sbn.packageName, channelId)
        if (existing == null || existing.channelName != null) return

        val ranking = Ranking()
        if (rankingMap.getRanking(ApiVersionHelper.getNotificationKey(sbn), ranking)) {
            ranking.channel?.let { updateChannel(sbn.packageName, channelId, captureTime, it) }
        }
    }

    /**
     * Phase 31o：任何 callback 拿到 rankingMap 就全面同步 ChannelEntity metadata。
     *
     * rankingMap 是系統持續更新的 — 含所有活躍通知的 channel 即時 metadata（name /
     * importance / sound 等）。先前設計只在「當前 sbn 的 channelId」更新 + RANKING_UPDATE
     * 才補 channelName==null 的記錄，導致 INITIAL 期間 rankingMap 為空（OEM 早期綁定）
     * 後寫入的「無 name」channel，要等同 channelId 的新通知或下拉刷新才補。
     *
     * 改成：所有 callback 拿到 rankingMap → 對 rankingMap 內每個 key 對應的 record
     * → 全面同步 channel metadata（不限 channelName==null；importance 等也即時跟著系統）。
     * 用 syncChannelInfo（不增 count），避免誤增非當前 channel 的 notification_count。
     */
    private suspend fun syncRankingMapChannels(rankingMap: RankingMap?, captureTime: Long) {
        if (!ApiVersionHelper.supportsNotificationChannel() || rankingMap == null) return
        // W25g：record / channel 批次預取 + 單一 transaction 寫入，取代逐 key 兩次讀 +
        // 一次獨立 transaction 寫（每則 POSTED/REMOVED/RANKING 都會跑，原本 N≈400 時
        // 是上千次 DB 往返 + 數百次 commit）。同 channel 多 key 時以最後一個為準（同原行為）。
        val keys = rankingMap.orderedKeys.toList()
        if (keys.isEmpty()) return
        val recordsByKey = HashMap<String, NotificationRecordEntity>()
        for (chunk in keys.chunked(SQL_IN_CHUNK_SIZE)) {
            database.notificationRecordDao().getByKeysSync(chunk).associateByTo(recordsByKey) { it.notificationKey }
        }
        val existingChannels = database.channelDao().getAllChannelsSync()
            .mapTo(HashSet()) { "${it.packageName}|${it.channelId}" }
        val updates = LinkedHashMap<String, Triple<String, String, android.app.NotificationChannel>>()
        for (key in keys) {
            val ranking = Ranking()
            if (!rankingMap.getRanking(key, ranking)) continue
            val ch = ranking.channel ?: continue
            val rec = recordsByKey[key] ?: continue
            val chId = rec.channelId ?: continue
            val chKey = "${rec.packageName}|$chId"
            if (chKey !in existingChannels) continue
            updates.remove(chKey)
            updates[chKey] = Triple(rec.packageName, chId, ch)
        }
        if (updates.isEmpty()) return
        database.withTransaction {
            for ((pkgName, chId, ch) in updates.values) {
                database.channelDao().syncChannelInfo(
                    packageName = pkgName,
                    channelId = chId,
                    channelName = ch.name?.toString(),
                    description = ch.description,
                    importance = ch.importance,
                    groupId = ch.group,
                    showBadge = ch.canShowBadge(),
                    canBubble = if (ApiVersionHelper.supportsBubbles()) ch.canBubble() else false,
                    soundUri = ch.sound?.toString(),
                    vibratePattern = ch.vibrationPattern?.let {
                        org.json.JSONArray(it.toList()).toString()
                    },
                    lightColor = ch.lightColor,
                    lockScreenVisibility = ch.lockscreenVisibility,
                    isBlocked = ch.importance == android.app.NotificationManager.IMPORTANCE_NONE,
                    updateTime = captureTime
                )
            }
        }
        // ChannelEntity 不存在的 key 由各自 callback 的 processNotification 路徑負責新建；
        // 此 helper 只 sync 既存 entity，避免重複 insert 邏輯
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        Log.d(TAG, "Notification posted: ${sbn.packageName} - ${ApiVersionHelper.getNotificationKey(sbn)}")
        if (!isRankingMapPopulated && rankingMap?.orderedKeys?.isNotEmpty() == true) {
            isRankingMapPopulated = true
            showRankingBanner.postValue(false)
            Log.i(TAG, "RankingMap populated (via POSTED)")
        }
        rankingMap?.let { dumpRankingMap(it, "posted") }
        debugDumper.dumpEvent(sbn, "POSTED", rankingMap)

        serviceScope.launch {
            try {
                // 檢查是否為更新（Plan 2：以 NotificationRecord 為唯一存在依據）
                val key = ApiVersionHelper.getNotificationKey(sbn)
                val isUpdate = database.notificationRecordDao().getByKey(key) != null
                val eventType = if (isUpdate) EventType.UPDATED else EventType.POSTED

                processNotification(sbn, eventType, rankingMap)
            } catch (e: Exception) {
                Log.e(TAG, "Error processing posted notification", e)
            }
        }
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification,
        rankingMap: RankingMap?,
        reason: Int
    ) {
        Log.d(TAG, "Notification removed: ${sbn.packageName} - reason: $reason (${ApiVersionHelper.categorizeRemovalReason(reason)})")
        if (!isRankingMapPopulated && rankingMap?.orderedKeys?.isNotEmpty() == true) {
            isRankingMapPopulated = true
            showRankingBanner.postValue(false)
            Log.i(TAG, "RankingMap populated (via REMOVED)")
        }
        rankingMap?.let { dumpRankingMap(it, "removed") }
        debugDumper.dumpEvent(sbn, "REMOVED", rankingMap, removalReason = reason)

        // 取消待處理的延遲清除排程（通知已被移除，無需再清除）
        val dismissKey = ApiVersionHelper.getNotificationKey(sbn)
        pendingDismissJobs.remove(dismissKey)?.cancel()

        serviceScope.launch {
            try {
                processRemoval(sbn, reason, rankingMap)
            } catch (e: Exception) {
                Log.e(TAG, "Error processing removed notification", e)
            }
        }
    }

    override fun onNotificationRankingUpdate(rankingMap: RankingMap) {
        Log.d(TAG, "Ranking update received")
        if (!isRankingMapPopulated && rankingMap.orderedKeys.isNotEmpty()) {
            isRankingMapPopulated = true
            showRankingBanner.postValue(false)
            Log.i(TAG, "RankingMap populated (via RANKING_UPDATE)")
        }
        dumpRankingMap(rankingMap, "ranking_update")
        debugDumper.dumpRankingUpdate(rankingMap)

        serviceScope.launch {
            try {
                processRankingUpdate(rankingMap)
            } catch (e: Exception) {
                Log.e(TAG, "Error processing ranking update", e)
            }
        }
    }

    // === 內部處理方法 ===

    /**
     * 處理通知（INITIAL/POSTED/UPDATED）
     */
    private suspend fun processNotification(
        sbn: StatusBarNotification,
        eventType: EventType,
        rankingMap: RankingMap?
    ) {
        val captureTime = System.currentTimeMillis()

        // 0. 過濾檢查（在 extraction 之前，避免不必要的 IO）
        val filterChannelId = if (ApiVersionHelper.supportsNotificationChannel()) sbn.notification.channelId else null
        val extras = sbn.notification.extras
        val rankInfo = getRankingInfo(ApiVersionHelper.getNotificationKey(sbn), rankingMap)
        val notifFlags = sbn.notification.flags
        val matchCtx = MatchContext(
            packageName = sbn.packageName,
            channelId = filterChannelId,
            eventType = eventType,
            title = extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString(),
            text = extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString(),
            bigText = extras?.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString(),
            subText = extras?.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString(),
            channelImportance = rankInfo.importance,
            channelGroupId = rankInfo.groupId,
            flags = notifFlags,
            likelyHeadsup = ApiVersionHelper.isLikelyHeadsUp(sbn.notification, rankInfo.importance),
            isAudible = ApiVersionHelper.isLikelyAudible(
                importance = rankInfo.importance ?: -1,
                flags = notifFlags,
                soundUri = sbn.notification.sound?.toString(),
                isUpdate = eventType == EventType.UPDATED
            )
        )
        if (RuleEngine.matches(ActionType.SKIP_RECORD, matchCtx)) {
            Log.d(TAG, "Filtered: ${sbn.packageName}/$filterChannelId event=$eventType")
            return
        }

        // 1. 提取 NotificationEvent（新 schema 主體；自包含 eventRawJson）+ 攤平成 display 給下游 helper
        val eventEntity = extractor.extractEvent(
            sbn = sbn,
            eventType = eventType,
            eventTime = captureTime,
            captureTime = captureTime,
            // matchCtx 為 nullable Boolean；事件 entity column 必填，用 false fallback（沒推斷到 = 視為非有聲/非彈出）
            isAudible = matchCtx.isAudible == true,
            likelyHeadsup = matchCtx.likelyHeadsup == true,
            removalReason = null
        )
        val display = NotificationDisplay.from(eventEntity)
        val key = eventEntity.notificationKey

        // 2. 提取 Actions / 媒體 / 裝置狀態（eventId 留 0，transaction 內取得 event id 後補正）
        val actions = extractor.extractActions(sbn.notification, 0, captureTime)
        val mediaAttachments = try {
            mediaExtractor.extractMedia(sbn.notification, 0, captureTime, sbn.packageName)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to extract media", e)
            emptyList()
        }
        val deviceState = try {
            deviceStateCapture.capture(0, captureTime)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to capture device state", e)
            null
        }

        // 3. Transaction 寫入新 schema（record + event + ranking observation + children）
        val eventDbId = database.withTransaction {
            // 3.1 upsert NotificationRecord（自然主鍵 = notification_key）
            val record = database.notificationRecordDao().getByKey(key)
            if (record == null) {
                database.notificationRecordDao().insertIfAbsent(
                    NotificationRecordEntity(
                        notificationKey = key,
                        packageName = sbn.packageName,
                        channelId = eventEntity.channelId,
                        notificationId = sbn.id,
                        tag = sbn.tag,
                        firstSeen = captureTime,
                        lastSeen = captureTime,
                        eventCount = 1
                    )
                )
            } else {
                database.notificationRecordDao().bumpEventCount(key, captureTime)
            }

            // 3.2 寫 NotificationEvent
            val eventId = database.notificationEventDao().insert(eventEntity)

            // 3.3 children FK 改 event_id 後寫入
            if (actions.isNotEmpty()) {
                database.actionDao().insertAll(actions.map { it.copy(eventId = eventId) })
            }
            if (mediaAttachments.isNotEmpty()) {
                database.mediaAttachmentDao().insertAll(mediaAttachments.map { it.copy(eventId = eventId) })
            }
            if (deviceState != null) {
                database.deviceStateDao().insert(deviceState.copy(eventId = eventId))
            }

            // 3.4 寫 RankingObservation（新軌道，與 NotificationEvent 並行）
            val obsSource = when (eventType) {
                EventType.POSTED -> ObservationSource.POSTED
                EventType.UPDATED -> ObservationSource.UPDATED
                EventType.INITIAL -> ObservationSource.INITIAL
                EventType.REMOVED -> ObservationSource.REMOVED
            }
            rankingProcessor.process(
                notificationKey = key,
                ranking = getRankingEntry(key, rankingMap),
                sbn = sbn,
                observedAt = captureTime,
                source = obsSource,
                skipIfHashUnchanged = false
            )

            eventId
        }

        // 4. 快取 PendingIntent 參照（不需 transaction）
        cachePendingIntents(sbn)

        // 5. 更新 App 來源（REMOVED 不計入 count：count 語意為「實質新事件」，
        //    對齊 timeline 預設視角 [EventFilterSqlBuilder] 排除 REMOVED event row）
        if (eventType != EventType.REMOVED) {
            updateAppSource(sbn.packageName, captureTime)
        }

        // 6. 更新 Channel (API 26+)
        // 唯一可靠來源：ranking.channel（API 26+）
        // REMOVED 同上不計入 count，且 channel metadata 在前面 POSTED/UPDATED 已更新過
        if (ApiVersionHelper.supportsNotificationChannel() && eventEntity.channelId != null &&
            eventType != EventType.REMOVED) {
            val notificationChannel: android.app.NotificationChannel? = if (rankingMap != null) {
                val ranking = Ranking()
                if (rankingMap.getRanking(key, ranking)) ranking.channel else null
            } else null
            updateChannel(sbn.packageName, eventEntity.channelId, captureTime, notificationChannel)
        }

        // 7. 各 ActionType 獨立判斷 eventType 是否在允許範圍
        if (eventType in ActionType.AUTO_DISMISS.allowedEventTypes) {
            checkAutoDismiss(sbn, rankingMap, eventType)
        }
        if (eventType in ActionType.CALENDAR_EXPORT.allowedEventTypes) {
            checkRealtimeCalendarExport(display, matchCtx)
        }
        if (eventType in ActionType.PERSISTENT_ALERT.allowedEventTypes) {
            checkPersistentAlert(display, matchCtx, sbn, eventType)
        }
        if (eventType in ActionType.CLIPBOARD_COPY.allowedEventTypes) {
            checkClipboardCopy(display.packageName, matchCtx)
        }

        Log.d(TAG, "Saved event: $eventDbId, type: $eventType")

        // Phase 31o：全面同步 rankingMap 帶來的所有 channel metadata（不只當前 sbn 對應的）。
        // 在當前 sbn 的 channel update + Widget notify 之後，避免影響主流程時序。
        // W25g：INITIAL 批次由 processInitialNotifications 結尾統一跑一次（避免 O(N²)）。
        if (eventType != EventType.INITIAL) syncRankingMapChannels(rankingMap, captureTime)

        // 通知 Widget 更新
        NotificationWidgetProvider.notifyUpdate(this@NotificationCaptureService)
    }

    /**
     * 處理通知移除
     */
    private suspend fun processRemoval(
        sbn: StatusBarNotification,
        reason: Int,
        rankingMap: RankingMap?
    ) {
        val captureTime = System.currentTimeMillis()
        val key = ApiVersionHelper.getNotificationKey(sbn)

        // 過濾檢查（被過濾的通知仍需清理 PendingIntentCache）
        val filterChannelId: String? = if (ApiVersionHelper.supportsNotificationChannel()) sbn.notification.channelId else null
        val removalExtras = sbn.notification.extras

        // 從 DB 的 ChannelEntity 取得 channel 屬性（removal 時 rankingMap 中該 key 可能已被移除）
        val channelEntity = if (filterChannelId != null) {
            database.channelDao().getByPackageAndChannelId(sbn.packageName, filterChannelId)
        } else null

        val removalMatchCtx = MatchContext(
            packageName = sbn.packageName,
            channelId = filterChannelId,
            eventType = EventType.REMOVED,
            title = removalExtras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString(),
            text = removalExtras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString(),
            bigText = removalExtras?.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString(),
            subText = removalExtras?.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString(),
            channelImportance = channelEntity?.importance,
            channelGroupId = channelEntity?.groupId,
            flags = sbn.notification.flags
        )
        if (RuleEngine.matches(ActionType.SKIP_RECORD, removalMatchCtx)) {
            PendingIntentCache.remove(key)
            return
        }

        // NLS 重連競態：先收到 REMOVED 而新 schema 內無 record。從 sbn 補建一筆。
        val existingRecord = database.notificationRecordDao().getByKey(key)
        database.withTransaction {
            if (existingRecord == null) {
                Log.w(TAG, "No existing record for removal, creating from sbn: $key")
                database.notificationRecordDao().insertIfAbsent(
                    NotificationRecordEntity(
                        notificationKey = key,
                        packageName = sbn.packageName,
                        channelId = filterChannelId,
                        notificationId = sbn.id,
                        tag = sbn.tag,
                        firstSeen = captureTime,
                        lastSeen = captureTime,
                        eventCount = 1
                    )
                )
            } else {
                database.notificationRecordDao().bumpEventCount(key, captureTime)
            }

            // 寫 REMOVED 事件（新 schema），eventRawJson 含 sbn 當下狀態
            val removedEvent = extractor.extractEvent(
                sbn = sbn,
                eventType = EventType.REMOVED,
                eventTime = captureTime,
                captureTime = captureTime,
                isAudible = false,           // REMOVED 不再產生提示
                likelyHeadsup = false,
                removalReason = reason
            )
            database.notificationEventDao().insert(removedEvent)

            // 寫 RankingObservation (source = REMOVED)
            rankingProcessor.process(
                notificationKey = key,
                ranking = getRankingEntry(key, rankingMap),
                sbn = sbn,
                observedAt = captureTime,
                source = ObservationSource.REMOVED,
                skipIfHashUnchanged = false
            )
        }

        Log.d(TAG, "Recorded removal event for: $key, reason: $reason")

        // 即時日曆匯出 — 更新結束時間
        checkRealtimeCalendarRemoval(
            key, captureTime, sbn.packageName,
            if (ApiVersionHelper.supportsNotificationChannel()) sbn.notification.channelId else null
        )

        PendingIntentCache.remove(key)

        // Phase 31o：rankingMap 在 REMOVED 期間可能仍含其他活躍 key → 順手同步
        syncRankingMapChannels(rankingMap, captureTime)

        // 通知 Widget 更新
        NotificationWidgetProvider.notifyUpdate(this@NotificationCaptureService)
    }

    /**
     * 處理 Ranking 更新（Plan 2 §4）
     *
     * RANKING_UPDATE callback 不再產生 NotificationEvent。對 RankingMap 每個 key：
     * - RankingProcessor 比對該 key 上一筆 observation 的 snapshot hash
     * - 不同才寫一筆 observation（純噪音變化 rank/lastAudibly 跳過）
     * - 順帶補齊 ChannelEntity（過去 RANKING_UPDATE 唯一能拿到 channel 補空缺的機會）
     */
    private suspend fun processRankingUpdate(rankingMap: RankingMap) {
        if (!ApiVersionHelper.supportsDirectReply()) return  // Ranking 詳細資訊需要 API 24+

        val captureTime = System.currentTimeMillis()
        val written = rankingProcessor.processRankingMap(rankingMap, captureTime)
        if (written > 0) Log.d(TAG, "Ranking observations written: $written")

        // Phase 31o：改全面同步（取代原本「只補 channelName==null」的限制邏輯），
        // rankingMap 內 importance / sound 等也都會更新跟著系統最新。
        syncRankingMapChannels(rankingMap, captureTime)
    }

    /**
     * 更新 App 來源記錄
     */
    private suspend fun updateAppSource(packageName: String, captureTime: Long) {
        val existing = database.appSourceDao().getByPackageName(packageName)

        if (existing != null) {
            // 增加計數
            database.appSourceDao().incrementNotificationCount(packageName, captureTime)
        } else {
            // 新增 App 來源
            val appInfo = try {
                packageManager.getApplicationInfo(packageName, 0)
            } catch (e: Exception) {
                null
            }

            val packageInfo = try {
                packageManager.getPackageInfo(packageName, 0)
            } catch (e: Exception) {
                null
            }

            val appSource = AppSourceEntity(
                packageName = packageName,
                appName = appInfo?.let { packageManager.getApplicationLabel(it).toString() },
                versionName = packageInfo?.versionName,
                versionCode = if (ApiVersionHelper.supportsPerson()) {  // longVersionCode API 28+
                    packageInfo?.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    packageInfo?.versionCode?.toLong()
                },
                iconPath = saveAppIcon(packageName),
                firstSeen = captureTime,
                lastUpdated = captureTime,
                notificationCount = 1,
                isSystemApp = appInfo?.let {
                    (it.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                } ?: false,
                isDisabled = false,
                isUninstalled = false
            )
            database.appSourceDao().insert(appSource)
        }
    }

    /**
     * 儲存 App 圖示到媒體目錄
     *
     * 以 Bitmap hash 去重：相同圖示不重複寫入。
     * @return 相對路徑（media/xxx.png）或 null
     */
    private fun saveAppIcon(packageName: String): String? {
        return try {
            val drawable = packageManager.getApplicationIcon(packageName)
            val width = drawable.intrinsicWidth.coerceAtLeast(48)
            val height = drawable.intrinsicHeight.coerceAtLeast(48)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, width, height)
            drawable.draw(canvas)

            // Hash 去重
            val bytes = bitmap.rowBytes * bitmap.height
            val buffer = java.nio.ByteBuffer.allocate(bytes)
            bitmap.copyPixelsToBuffer(buffer)
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(buffer.array())
                .joinToString("") { "%02x".format(it) }
                .substring(0, 16)

            val fileName = "${packageName}_APP_ICON_${hash}.png"
            val mediaDir = File(MediaExtractor.getMediaBaseDir(this), "media").apply { mkdirs() }
            val file = File(mediaDir, fileName)
            val relativePath = "media/$fileName"

            if (!file.exists()) {
                FileOutputStream(file).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            }
            bitmap.recycle()

            relativePath
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save app icon for $packageName", e)
            null
        }
    }

    /**
     * Dump 完整 RankingMap 到外部目錄（debug 用）
     *
     * W22c：寫檔搬到 [serviceScope]（Dispatchers.IO）。先前直接在 NLS callback 的 main
     * thread 同步呼叫 `File.writeText`，被 BlockGuardOs 偵測為 main thread disk IO，
     * 大量 POSTED 湧入時連續寫檔阻塞 main thread ~50 秒 → ANR → 系統強制 FC。
     *
     * Fast-path guards (isEnabled / isDumpTypeEnabled) 仍在呼叫端 thread 同步判斷，
     * 多數呼叫（debug 未開）直接 short-circuit 不 launch 多餘 coroutine。
     *
     * rankingMap 為 system 給的 snapshot，後續 IO 內讀取 orderedKeys / getRanking
     * 不影響 callback frame 生命週期。
     */
    private fun dumpRankingMap(rankingMap: RankingMap, source: String) {
        if (!debugDumper.isEnabled) return
        // W14：channel 類型獨立 toggle
        if (!com.notificationmaster.core.prefs.AppPreferences.isDumpTypeEnabled(
                this, com.notificationmaster.core.prefs.AppPreferences.DumpType.CHANNEL)) return
        serviceScope.launch {
            try {
                val dumpDir = com.notificationmaster.core.debug.DebugPaths
                    .resolve(this@NotificationCaptureService, com.notificationmaster.core.debug.DebugPaths.Sink.EVENT_DUMP)
                val ts = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US).format(java.util.Date())
                val sb = StringBuilder()
                val keys = rankingMap.orderedKeys
                sb.appendLine("source=$source")
                sb.appendLine("RankingMap: ${keys.size} entries")
                sb.appendLine()
                for (key in keys) {
                    val ranking = Ranking()
                    val ok = rankingMap.getRanking(key, ranking)
                    sb.appendLine("key=$key")
                    sb.appendLine("  getRanking=$ok")
                    if (ok && Build.VERSION.SDK_INT >= 26) {
                        sb.appendLine("  channel=${ranking.channel}")
                        sb.appendLine("  importance=${ranking.importance}")
                    }
                    sb.appendLine()
                }
                java.io.File(dumpDir, "channel_${source}_$ts.txt").writeText(sb.toString())
            } catch (_: Exception) { }
        }
    }

    /**
     * 更新 Channel 記錄 (API 26+)
     *
     * @param notificationChannel 從 Ranking.getChannel()（API 26+）取得
     */
    private suspend fun updateChannel(
        packageName: String,
        channelId: String,
        captureTime: Long,
        notificationChannel: android.app.NotificationChannel? = null
    ) {
        if (!ApiVersionHelper.supportsNotificationChannel()) return

        val existing = database.channelDao().getByPackageAndChannelId(packageName, channelId)

        if (existing != null) {
            if (notificationChannel != null) {
                // 有完整 channel 資訊，同時更新 metadata 和計數
                database.channelDao().updateChannelInfoAndIncrement(
                    packageName = packageName,
                    channelId = channelId,
                    channelName = notificationChannel.name?.toString(),
                    description = notificationChannel.description,
                    importance = notificationChannel.importance,
                    groupId = notificationChannel.group,
                    showBadge = notificationChannel.canShowBadge(),
                    canBubble = if (ApiVersionHelper.supportsBubbles()) notificationChannel.canBubble() else false,
                    soundUri = notificationChannel.sound?.toString(),
                    vibratePattern = notificationChannel.vibrationPattern?.let {
                        org.json.JSONArray(it.toList()).toString()
                    },
                    lightColor = notificationChannel.lightColor,
                    lockScreenVisibility = notificationChannel.lockscreenVisibility,
                    isBlocked = notificationChannel.importance == android.app.NotificationManager.IMPORTANCE_NONE,
                    updateTime = captureTime
                )
            } else {
                // Channel 資訊不可用時僅遞增計數
                database.channelDao().incrementNotificationCount(packageName, channelId, captureTime)
            }
        } else {
            // 新增 Channel 記錄
            val appSource = database.appSourceDao().getByPackageName(packageName) ?: return

            val channelEntity = ChannelEntity(
                appSourceId = appSource.id,
                packageName = packageName,
                channelId = channelId,
                channelName = notificationChannel?.name?.toString(),
                description = notificationChannel?.description,
                importance = notificationChannel?.importance ?: -1,
                groupId = notificationChannel?.group,
                showBadge = notificationChannel?.canShowBadge() ?: true,
                canBubble = if (ApiVersionHelper.supportsBubbles()) {
                    notificationChannel?.canBubble() ?: false
                } else false,
                soundUri = notificationChannel?.sound?.toString(),
                vibratePattern = notificationChannel?.vibrationPattern?.let {
                    org.json.JSONArray(it.toList()).toString()
                },
                lightColor = notificationChannel?.lightColor ?: 0,
                lockScreenVisibility = notificationChannel?.lockscreenVisibility
                    ?: android.app.Notification.VISIBILITY_PRIVATE,
                isBlocked = notificationChannel?.importance == android.app.NotificationManager.IMPORTANCE_NONE,
                firstSeen = captureTime,
                lastUpdated = captureTime,
                notificationCount = 1
            )
            database.channelDao().insert(channelEntity)
        }
    }

    /**
     * 快取通知中的 PendingIntent 參照
     */
    private fun cachePendingIntents(sbn: StatusBarNotification) {
        val notification = sbn.notification
        val key = ApiVersionHelper.getNotificationKey(sbn)

        val actionIntents = mutableMapOf<Int, android.app.PendingIntent>()
        notification.actions?.forEachIndexed { index, action ->
            action.actionIntent?.let { actionIntents[index] = it }
        }

        PendingIntentCache.put(key, PendingIntentCache.IntentSet(
            contentIntent = notification.contentIntent,
            deleteIntent = notification.deleteIntent,
            fullScreenIntent = notification.fullScreenIntent,
            actionIntents = actionIntents
        ))
    }

    /**
     * 從 RankingMap 取得指定通知的 importance 和 channel groupId
     */
    private data class RankingInfo(
        val importance: Int? = null,
        val groupId: String? = null,
        val lastAudiblyAlertedMillis: Long = -1L
    )

    private fun getRankingInfo(key: String, rankingMap: RankingMap?): RankingInfo {
        if (rankingMap == null) return RankingInfo()
        val ranking = Ranking()
        if (!rankingMap.getRanking(key, ranking)) return RankingInfo()
        // Ranking.importance requires API 24+, Ranking.channel requires API 26+
        val importance = if (ApiVersionHelper.supportsDirectReply()) ranking.importance else null
        val groupId = if (ApiVersionHelper.supportsNotificationChannel()) ranking.channel?.group else null
        val lastAudibly = if (ApiVersionHelper.supportsLastAudiblyAlerted()) ranking.lastAudiblyAlertedMillis else -1L
        return RankingInfo(importance, groupId, lastAudibly)
    }

    /**
     * 取出 [key] 對應的 [Ranking] 物件；rankingMap null 或查不到 → null
     */
    private fun getRankingEntry(key: String, rankingMap: RankingMap?): Ranking? {
        if (rankingMap == null) return null
        val ranking = Ranking()
        return if (rankingMap.getRanking(key, ranking)) ranking else null
    }

    /**
     * 為指定 calendarId 設定 exporter 的目標帳號（CALLER_IS_SYNCADAPTER 寫入需要）。
     * 找不到日曆 → 回傳 false（呼叫端應視為「目標消失」跳過）。
     */
    private fun applyTargetAccount(calendarId: Long): Boolean {
        val cal = calendarExporter.getAvailableCalendars().firstOrNull { it.id == calendarId }
            ?: return false
        calendarExporter.setTargetAccount(cal.accountName, cal.accountType)
        return true
    }

    /**
     * 檢查是否需要即時匯出到日曆。
     * 條件：即時匯出總開關啟用 + 至少一條 CALENDAR_EXPORT rule 匹配。
     * 每條匹配的 rule 各自寫入到自身 calendarId（per-rule calendar）。
     */
    private fun checkRealtimeCalendarExport(
        display: NotificationDisplay,
        matchCtx: MatchContext
    ) {
        if (!AppPreferences.isRealtimeCalendarEnabled(this)) {
            CalendarExportLog.log(display.packageName, "skipped", "disabled")
            return
        }

        val matched = RuleEngine.findAllMatchingRules(ActionType.CALENDAR_EXPORT, matchCtx)
        if (matched.isEmpty()) {
            CalendarExportLog.log(display.packageName, "skipped",
                "no match: ${matchCtx.channelId} event=${matchCtx.eventType}")
            return
        }

        for (rule in matched) {
            val targetId = (rule.action as? RuleAction.CalendarExport)?.calendarId
            if (targetId == null) {
                CalendarExportLog.log(display.packageName, "skipped",
                    "rule ${rule.id}: calendarId not configured")
                continue
            }
            if (!applyTargetAccount(targetId)) {
                CalendarExportLog.log(display.packageName, "skipped",
                    "rule ${rule.id}: target calendar #$targetId not found")
                continue
            }
            // 一律建立新日曆事件（電話類 App 重用通知 key，不能以 key 判斷是否為「同一事件」）
            val eventId = calendarExporter.exportSingleNotification(display, targetId, ExportDetailLevel.FULL)
            if (eventId > 0) {
                calendarExportMap.getOrPut(display.notificationKey) { mutableListOf() }
                    .add(targetId to eventId)
                CalendarExportLog.log(display.packageName, "exported",
                    "rule ${rule.id} cal=$targetId eventId=$eventId")
            } else {
                CalendarExportLog.log(display.packageName, "failed",
                    "rule ${rule.id} cal=$targetId returnValue=$eventId")
            }
        }
    }

    /**
     * 通知移除時更新對應日曆事件的結束時間。
     * 輕量級檢查：packageName/channelId 匹配 + EventTypes 包含 REMOVED。
     * 對所有先前匯出（多 calendar）的事件各自更新 endTime。
     */
    private fun checkRealtimeCalendarRemoval(
        notificationKey: String,
        removalTime: Long,
        packageName: String,
        channelId: String?
    ) {
        if (!AppPreferences.isRealtimeCalendarEnabled(this)) {
            CalendarExportLog.log(packageName, "removal_skipped", "disabled")
            return
        }

        // 取出所有 packageName/channelId 匹配且含 REMOVED 的 CALENDAR_EXPORT rule
        val applicableRules = RuleEngine.getRules(ActionType.CALENDAR_EXPORT).filter { rule ->
            rule.packageName == packageName &&
                (rule.channelId == null || rule.channelId == channelId) &&
                EventType.REMOVED.name in rule.eventTypes
        }
        if (applicableRules.isEmpty()) {
            CalendarExportLog.log(packageName, "removal_skipped", "no REMOVED in rule")
            return
        }

        // 1. 嘗試用記憶體 map 中已記錄的 (calendarId, eventId)
        val tracked = calendarExportMap.remove(notificationKey).orEmpty()

        // 2. Process 重啟後 map 為空 → 對每條 applicable rule 的 calendarId 各自 findEventByNotificationKey
        val targets: List<Pair<Long, Long>> = if (tracked.isNotEmpty()) {
            tracked
        } else {
            applicableRules
                .mapNotNull { (it.action as? RuleAction.CalendarExport)?.calendarId }
                .distinct()
                .mapNotNull { calId ->
                    if (!applyTargetAccount(calId)) return@mapNotNull null
                    val eId = calendarExporter.findEventByNotificationKey(calId, notificationKey)
                    if (eId > 0) calId to eId else null
                }
        }

        if (targets.isEmpty()) {
            CalendarExportLog.log(packageName, "removal_skipped", "no calendar event found")
            return
        }

        for ((calId, eventId) in targets) {
            // 不同 calendar 可能屬不同帳號，每筆事件更新前重設 target account
            if (!applyTargetAccount(calId)) {
                CalendarExportLog.log(packageName, "end_time_failed",
                    "cal=$calId eventId=$eventId target missing")
                continue
            }
            val success = calendarExporter.updateCalendarEventEndTime(eventId, removalTime)
            if (success) {
                CalendarExportLog.log(packageName, "end_time_updated", "cal=$calId eventId=$eventId")
            } else {
                CalendarExportLog.log(packageName, "end_time_failed", "cal=$calId eventId=$eventId")
            }
        }
    }

    /**
     * 檢查是否需要觸發持續提醒
     *
     * 僅 POSTED/UPDATED 觸發（在 processNotification 的 eventType != INITIAL 區塊呼叫）。
     */
    private fun checkPersistentAlert(
        display: NotificationDisplay,
        matchCtx: MatchContext,
        sbn: StatusBarNotification,
        eventType: EventType
    ) {
        val rule = RuleEngine.findMatchingRule(ActionType.PERSISTENT_ALERT, matchCtx) ?: return
        val action = rule.action as RuleAction.PersistentAlert
        val appName = NotificationContentHelper.appName(this, display.packageName)
        val actions = sbn.notification.actions
            ?.filter { it.remoteInputs.isNullOrEmpty() }
            ?.toTypedArray()

        alertManager.startAlert(AlertData(
            notificationKey = display.notificationKey,
            title = "[$appName] ${NotificationContentHelper.displayTitle(display)}",
            text = display.text,
            soundUri = action.soundUri,
            vibrate = action.vibrate,
            audioStream = action.audioStream,
            appName = appName,
            packageName = display.packageName,
            eventType = eventType.name,
            timestamp = display.captureTime,
            subText = display.subText,
            bigText = display.bigText,
            contentIntent = sbn.notification.contentIntent,
            actions = actions
        ))
    }

    /**
     * 檢查是否需要複製通知內容到剪貼簿
     *
     * 無 regex：複製 title + 最完整內容（bigText ?: text）
     * 有 regex：對每個匹配欄位提取所有 capture group，各欄位獨立複製到剪貼簿
     */
    private suspend fun checkClipboardCopy(packageName: String, matchCtx: MatchContext) {
        val rule = RuleEngine.findMatchingRule(ActionType.CLIPBOARD_COPY, matchCtx) ?: return
        val keywordMatcher = rule.matchers.filterIsInstance<Matcher.Keyword>().firstOrNull()
        // ClipboardManager 操作需在主線程
        val count = kotlinx.coroutines.withContext(Dispatchers.Main) {
            ClipboardCopyHelper.copyFromMatchContext(
                this@NotificationCaptureService, matchCtx.title, matchCtx.text, matchCtx.bigText, matchCtx.subText, keywordMatcher
            )
        }
        if (count > 0) Log.d(TAG, "Clipboard copy: $count entries from $packageName")
    }

    /**
     * 停止持續提醒（供 AlertStopReceiver 呼叫）
     */
    fun stopPersistentAlert() {
        alertManager.stopAlert()
    }

    /**
     * 檢查是否需要自動清除通知
     *
     * 通知已記錄到 DB 後呼叫，僅影響狀態列顯示。
     * POSTED 和 UPDATED 都檢查；UPDATED 時重設延遲計時器。
     */
    private fun checkAutoDismiss(sbn: StatusBarNotification, rankingMap: RankingMap?, eventType: EventType) {
        val key = ApiVersionHelper.getNotificationKey(sbn)
        val channelId = if (ApiVersionHelper.supportsNotificationChannel())
            sbn.notification.channelId else null

        // 建構含 content + channel 屬性的 MatchContext
        val dismissExtras = sbn.notification.extras
        val dismissRankInfo = getRankingInfo(key, rankingMap)
        val dismissMatchCtx = MatchContext(
            packageName = sbn.packageName,
            channelId = channelId,
            eventType = eventType,
            title = dismissExtras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString(),
            text = dismissExtras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString(),
            bigText = dismissExtras?.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString(),
            subText = dismissExtras?.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString(),
            channelImportance = dismissRankInfo.importance,
            channelGroupId = dismissRankInfo.groupId,
            flags = sbn.notification.flags
        )

        val rule = RuleEngine.findMatchingRule(
            ActionType.AUTO_DISMISS, dismissMatchCtx
        ) ?: return

        // 取消既有排程（UPDATED 時重設計時器）
        pendingDismissJobs.remove(key)?.cancel()

        val delayMs = (rule.action as RuleAction.AutoDismiss).delayMs
        if (delayMs <= 0) {
            try {
                cancelNotification(key)
                Log.d(TAG, "Auto-dismissed notification immediately: $key")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to auto-dismiss notification: $key", e)
            }
        } else {
            pendingDismissJobs[key] = serviceScope.launch {
                delay(delayMs)
                // 確認通知仍在活躍列表中
                val active = try { activeNotifications } catch (e: Exception) { null }
                if (active?.any { ApiVersionHelper.getNotificationKey(it) == key } == true) {
                    try {
                        cancelNotification(key)
                        Log.d(TAG, "Auto-dismissed notification after ${delayMs}ms: $key")
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to auto-dismiss notification: $key", e)
                    }
                }
                pendingDismissJobs.remove(key)
            }
        }
    }
}
