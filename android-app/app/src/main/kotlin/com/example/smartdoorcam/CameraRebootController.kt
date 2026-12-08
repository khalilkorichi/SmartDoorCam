package com.example.smartdoorcam

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.ceil

/**
 * Pure unit-testable math & Arabic copy helpers for persistent camera Soft Reboot tracking.
 * Uses monotonic elapsed milliseconds so backgrounding, screen rotation, or tab disposal
 * can never stall, reset, or drift the reboot progress countdown.
 */
object CameraRebootMath {
    const val DEFAULT_REBOOT_SECONDS: Int = 25
    const val DEFAULT_REBOOT_MS: Long = DEFAULT_REBOOT_SECONDS * 1000L

    fun computeRemainingSec(nowElapsedMs: Long, endsElapsedMs: Long): Int {
        val remMs = (endsElapsedMs - nowElapsedMs).coerceAtLeast(0L)
        if (remMs <= 0L) return 0
        return ceil(remMs / 1000.0).toInt().coerceAtLeast(1)
    }

    fun computeProgress(nowElapsedMs: Long, startedElapsedMs: Long, endsElapsedMs: Long): Float {
        val total = (endsElapsedMs - startedElapsedMs).coerceAtLeast(1L)
        val elapsed = (nowElapsedMs - startedElapsedMs).coerceIn(0L, total)
        return (elapsed.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    }

    fun formatBlockingConnectMessage(sending: Boolean, remainingSec: Int): String = when {
        sending -> "جاري إرسال أمر إعادة تشغيل الكاميرا — يرجى الانتظار"
        remainingSec > 0 -> "الكاميرا قيد إعادة التشغيل حالياً — يرجى الانتظار (${remainingSec}ث)"
        else -> "الكاميرا قيد إعادة التشغيل حالياً — يرجى الانتظار لحظة"
    }
}

@Immutable
data class CameraRebootState(
    val sending: Boolean = false,
    val countdownActive: Boolean = false,
    val remainingSec: Int = 0,
    val totalSec: Int = CameraRebootMath.DEFAULT_REBOOT_SECONDS,
    val progress: Float = 0f,
    val autoReconnectOnFinish: Boolean = false,
    val attentionPulseTick: Int = 0,
    val completionTick: Int = 0
) {
    val isRebooting: Boolean
        get() = sending || (countdownActive && remainingSec > 0)
}

/**
 * Process-scoped camera Soft Reboot state holder & countdown engine.
 * Survives ALL tab switches (HorizontalPager page disposal), sub-tab switches,
 * dialog dismissal, configuration changes, and app background/foreground transitions.
 */
object CameraRebootController {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(CameraRebootState())
    val state: StateFlow<CameraRebootState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    fun isRebootingNow(): Boolean = _state.value.isRebooting

    /** Pulses the bottom floating progress card when user attempts to connect while rebooting. */
    fun notifyUserTriedConnect() {
        if (!_state.value.isRebooting) return
        _state.update { it.copy(attentionPulseTick = it.attentionPulseTick + 1) }
    }

    /**
     * Starts a persistent soft reboot across the entire app lifecycle.
     * Safe against duplicate taps: if a reboot is already running, notifies user via [onFeedback]
     * and pulses the progress widget without issuing a second cloud restart command.
     */
    fun startReboot(
        context: Context,
        cfg: ServerConfig,
        autoReconnectOnFinish: Boolean = false,
        totalSeconds: Int = CameraRebootMath.DEFAULT_REBOOT_SECONDS,
        onFeedback: ((String) -> Unit)? = null
    ) {
        val current = _state.value
        if (current.isRebooting) {
            notifyUserTriedConnect()
            onFeedback?.invoke(
                CameraRebootMath.formatBlockingConnectMessage(current.sending, current.remainingSec)
            )
            return
        }

        val appCtx = context.applicationContext
        val safeTotalSec = totalSeconds.coerceIn(5, 120)
        val totalMs = safeTotalSec * 1000L

        _state.update {
            it.copy(
                sending = true,
                countdownActive = false,
                remainingSec = safeTotalSec,
                totalSec = safeTotalSec,
                progress = 0f,
                autoReconnectOnFinish = autoReconnectOnFinish
            )
        }

        activeJob?.cancel()
        activeJob = appScope.launch {
            val (ok, msg) = try {
                DoorRepository.restartCamera(appCtx, cfg)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Throwable) {
                false to "تعذر إرسال أمر إعادة التشغيل: ${e.message ?: "خطأ غير متوقع"}"
            }

            if (msg.isNotBlank()) onFeedback?.invoke(msg)

            if (!ok) {
                _state.update {
                    it.copy(
                        sending = false,
                        countdownActive = false,
                        remainingSec = 0,
                        progress = 0f,
                        autoReconnectOnFinish = false
                    )
                }
                return@launch
            }

            // Reset stale WebRTC/MQTT guard immediately & run monotonic countdown across all screens
            TuyaWebRtcMqttManager.resetGuardAfterReboot()
            val startedAt = SystemClock.elapsedRealtime()
            val endsAt = startedAt + totalMs

            _state.update {
                it.copy(
                    sending = false,
                    countdownActive = true,
                    remainingSec = safeTotalSec,
                    totalSec = safeTotalSec,
                    progress = 0f
                )
            }

            while (true) {
                val now = SystemClock.elapsedRealtime()
                val remSec = CameraRebootMath.computeRemainingSec(now, endsAt)
                val prog = CameraRebootMath.computeProgress(now, startedAt, endsAt)
                if (now >= endsAt || remSec <= 0) {
                    TuyaWebRtcMqttManager.resetGuardAfterReboot()
                    _state.update {
                        it.copy(
                            sending = false,
                            countdownActive = false,
                            remainingSec = 0,
                            progress = 1f,
                            completionTick = it.completionTick + 1
                        )
                    }
                    break
                }
                _state.update {
                    it.copy(
                        remainingSec = remSec,
                        progress = prog
                    )
                }
                delay(200L)
            }
        }
    }
}
