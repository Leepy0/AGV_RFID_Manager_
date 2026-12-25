package com.example.agv_rfid_manager.device

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.example.agv_rfid_manager.data.Keys
import com.example.agv_rfid_manager.data.RFIDStore
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class UpdStep { NONE, CHECKING, LATEST, AVAILABLE, DOWNLOADING, READY, FAILED }

// Play 조회 결과 → 화면 단계 (단위 테스트 대상)
fun updateStepOf(availability: Int, installStatus: Int): UpdStep = when {
    installStatus == InstallStatus.DOWNLOADED -> UpdStep.READY
    installStatus == InstallStatus.PENDING || installStatus == InstallStatus.DOWNLOADING -> UpdStep.DOWNLOADING
    availability == UpdateAvailability.UPDATE_AVAILABLE ||
        availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS -> UpdStep.AVAILABLE
    availability == UpdateAvailability.UPDATE_NOT_AVAILABLE -> UpdStep.LATEST
    else -> UpdStep.FAILED
}

fun percentOf(done: Long, total: Long): Int = if (total <= 0) 0 else (done * 100 / total).toInt().coerceIn(0, 100)

// Google Play 인앱 업데이트 (유연한 업데이트: 쓰는 동안 뒤에서 받고, 다 받으면 다시 시작해 설치).
// 확인·다운로드는 Play 스토어 앱이 하므로 이 앱에는 인터넷 권한이 필요 없다. Play에서 설치한 앱에서만 동작한다.
object PlayUpdater {
    private const val AUTO_INTERVAL_MS = 6 * 60 * 60 * 1000L
    private const val RETRY_INTERVAL_MS = 10 * 60 * 1000L  // 자동 확인 실패(오프라인 등) 뒤

    var step by mutableStateOf(UpdStep.NONE)
        private set
    var percent by mutableIntStateOf(0)
        private set
    var askRestart by mutableStateOf(false)  // "다시 시작" 창 표시
        private set

    private var manager: AppUpdateManager? = null
    private var newCode = 0
    private var nextAutoAt = 0L

    private val listener = InstallStateUpdatedListener { s ->
        when (s.installStatus()) {
            InstallStatus.PENDING, InstallStatus.DOWNLOADING -> {
                step = UpdStep.DOWNLOADING
                percent = percentOf(s.bytesDownloaded(), s.totalBytesToDownload())
            }
            InstallStatus.DOWNLOADED -> { step = UpdStep.READY; askRestart = true }
            InstallStatus.FAILED -> { step = UpdStep.FAILED; askRestart = false }
            InstallStatus.CANCELED -> { step = UpdStep.AVAILABLE; askRestart = false }
            else -> Unit
        }
    }

    // 프로세스에 하나만 두고 리스너도 한 번만 등록 (액티비티가 다시 만들어져도 진행 상태 유지)
    private fun manager(context: Context): AppUpdateManager = manager
        ?: AppUpdateManagerFactory.create(context.applicationContext).also { it.registerListener(listener); manager = it }

    // onResume마다 부른다. 태그를 댈 때마다 onResume이 오므로 간격을 두고 확인하고,
    // 쓰기 중(busy)에는 Play 창이 태그 감지를 가로막지 않게 확인하지 않는다
    fun autoCheck(activity: ComponentActivity, launcher: ActivityResultLauncher<IntentSenderRequest>, busy: () -> Boolean) {
        if (busy() || step == UpdStep.CHECKING || step == UpdStep.DOWNLOADING) return
        val now = SystemClock.elapsedRealtime()
        if (now < nextAutoAt) return
        nextAutoAt = now + AUTO_INTERVAL_MS
        manager(activity).appUpdateInfo
            .addOnSuccessListener { info ->
                if (step == UpdStep.CHECKING) return@addOnSuccessListener  // 그사이 직접 확인을 누름: 그쪽에서 처리
                show(info)
                if (step != UpdStep.AVAILABLE) return@addOnSuccessListener
                activity.lifecycleScope.launch {
                    // 한 번 거절한 버전은 자동으로 다시 묻지 않음 (설정 > 업데이트 확인에서는 가능)
                    val skipped = activity.RFIDStore.data.first()[Keys.UPD_SKIP] ?: 0
                    if (skipped == newCode) return@launch
                    if (busy() || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        nextAutoAt = 0L  // 지금은 못 물어봄: 다음 onResume에서 다시 확인
                        return@launch
                    }
                    startFlow(activity, info, launcher)
                }
            }
            // 자동 확인 실패(오프라인, Play 밖에서 설치 등)는 조용히 넘어감
            .addOnFailureListener {
                nextAutoAt = SystemClock.elapsedRealtime() + RETRY_INTERVAL_MS
                if (step == UpdStep.FAILED) step = UpdStep.NONE
            }
    }

    // 설정 > 업데이트 확인
    fun manualCheck(activity: ComponentActivity, launcher: ActivityResultLauncher<IntentSenderRequest>) {
        when (step) {
            UpdStep.READY -> { askRestart = true; return }
            UpdStep.CHECKING, UpdStep.DOWNLOADING -> return
            else -> step = UpdStep.CHECKING
        }
        manager(activity).appUpdateInfo
            .addOnSuccessListener { info ->
                show(info)
                if (step == UpdStep.AVAILABLE && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    startFlow(activity, info, launcher)
                }
            }
            .addOnFailureListener { e -> fail(activity, e) }
    }

    private fun show(info: AppUpdateInfo) {
        newCode = info.availableVersionCode()
        step = updateStepOf(info.updateAvailability(), info.installStatus())
        if (step == UpdStep.DOWNLOADING) percent = percentOf(info.bytesDownloaded(), info.totalBytesToDownload())
        if (step == UpdStep.READY) askRestart = true
    }

    // AppUpdateInfo는 한 번만 쓸 수 있어 창을 띄울 때마다 새로 조회한 것을 넘긴다
    private fun startFlow(context: Context, info: AppUpdateInfo, launcher: ActivityResultLauncher<IntentSenderRequest>) {
        try {
            val options = AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build()
            check(info.isUpdateTypeAllowed(options)) { "flexible update not allowed: ${info.getFailedUpdatePreconditions(options)}" }
            manager(context).startUpdateFlowForResult(info, launcher, options)
        } catch (e: Exception) {
            fail(context, e)
        }
    }

    // Play의 업데이트 확인 창 결과. 수락하면 이후 진행은 listener로 온다
    fun onFlowResult(activity: ComponentActivity, resultCode: Int) {
        when (resultCode) {
            Activity.RESULT_OK -> Unit
            Activity.RESULT_CANCELED -> {
                val code = newCode
                activity.lifecycleScope.launch { activity.RFIDStore.edit { it[Keys.UPD_SKIP] = code } }
            }
            else -> step = UpdStep.FAILED
        }
    }

    fun later() { askRestart = false }

    // 앱을 닫고 설치한 뒤 다시 연다
    fun restart(context: Context) {
        askRestart = false
        manager(context).completeUpdate().addOnFailureListener { e -> fail(context, e) }
    }

    private fun fail(context: Context, e: Exception) {
        CrashLogger.write(context, "WARN update", e)
        step = UpdStep.FAILED
    }
}
