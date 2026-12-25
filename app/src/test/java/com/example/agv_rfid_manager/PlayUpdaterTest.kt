package com.example.agv_rfid_manager

import com.example.agv_rfid_manager.device.UpdStep
import com.example.agv_rfid_manager.device.percentOf
import com.example.agv_rfid_manager.device.updateStepOf
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayUpdaterTest {
    @Test
    fun step_from_availability() {
        assertEquals(UpdStep.LATEST, updateStepOf(UpdateAvailability.UPDATE_NOT_AVAILABLE, InstallStatus.UNKNOWN))
        assertEquals(UpdStep.AVAILABLE, updateStepOf(UpdateAvailability.UPDATE_AVAILABLE, InstallStatus.UNKNOWN))
        assertEquals(UpdStep.FAILED, updateStepOf(UpdateAvailability.UNKNOWN, InstallStatus.UNKNOWN))
    }

    @Test
    fun running_or_finished_download_wins() {
        val inProgress = UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS
        assertEquals(UpdStep.DOWNLOADING, updateStepOf(inProgress, InstallStatus.PENDING))
        assertEquals(UpdStep.DOWNLOADING, updateStepOf(UpdateAvailability.UPDATE_AVAILABLE, InstallStatus.DOWNLOADING))
        assertEquals(UpdStep.READY, updateStepOf(inProgress, InstallStatus.DOWNLOADED))
        assertEquals(UpdStep.AVAILABLE, updateStepOf(inProgress, InstallStatus.CANCELED))
    }

    @Test
    fun percent() {
        assertEquals(0, percentOf(0, 0))  // 전체 크기를 아직 모름
        assertEquals(50, percentOf(1_500_000_000, 3_000_000_000))
        assertEquals(100, percentOf(5, 4))
    }
}
