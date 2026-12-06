package com.notificationmaster.data.filter

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.notificationmaster.core.filter.OrderBy

/**
 * FilterSpec → SupportSQLiteQuery
 *
 * matchers 經 [MatcherSqlTranslator] 翻譯為 WHERE fragment（AND 組合），
 * 加上 spec 自身的時間範圍 / deduplicate / orderBy / limit 控制。
 *
 * Plan 2：target 表 = `notification_events`（alias `e`）。
 * - deduplicate ON：每個 notification_key 取最新 event_time 對應的 event（單筆）
 * - deduplicate OFF：所有 events 各自一筆
 *
 * 時間範圍仍以 `post_time` 為比對基準（events 表本身有 post_time column，取自 sbn.postTime）。
 */
object EventFilterSqlBuilder {

    fun build(spec: EventFilterSpec): SupportSQLiteQuery = buildInternal(spec, count = false)

    fun buildCount(spec: EventFilterSpec): SupportSQLiteQuery = buildInternal(spec, count = true)

    private fun buildInternal(spec: EventFilterSpec, count: Boolean): SupportSQLiteQuery {
        val args = mutableListOf<Any?>()
        val where = StringBuilder("1=1")

        // Plan 2 W1：所有 query 排除 REMOVED event row（REMOVED 不顯示為 list row，
        // 改成「對前 row 的 attribute」 — 在 NotificationEnricher 計算 row.isRemoved 廣義屬性）
        where.append(" AND e.event_type != 'REMOVED'")

        // matchers
        val matcherFragment = MatcherSqlTranslator.toFragment(spec.matchers)
        if (matcherFragment.sql != "1=1") {
            where.append(" AND ").append(matcherFragment.sql)
            args.addAll(matcherFragment.args)
        }

        // 時間範圍
        if (spec.timeFrom != null) {
            where.append(" AND e.post_time >= ?")
            args.add(spec.timeFrom)
        }
        if (spec.timeTo != null) {
            where.append(" AND e.post_time <= ?")
            args.add(spec.timeTo)
        }

        val orderSql = orderBySql(spec.orderBy)
        // W23z：OFFSET 僅在有 limit 時附加（SQLite OFFSET 需 LIMIT 並用），供分頁 append
        val limitSql = if (spec.limit != null) {
            " LIMIT ${spec.limit.toInt()}" +
                if (spec.offset != null) " OFFSET ${spec.offset.toInt()}" else ""
        } else ""

        val sql = when {
            count && spec.deduplicate -> """
                SELECT COUNT(*) FROM (
                    SELECT e.notification_key FROM notification_events e
                    WHERE $where
                    GROUP BY e.notification_key
                )
            """.trimIndent()

            count && !spec.deduplicate -> """
                SELECT COUNT(*) FROM notification_events e
                WHERE $where
            """.trimIndent()

            // W25d：有 limit 時把 ORDER BY / LIMIT 推進子查詢 — 先在「每 key 最新列」上取前 N 個
            // id，外層只回表讀 N 列寬列。修前外層 `id IN (全部 unique key 的 id)` 會逐 id 回表
            // 讀出全部列（6,700+ 列 × 數 KB raw）再排序取 N。排序欄以 bare column 隨 MAX 列
            // 取值（SQLite 保證 bare column 取自 MAX 所在列），post_time / event_time 由覆蓋
            // index 提供；結果集與排序同修前（外層仍依原 orderSql 重排）
            spec.deduplicate && spec.limit != null -> """
                SELECT * FROM notification_events WHERE id IN (
                    SELECT id FROM (
                        SELECT e.id, e.${orderColumn(spec.orderBy)}, MAX(e.event_time) FROM notification_events e
                        WHERE $where
                        GROUP BY e.notification_key
                    )
                    $orderSql$limitSql
                )
                $orderSql
            """.trimIndent()

            spec.deduplicate -> """
                SELECT * FROM notification_events WHERE id IN (
                    SELECT id FROM (
                        SELECT e.id, MAX(e.event_time) FROM notification_events e
                        WHERE $where
                        GROUP BY e.notification_key
                    )
                )
                $orderSql$limitSql
            """.trimIndent()

            else -> """
                SELECT e.* FROM notification_events e
                WHERE $where
                $orderSql$limitSql
            """.trimIndent()
        }

        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }

    /** W25d：[orderBySql] 對應的欄位名（dedup 子查詢需帶出排序欄） */
    private fun orderColumn(orderBy: OrderBy): String = when (orderBy) {
        OrderBy.PostTimeDesc, OrderBy.PostTimeAsc -> "post_time"
        OrderBy.CaptureTimeDesc, OrderBy.CaptureTimeAsc -> "capture_time"
        OrderBy.EventTimeDesc, OrderBy.EventTimeAsc -> "event_time"
    }

    /**
     * W25d：附 `id` 次排序鍵 — 同時間值時順序確定，dedup 子查詢先取前 N 與外層重排一致、
     * OFFSET 分頁不跨頁重複／遺漏。單欄時間 index 本身依 (值, rowid) 排列，不影響 index 使用。
     */
    private fun orderBySql(orderBy: OrderBy): String = when (orderBy) {
        OrderBy.PostTimeDesc -> "ORDER BY post_time DESC, id DESC"
        OrderBy.PostTimeAsc -> "ORDER BY post_time ASC, id ASC"
        OrderBy.CaptureTimeDesc -> "ORDER BY capture_time DESC, id DESC"
        OrderBy.CaptureTimeAsc -> "ORDER BY capture_time ASC, id ASC"
        OrderBy.EventTimeDesc -> "ORDER BY event_time DESC, id DESC"
        OrderBy.EventTimeAsc -> "ORDER BY event_time ASC, id ASC"
    }
}
