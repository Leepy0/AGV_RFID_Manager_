package com.example.agv_rfid_manager

import com.example.agv_rfid_manager.data.HistKind
import com.example.agv_rfid_manager.data.parseHistory
import org.junit.Assert.assertEquals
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
}
