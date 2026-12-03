package com.example.agv_rfid_manager

import com.example.agv_rfid_manager.data.TagProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// 태그 명령 바이트는 현장 태그와의 약속: 값이 바뀌면 이 테스트가 깨져야 한다
class TagProtocolTest {
    private val uid = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

    @Test
    fun read_command_bytes() {
        assertArrayEquals(byteArrayOf(0x22, 0x20, 1, 2, 3, 4, 5, 6, 7, 8, 0x00), TagProtocol.readCommand(uid))
    }

    @Test
    fun write_command_bytes() {
        assertArrayEquals(
            byteArrayOf(0x22, 0x21, 1, 2, 3, 4, 5, 6, 7, 8, 0x00, '0'.code.toByte(), 'T'.code.toByte(), '0'.code.toByte(), '5'.code.toByte()),
            TagProtocol.writeCommand(uid, "0T05"),
        )
    }

    @Test
    fun write_command_pads_with_space_and_truncates() {
        val short = TagProtocol.writeCommand(uid, "0T5")
        assertArrayEquals(byteArrayOf('0'.code.toByte(), 'T'.code.toByte(), '5'.code.toByte(), 0x20), short.copyOfRange(11, 15))
        val long = TagProtocol.writeCommand(uid, "0T051")
        assertEquals(15, long.size)
        assertArrayEquals("0T05".toByteArray(Charsets.US_ASCII), long.copyOfRange(11, 15))
    }

    @Test
    fun parse_block_skips_status_and_keeps_alnum() {
        assertEquals("0T05", TagProtocol.parseBlock(byteArrayOf(0, '0'.code.toByte(), 'T'.code.toByte(), '0'.code.toByte(), '5'.code.toByte())))
        assertEquals("0T5", TagProtocol.parseBlock(byteArrayOf(0, '0'.code.toByte(), 'T'.code.toByte(), '5'.code.toByte(), 0x20)))
        assertEquals("", TagProtocol.parseBlock(byteArrayOf(0, 0, 0, 0, 0)))
        assertEquals("", TagProtocol.parseBlock(byteArrayOf(0)))
    }

    @Test
    fun ok_checks_status_byte() {
        assertFalse(TagProtocol.ok(null))
        assertFalse(TagProtocol.ok(byteArrayOf()))
        assertTrue(TagProtocol.ok(byteArrayOf(0, 1)))
        assertFalse(TagProtocol.ok(byteArrayOf(1, 0)))
    }

    @Test
    fun change_text_and_undo() {
        assertEquals("0T05", TagProtocol.changeText(null, "0T05"))
        assertEquals("= 0T05", TagProtocol.changeText("0T05", "0T05"))
        assertEquals("EMPTY → 0T05", TagProtocol.changeText("", "0T05"))
        assertEquals("0T01 → 0T05", TagProtocol.changeText("0T01", "0T05"))
        assertEquals("0T01", TagProtocol.undoCode("0T01", "0T05"))
        assertEquals("", TagProtocol.undoCode("0T05", "0T05"))
        assertEquals("", TagProtocol.undoCode("0T5", "0T05"))
        assertEquals("", TagProtocol.undoCode(null, "0T05"))
    }

    @Test
    fun verify_compares_exactly() {
        assertTrue(TagProtocol.verified("0T05", "0T05"))
        assertFalse(TagProtocol.verified("0T5", "0T05"))
    }
}
