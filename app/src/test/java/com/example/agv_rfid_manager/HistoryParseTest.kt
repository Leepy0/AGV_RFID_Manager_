package com.example.agv_rfid_manager

import com.example.agv_rfid_manager.data.CODE_RE
import com.example.agv_rfid_manager.data.HistKind
import com.example.agv_rfid_manager.data.dayLabel
import com.example.agv_rfid_manager.data.parseHistory
import com.example.agv_rfid_manager.data.pruneHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryParseTest {
    @Test
    fun dated_entry_splits_date_and_time() {
        val h = parseHistory("[2026-12-04 14:30:11] [READ] Data : 0T08")
        assertEquals("2026-12-04", h.date)
        assertEquals("14:30:11", h.time)
        assertEquals(HistKind.READ, h.kind)
        assertEquals("0T08", h.code)
    }

    @Test
    fun old_entry_without_date_keeps_time() {
        val h = parseHistory("[14:31:02] [WRITE+VERIFY OK] : 0T05 → 0T21")
        assertEquals("", h.date)
        assertEquals("14:31:02", h.time)
        assertEquals("0T21", h.code)
    }

    @Test
    fun code_format() {
        listOf("0T05", "FT12", "9B00").forEach { assertTrue(it, CODE_RE.matches(it)) }
        listOf("0t05", "0T5", "GT01", "0T0A", "00T05", "").forEach { assertFalse(it, CODE_RE.matches(it)) }
    }

    @Test
    fun prune_drops_older_than_7_days() {
        val list = listOf(
            "[2026-12-04 10:00:00] [READ] Data : 0T01",
            "[2026-11-27 10:00:00] [READ] Data : 0T02",  // 오늘-7일: 남김
            "[2026-11-26 23:59:59] [READ] Data : 0T03",  // 오늘-8일: 지움
            "[14:00:00] [READ] Data : 0T04",  // 날짜 없음: 남김
        )
        assertEquals(listOf(list[0], list[1], list[3]), pruneHistory(list, "2026-12-04"))
    }

    @Test
    fun prune_keeps_newest_100() {
        val list = List(150) { "[2026-12-04 10:00:00] [READ] Data : $it" } + List(10) { "[10:00:00] [READ] Data : x$it" }
        val kept = pruneHistory(list, "2026-12-04")
        assertEquals(list.take(100), kept)
        assertEquals(list.take(3), pruneHistory(list, "2026-12-04", maxCount = 3))
    }

    @Test
    fun prune_unchanged_returns_same_items() {
        val list = listOf("[2026-12-04 10:00:00] [SYSTEM] BOOT")
        assertEquals(list, pruneHistory(list, "2026-12-04"))
    }

    @Test
    fun day_label() {
        assertEquals("", dayLabel("2026-12-04", "2026-12-04", true))
        assertEquals("", dayLabel("", "2026-12-04", true))
        assertEquals("어제", dayLabel("2026-12-03", "2026-12-04", true))
        assertEquals("Yesterday", dayLabel("2026-12-03", "2026-12-04", false))
        assertEquals("12-02", dayLabel("2026-12-02", "2026-12-04", true))
        assertEquals("어제", dayLabel("2025-12-31", "2026-01-01", true))  // 해 넘김
        assertEquals("02-28", dayLabel("2026-02-28", "2026-03-02", false))
    }
}
