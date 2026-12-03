package com.example.agv_rfid_manager.data

// ISO 15693(NfcV) 태그 명령·응답 처리 (NfcV 없이 바이트만 다루는 부분, 단위 테스트 대상)
// 바이트 값을 바꾸면 현장 태그와 호환이 깨지므로 그대로 유지할 것
object TagProtocol {
    // 블록 0 읽기: 플래그 0x22(주소 지정), 명령 0x20(Read Single Block), UID 8바이트, 블록 번호 0
    fun readCommand(uid: ByteArray) = ByteArray(11).apply {
        this[0] = 0x22; this[1] = 0x20; System.arraycopy(uid, 0, this, 2, 8); this[10] = 0x00
    }

    // 블록 0 쓰기: 명령 0x21(Write Single Block), 데이터 4바이트 (모자라면 공백 0x20으로 채움, 넘치면 앞 4바이트만)
    fun writeCommand(uid: ByteArray, data: String): ByteArray {
        val blockData = data.toByteArray(Charsets.US_ASCII).let { b -> ByteArray(4) { i -> if (i < b.size) b[i] else 0x20.toByte() } }
        return ByteArray(15).apply {
            this[0] = 0x22; this[1] = 0x21; System.arraycopy(uid, 0, this, 2, 8); this[10] = 0x00; System.arraycopy(blockData, 0, this, 11, 4)
        }
    }

    // 응답 첫 바이트는 상태(0 = 성공), 나머지가 블록 데이터 (영문·숫자만 남김)
    fun parseBlock(res: ByteArray): String =
        String(res.copyOfRange(1, res.size), Charsets.US_ASCII).replace(Regex("[^A-Za-z0-9]"), "").trim()

    fun ok(res: ByteArray?) = res != null && res.isNotEmpty() && res[0].toInt() == 0

    // 이력 표기: 기존 → 신규 (마지막 토큰이 신규값이어야 이력 클릭 시 코드 불러오기가 동작함)
    fun changeText(oldData: String?, data: String): String = when {
        oldData == null -> data
        oldData == data -> "= $data"
        else -> "${oldData.ifEmpty { "EMPTY" }} → $data"
    }

    // 되돌리기 대상: 정상 4자리 코드이고 값이 바뀐 경우만
    fun undoCode(oldData: String?, data: String): String =
        if (oldData != null && oldData.length == 4 && oldData != data) oldData else ""

    // 쓰기 후 다시 읽은 값이 쓴 값과 같아야 확인 성공
    fun verified(readData: String, data: String) = readData == data
}
