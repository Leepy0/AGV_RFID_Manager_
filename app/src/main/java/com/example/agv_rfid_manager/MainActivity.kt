package com.example.agv_rfid_manager

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.ToneGenerator
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.TagLostException
import android.nfc.tech.NfcV
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.agv_rfid_manager.data.Keys
import com.example.agv_rfid_manager.data.PerfSetting
import com.example.agv_rfid_manager.data.RFIDStore
import com.example.agv_rfid_manager.data.SettingsState
import com.example.agv_rfid_manager.data.TagProtocol
import com.example.agv_rfid_manager.data.TagActions
import com.example.agv_rfid_manager.data.TagState
import com.example.agv_rfid_manager.data.TagStatus
import com.example.agv_rfid_manager.data.ThemeMode
import com.example.agv_rfid_manager.data.dataStore
import com.example.agv_rfid_manager.data.pruneHistory
import com.example.agv_rfid_manager.data.tr
import com.example.agv_rfid_manager.device.CrashLogger
import com.example.agv_rfid_manager.device.PerfMode
import com.example.agv_rfid_manager.device.PlayUpdater
import com.example.agv_rfid_manager.ui.MainApp
import com.example.agv_rfid_manager.ui.theme.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 정상 통신(연결·읽기·쓰기·확인)은 1초 안에 끝남. 이보다 오래 잡혀 있으면 멈춘 것으로 본다
private const val NFC_STUCK_MS = 3000L

class MainActivity : ComponentActivity(), TagActions {
    private var nfcAdapter: NfcAdapter? = null
    private var pendingIntent: PendingIntent? = null
    private var toneGenerator: ToneGenerator? = null
    private var autoLow = false

    private val tagState = TagState()
    private val settings = SettingsState()

