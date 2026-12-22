package us.z1x.parale.capture

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock

internal enum class AnalysisLevel(val trackingEdge: Int, val points: Int, hz: Int, val photoEdge: Int) {
    LOW(320, 64, 5, 512),
    MEDIUM(480, 128, 10, 768),
    HIGH(640, 192, 15, 1024),
    ;

    val intervalNs = 1_000_000_000L / hz - 2_000_000L
}

internal class AnalysisCost(private val budgetNs: Long) {
    var level = AnalysisLevel.HIGH
        private set
    private var slow = 0
    private var fast = 0

    fun record(elapsedNs: Long, used: AnalysisLevel) {
        slow = if (used != AnalysisLevel.LOW && elapsedNs > budgetNs) slow + 1 else 0
        fast = if (used == level && level != AnalysisLevel.HIGH && elapsedNs < budgetNs / 2) fast + 1 else 0
        if (slow >= 3) {
            level = AnalysisLevel.entries[used.ordinal - 1]
            slow = 0
        } else if (fast >= 12) {
            level = AnalysisLevel.entries[level.ordinal + 1]
            fast = 0
        }
    }
}

internal class AnalysisLimit(context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val activity = context.getSystemService(ActivityManager::class.java)
    private val memory = ActivityManager.MemoryInfo()
    private var nextCheck = 0L
    private var limit: AnalysisLevel? = null

    @Synchronized
    fun current(): AnalysisLevel? {
        val now = SystemClock.elapsedRealtime()
        if (now >= nextCheck) {
            val thermal = power.currentThermalStatus
            activity.getMemoryInfo(memory)
            limit = when {
                thermal >= PowerManager.THERMAL_STATUS_SEVERE -> null
                thermal >= PowerManager.THERMAL_STATUS_MODERATE || activity.isLowRamDevice || memory.lowMemory -> AnalysisLevel.LOW
                thermal >= PowerManager.THERMAL_STATUS_LIGHT || memory.availMem < memory.threshold * 2 -> AnalysisLevel.MEDIUM
                else -> AnalysisLevel.HIGH
            }
            nextCheck = now + 2000
        }
        return limit
    }
}