    // Play 업데이트 확인 창 (결과를 받으려면 onCreate 전에 등록해야 함)
    private val updateLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        PlayUpdater.onFlowResult(this, it.resultCode)
    }

    private val isKor get() = settings.isKor

    // 입력칸 값은 바뀔 때마다가 아니라 화면을 떠날 때 한 번만 저장 (키 입력마다 파일 쓰기 방지)
    private var partsDirty = false

    // 태그 통신은 한 번에 하나씩 (연달아 두 번 감지돼도 겹치지 않게)
    // 통신이 응답 없이 멈추면 이후 태그를 전부 못 받아 앱 재시작이 필요했음 → 오래 멈춘 통신은 끊고 새 태그를 받는다
    private var nfcJob: Job? = null
    private var nfcStartedAt = 0L
    // 통신마다 감시: NFC_STUCK_MS 뒤에도 그 통신이 안 끝났으면 태그를 다시 대지 않아도 스스로 끊는다
    private var nfcWatchdog: Job? = null

    companion object {
        // 통신 중인 태그 연결은 프로세스 전체에서 하나만 추적 (액티비티 인스턴스가 아니라).
        // 뒤로가기로 액티비티가 종료되면 lifecycleScope와 감시가 함께 취소되는데, 멈춘 transceive는 IO 스레드에 그대로 남아
        // NFC 서비스가 그 연결에 묶인다 → 다시 실행한 새 액티비티에서 태그가 전혀 감지되지 않았음 (앱 강제 종료 전까지).
        @Volatile private var activeTech: NfcV? = null

        // 다른 스레드에서 close()하면 막혀 있던 transceive가 IOException으로 풀린다 (TagTechnology.close 명세).
        // 액티비티가 종료된 뒤에도 실행돼야 하므로 lifecycleScope가 아닌 별도 스레드에서 닫는다
        private fun closeTechAsync(tech: NfcV) {
            Thread({ try { tech.close() } catch (_: Exception) {} }, "nfc-close").start()
        }
    }

    private val nfcStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == NfcAdapter.ACTION_ADAPTER_STATE_CHANGED) {
                tagState.nfcEnabled = intent.getIntExtra(NfcAdapter.EXTRA_ADAPTER_STATE, NfcAdapter.STATE_OFF) == NfcAdapter.STATE_ON
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLogger.install(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        autoLow = PerfMode.detectLowEnd(this)

        // 태그 감지는 포그라운드 디스패치(인텐트 방식)로 받는다.
        // 리더 모드(enableReaderMode)는 삼성 One UI 8 이후 기기에서 ISO 15693 태그를 한 번 읽은 뒤 NFC 서비스가 죽는
        // 문제가 있어(v2.6.0에서 태그 인식 불가) 쓰지 않는다.
        val intent = Intent(this, javaClass).apply { addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP) }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_UPDATE_CURRENT
        pendingIntent = PendingIntent.getActivity(this, 0, intent, flags)

        // 화면이 보이는 동안 태그 감지 등록 유지 (armForegroundDispatch 설명 참고): 재개 직후 몇 번, 이후 3초마다
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                delay(300); armForegroundDispatch()
                delay(1000); armForegroundDispatch()
                while (true) { delay(3000); armForegroundDispatch() }
            }
        }

        lifecycleScope.launch {
            try {
                val prefs = RFIDStore.data.first()
                val saved = prefs[Keys.HISTORY] ?: ""
                if (saved.isNotEmpty()) tagState.history.addAll(saved.split("|"))
                addHistoryEntry("[SYSTEM] BOOT")
                tagState.part1 = TextFieldValue(prefs[Keys.PART1] ?: "0")
                tagState.part2 = prefs[Keys.PART2] ?: "T"
                tagState.part3 = TextFieldValue(prefs[Keys.PART3] ?: "00")

                RFIDStore.data.collect { p ->
                    settings.vib = p[Keys.VIB] ?: true
                    settings.sound = p[Keys.SOUND] ?: true
                    settings.autoVerify = p[Keys.AUTO_VERIFY] ?: true
                    settings.isKor = p[Keys.IS_KOR] ?: true
                    settings.cmdTypes = p[Keys.CMD_TYPES] ?: "TIOBD"
                    settings.showHistory = p[Keys.SHOW_HISTORY] ?: true
                    settings.volumeKey = p[Keys.VOLUME_KEY] ?: true
                    // 테마: 새 값 우선, 없으면 v1.x 다크 모드 값을 옮기고, 둘 다 없으면 시스템 설정
                    settings.themeMode = p[Keys.THEME_MODE]
                        ?: p[Keys.DARK_MODE]?.let { if (it) ThemeMode.DARK else ThemeMode.LIGHT }
                        ?: ThemeMode.SYSTEM
                    settings.perfMode = p[Keys.PERF_MODE] ?: PerfSetting.AUTO
                }
            } catch (e: CancellationException) {
                throw e  // 화면 회전·접기 등으로 액티비티가 다시 만들어질 때 정상적으로 취소되는 것 (오류 아님)
            } catch (e: Exception) {
                CrashLogger.write(this@MainActivity, "WARN prefs", e)
            }
        }

        setContent {
            val dark = when (settings.themeMode) {
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                else -> true
            }
            val low = when (settings.perfMode) {
                PerfSetting.LOW -> true
                PerfSetting.FULL -> false
                else -> autoLow
            }
            // 태그를 기다리는 동안(쓰기 대기·연속 쓰기)에만 화면이 꺼지지 않게
            val keepOn = tagState.status == TagStatus.WRITING || tagState.isContinuous
            LaunchedEffect(keepOn) {
                if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            // 상태바·내비게이션바 아이콘 색을 테마에 맞춤
            LaunchedEffect(dark) {
                val style = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            AppTheme(dark = dark, lowEffects = low, isKor = settings.isKor) {
                MainApp(tag = tagState, actions = this@MainActivity, settings = settings, autoLow = autoLow, onResetAll = ::resetAll, onCheckUpdate = { PlayUpdater.manualCheck(this@MainActivity, updateLauncher) })
            }
        }
    }

    // ---------- TagActions ----------
    override fun setPart1(v: TextFieldValue) { tagState.part1 = v; partsDirty = true }
    override fun setPart2(v: String) { tagState.part2 = v; partsDirty = true }
    override fun setPart3(v: TextFieldValue) { tagState.part3 = v; partsDirty = true }

    private fun savePartsIfDirty() {
        if (!partsDirty) return
        partsDirty = false
        val p1 = tagState.part1.text; val p2 = tagState.part2; val p3 = tagState.part3.text
        lifecycleScope.launch { RFIDStore.edit { it[Keys.PART1] = p1; it[Keys.PART2] = p2; it[Keys.PART3] = p3 } }
    }

    // I·O 길게 눌러 전환: 손가락에 가려 글자가 안 보이므로 진동 두 번으로 알림 (시스템 터치 진동 설정과 무관, 앱 진동 설정은 따름)
    override fun swapFeedback() {
        if (!settings.vib) return
        try {
            val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 40, 60, 40), -1))
        } catch (e: Exception) {
            CrashLogger.write(this, "WARN vibrate", e)
        }
    }

    override fun requestWrite(code: String) {
        tagState.targetCode = code
        tagState.status = TagStatus.WRITING
    }

    override fun setContinuous(on: Boolean) {
        if (on) tagState.contCount = 0
        else if (tagState.isContinuous && tagState.contCount > 0) {
            Toast.makeText(this, tr("t_cont_end", isKor).format(tagState.contCount), Toast.LENGTH_SHORT).show()
        }
        tagState.isContinuous = on
        if (!on) tagState.status = TagStatus.IDLE
    }

    // ---------- 볼륨 버튼 쓰기 ----------
    // 태그 화면에서 볼륨 버튼 = 맨 아래 버튼 한 번 누르기 (장갑·한 손 작업용). 그 밖의 화면에서는 원래대로 음량 조절
    private fun isVolumeKey(keyCode: Int) = keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
    private fun volumeKeyActive() = settings.volumeKey && tagState.tagScreenShown

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isVolumeKey(keyCode) || !volumeKeyActive()) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) {
            val code = tagState.fullCode
            when {
                tagState.isContinuous -> setContinuous(false)
                tagState.status == TagStatus.WRITING -> cancelWrite()
                code.length == 4 -> requestWrite(code)
                else -> return true  // 코드가 덜 입력됨: 아무것도 안 함 (음량도 안 바뀜)
            }
            window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
        }
        return true  // 누르고 있어도 음량이 바뀌지 않게 소비
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isVolumeKey(keyCode) && volumeKeyActive()) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun revertToWriting() {
        tagState.status = TagStatus.WRITING
    }

    override fun cancelWrite() {
        tagState.status = TagStatus.IDLE
    }

    override fun timeout() {
        addHistoryEntry("[${tr("e_time", isKor)}] ${tagState.targetCode}")
        setError(tr("err_time", isKor), tr("err_retry", isKor))
    }

    override fun clearHistory() {
        tagState.history.clear()
        lifecycleScope.launch { RFIDStore.edit { it[Keys.HISTORY] = "" } }
    }

    private fun resetAll() {
        tagState.history.clear()
        lifecycleScope.launch {
            RFIDStore.edit { it.clear() }
            dataStore.edit { it.clear() }
        }
    }

    // 날짜도 저장해야 전체 기록에서 날짜가 바뀌는 곳을 표시할 수 있음 (예전 기록은 시각만 있음)
    private fun now(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    private fun addHistoryEntry(entry: String) {
        val stamp = now()
        tagState.history.add(0, "[$stamp] $entry")
        // 보관 상한: 최근 7일 또는 100개 (부팅 때도 BOOT 기록을 추가하며 여기서 정리·저장됨)
        val kept = pruneHistory(tagState.history, stamp.take(10))
        if (kept.size != tagState.history.size) { tagState.history.clear(); tagState.history.addAll(kept) }
        // 메인 스레드에서 문자열로 복사 후 저장 (다른 스레드에서 리스트 순회 방지)
        val snapshot = tagState.history.joinToString("|")
        lifecycleScope.launch { RFIDStore.edit { it[Keys.HISTORY] = snapshot } }
    }

    // ---------- NFC ----------
    override fun onResume() {
        super.onResume()
        // 이전 인스턴스가 남긴 연결 정리 (이 인스턴스의 통신이 없는데 연결이 남아 있으면 끊긴 액티비티의 것)
        if (nfcJob?.isActive != true) activeTech?.let { activeTech = null; closeTechAsync(it) }
        ContextCompat.registerReceiver(this, nfcStateReceiver, IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        nfcAdapter?.let { tagState.nfcEnabled = it.isEnabled }
        armForegroundDispatch()
        PlayUpdater.autoCheck(this, updateLauncher) { tagState.status == TagStatus.WRITING || tagState.isContinuous || nfcJob?.isActive == true }
    }

    // 포그라운드 디스패치 등록 (덮어쓰기라 여러 번 불러도 됨, disable 없이 바로 바꾸므로 그 사이 태그를 놓치지 않음).
    // 등록은 앱 전체에 하나뿐이라, 화면에 보이는데도 등록이 풀리는 경우가 있었다 (Z폴드8·Android 17, 홈/뒤로가기 후 최근 앱으로 재실행 → 태그에 아무 반응 없음):
    //  - NFC 서비스는 앱이 백그라운드로 갔다는 알림을 늦게 받아 처리하는데, 그게 재실행 뒤에 도착하면 방금 건 등록을 지운다
    //  - 이전 액티비티 인스턴스가 새 인스턴스보다 늦게 onPause되면 (폴더블 화면 전환 등) 그 해제가 새 등록을 지운다
    // → 화면이 보이는 동안 주기적으로, 그리고 포커스를 되찾을 때 다시 건다
    private fun armForegroundDispatch() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        try {
            nfcAdapter?.enableForegroundDispatch(this, pendingIntent, null, null)
        } catch (e: Exception) {
            CrashLogger.write(this, "WARN nfc arm", e)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) armForegroundDispatch()
    }

    // 감시로 끊은 뒤 태그 감지 자체가 끊겼을 수 있어 포그라운드 디스패치를 다시 건다 (onResume과 같은 인자)
    private fun restartForegroundDispatch() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        try {
            nfcAdapter?.let {
                it.disableForegroundDispatch(this)
                it.enableForegroundDispatch(this, pendingIntent, null, null)
            }
        } catch (e: Exception) {
            CrashLogger.write(this, "WARN nfc dispatch", e)
        }
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(nfcStateReceiver)
        nfcAdapter?.disableForegroundDispatch(this)
        savePartsIfDirty()
    }

    override fun onStop() {
        releaseNfc()
        super.onStop()
    }

    // 태그 통신은 블로킹 I/O라 메인 스레드에서 하면 화면이 멈춤 → IO 스레드에서 처리하고 결과만 메인에 반영
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val tag: Tag = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
        }) ?: return
        // 감시가 놓친 경우의 백업: 끊긴 통신은 isActive가 false라 같은 멈춤을 두 번 끊지 않음
        if (nfcJob?.isActive == true) {
            val busyMs = SystemClock.elapsedRealtime() - nfcStartedAt
            if (busyMs < NFC_STUCK_MS) return  // 통신 중에 같은 태그가 다시 감지된 것: 무시
            abortStuckNfc(busyMs)
        }
        val writing = tagState.status == TagStatus.WRITING || tagState.isContinuous
        val target = tagState.targetCode
        val verify = settings.autoVerify
        val kor = isKor
        nfcStartedAt = SystemClock.elapsedRealtime()
        val job = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                if (writing) writeAndVerifyTag(tag, target, verify, kor) else readTag(tag, kor)
            }
            applyResult(result)
        }
        nfcJob = job
        nfcWatchdog?.cancel()
        val watchdog = lifecycleScope.launch {
            delay(NFC_STUCK_MS)
            if (nfcJob !== job || !job.isActive) return@launch
            abortStuckNfc(SystemClock.elapsedRealtime() - nfcStartedAt)
            setError(tr("err_comm", isKor), tr("err_retry", isKor))  // 다른 통신 오류와 같은 화면 (연속 쓰기도 1초 뒤 쓰기 대기로 복귀)
            restartForegroundDispatch()
        }
        nfcWatchdog = watchdog
        job.invokeOnCompletion { watchdog.cancel() }  // 통신이 먼저 끝나면 감시 중지
    }

    // 멈춘 통신 끊기: 다른 스레드에서 close()하면 막혀 있던 transceive가 IOException으로 풀린다 (TagTechnology.close 명세)
    private fun abortStuckNfc(busyMs: Long) {
        CrashLogger.write(this, "WARN nfc stuck", IllegalStateException("tag I/O blocked ${busyMs}ms"))
        addHistoryEntry("[NFC RESET] ${busyMs / 1000}s")
        nfcJob?.cancel()  // 늦게 끝나도 결과는 화면에 반영하지 않음
        activeTech?.let { closeTechAsync(it) }
    }

    // 화면을 떠날 때(뒤로가기·홈·화면 꺼짐) 진행 중인 통신을 끊는다. onPause가 아닌 onStop에서 하는 이유:
    // 태그 감지 인텐트가 올 때마다 onPause→onNewIntent→onResume이 일어나므로 onPause에서 끊으면 정상 통신까지 끊긴다
    private fun releaseNfc() {
        nfcWatchdog?.cancel()
        nfcWatchdog = null
        nfcJob?.cancel()
        nfcJob = null
        activeTech?.let { activeTech = null; closeTechAsync(it) }
    }

    // 태그 통신 결과 (IO 스레드에서 만들어 메인 스레드에서 상태에 반영)
    private sealed interface TagResult {
        data class Read(val code: String) : TagResult
        data class Written(val code: String, val undoCode: String, val detail: String, val history: String) : TagResult
        data class Failed(val title: String, val detail: String, val history: String? = null) : TagResult
    }

    private fun applyResult(r: TagResult) {
        when (r) {
            is TagResult.Read -> {
                tagState.currentTag = r.code
                tagState.eventTime = now()
                tagState.status = TagStatus.READ_SUCCESS
                addHistoryEntry("[READ] Data : ${r.code}")
                playFeedback(true)
            }
            is TagResult.Written -> {
                tagState.currentTag = r.code
                tagState.prevCode = r.undoCode
                tagState.detail = r.detail
                tagState.eventTime = now()
                if (tagState.isContinuous) tagState.contCount++
                tagState.status = TagStatus.WRITE_SUCCESS
                addHistoryEntry(r.history)
                playFeedback(true)
            }
            is TagResult.Failed -> {
                r.history?.let { addHistoryEntry(it) }
                setError(r.title, r.detail)
            }
        }
    }

    private fun setError(title: String, detail: String) {
        tagState.errorTitle = title
        tagState.detail = detail
        tagState.eventTime = now()
        tagState.status = TagStatus.ERROR
        playFeedback(false)
    }

    // 명령 바이트·응답 해석은 TagProtocol (단위 테스트 대상)
    private fun commError(e: Exception, where: String, kor: Boolean): TagResult {
        // 태그 이탈(TagLost)은 정상 상황이라 제외하고 기록
        if (e !is TagLostException) CrashLogger.write(this, where, e)
        return TagResult.Failed(tr("err_comm", kor), if (e is TagLostException) tr("err_lost", kor) else tr("err_retry", kor))
    }

    private fun readTag(tag: Tag, kor: Boolean): TagResult {
        val nfcV = NfcV.get(tag) ?: return TagResult.Failed(tr("err_unsupp", kor), tr("err_unsupp_d", kor))
        activeTech = nfcV
        return try {
            nfcV.connect()
            val response = nfcV.transceive(TagProtocol.readCommand(tag.id))
            if (TagProtocol.ok(response)) TagResult.Read(TagProtocol.parseBlock(response)) else TagResult.Failed(tr("err_read", kor), tr("err_retry", kor))
        } catch (e: Exception) {
            commError(e, "WARN nfc read", kor)
        } finally {
            try { nfcV.close() } catch (_: Exception) {}
            if (activeTech === nfcV) activeTech = null
        }
    }

    private fun writeAndVerifyTag(tag: Tag, data: String, verify: Boolean, kor: Boolean): TagResult {
        val nfcV = NfcV.get(tag) ?: return TagResult.Failed(tr("err_unsupp", kor), tr("err_unsupp_d", kor))
        activeTech = nfcV
        return try {
            nfcV.connect()
            val readCmd = TagProtocol.readCommand(tag.id)

            // 쓰기 전 기존값 읽기 (실패해도 쓰기는 진행, 태그 이탈은 그대로 오류 처리)
            val oldData: String? = try {
                val r = nfcV.transceive(readCmd)
                if (TagProtocol.ok(r)) TagProtocol.parseBlock(r) else null
            } catch (e: TagLostException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val change = TagProtocol.changeText(oldData, data)
            val undoCode = TagProtocol.undoCode(oldData, data)

            val response = nfcV.transceive(TagProtocol.writeCommand(tag.id, data))

            when {
                !TagProtocol.ok(response) -> TagResult.Failed(tr("err_write", kor), tr("err_retry", kor))
                !verify -> TagResult.Written(data, undoCode, change, "[WRITE OK] : $change")
                else -> {
                    val readRes = nfcV.transceive(readCmd)
                    if (TagProtocol.ok(readRes)) {
                        val readData = TagProtocol.parseBlock(readRes)
                        if (TagProtocol.verified(readData, data)) TagResult.Written(data, undoCode, "$change · ${tr("verify_ok", kor)}", "[WRITE+VERIFY OK] : $change")
                        else TagResult.Failed(tr("err_verify", kor), "$data ≠ ${readData.ifEmpty { "EMPTY" }}", "[VERIFY ERR] : $data != $readData")
                    } else {
                        TagResult.Failed(tr("err_verify", kor), tr("err_retry", kor))
                    }
                }
            }
        } catch (e: Exception) {
            commError(e, "WARN nfc write", kor)
        } finally {
            try { nfcV.close() } catch (_: Exception) {}
            if (activeTech === nfcV) activeTech = null
        }
    }

    // ---------- 피드백 ----------
    private fun playFeedback(isSuccess: Boolean) {
        // 피드백 실패가 앱 종료로 이어지지 않도록 예외 차단
        if (settings.vib) {
            try {
                val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
                val duration = if (isSuccess) 100L else 1000L
                vibrator.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (e: Exception) {
                CrashLogger.write(this, "WARN vibrate", e)
            }
        }
        if (settings.sound) {
            try {
                // ToneGenerator 1개 재사용 (매번 생성하면 오디오 트랙이 누적되어 생성자에서 RuntimeException 발생)
                val tg = toneGenerator ?: ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100).also { toneGenerator = it }
                tg.startTone(if (isSuccess) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_CDMA_ABBR_ALERT, 200)
            } catch (e: Exception) {
                CrashLogger.write(this, "WARN tone", e)
                try { toneGenerator?.release() } catch (_: Exception) {}
                toneGenerator = null
            }
        }
    }

    override fun onDestroy() {
        releaseNfc()
        try { toneGenerator?.release() } catch (_: Exception) {}
        toneGenerator = null
        super.onDestroy()
    }
}
