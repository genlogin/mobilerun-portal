package com.mobilerun.portal.genfarmer

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.mobilerun.portal.config.ConfigManager
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.update.RootShell
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tự gắn lại dịch vụ trợ năng khi máy đã nối server mà [MobilerunAccessibilityService] chưa chạy
 * ("Accessibility Service not ready").
 *
 * Xét dịch vụ có đang chạy THẬT không, không chỉ xem tên có trong cài đặt: cài đặt còn ghi tên mà dịch vụ đã rớt thì ghi
 * lại y hệt không có tác dụng (Android không thấy thay đổi), phải bỏ tên ra rồi ghi lại.
 *
 * Quyền: WRITE_SECURE_SETTINGS (RunDroid Desktop / máy chủ RunDroid cấp bằng `pm grant`), không có thì dùng root của ROM.
 */
object A11yGrantHeal {
    private const val TAG = "GenAgent/A11yHeal"

    /** Cờ của ROM: "0" = ROM chủ động tắt trợ năng của GenAgent, không tự bật lại. */
    private const val ROM_FLAG = "genfarmer_genagent_grant"
    private const val REBIND_GAP_MS = 1_000L
    private const val BIND_TIMEOUT_MS = 10_000L
    private const val RETRY_AFTER_MS = 30_000L

    /** Vừa mở app / vừa nối: chờ Android tự gắn dịch vụ trước đã. */
    private const val STARTUP_GRACE_MS = 3_000L

    private val asyncRunning = AtomicBoolean(false)
    private var lastFailureAtMs = 0L

    fun isRunning(): Boolean = MobilerunAccessibilityService.getInstance() != null

    /** Chữa ở nền. Gọi nhiều lần cùng lúc chỉ chạy một lần. */
    fun ensureAsync(context: Context) {
        if (isRunning() || !asyncRunning.compareAndSet(false, true)) return
        val app = context.applicationContext
        Thread({
            try {
                ensure(app)
            } finally {
                asyncRunning.set(false)
            }
        }, "GenAgentA11yHeal").start()
    }

    /** Trả true nếu trợ năng đang chạy (có sẵn hoặc vừa chữa được). Chặn luồng gọi, không gọi trên main thread. */
    fun ensure(context: Context): Boolean {
        if (isRunning()) return true
        return synchronized(this) {
            try {
                heal(context.applicationContext)
            } catch (e: Exception) {
                Log.w(TAG, "heal failed: ${e.message}")
                false
            }
        }
    }

    private fun heal(context: Context): Boolean {
        if (isRunning()) return true
        val config = ConfigManager.getInstance(context)
        val romFlag = Settings.Global.getString(context.contentResolver, ROM_FLAG)
        if (!shouldHeal(romFlag, config.reverseConnectionEnabled, config.noA11yMode)) return false
        val now = SystemClock.elapsedRealtime()
        if (lastFailureAtMs != 0L && now - lastFailureAtMs < RETRY_AFTER_MS) return false
        if (waitRunning(STARTUP_GRACE_MS)) return true

        val component = ComponentName(context, MobilerunAccessibilityService::class.java).flattenToString()
        val current = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
        val others = otherServices(current, context.packageName)
        Log.w(TAG, "accessibility not running (setting=$current), re-enabling")

        val written = writeServices(context, others) && run {
            Thread.sleep(REBIND_GAP_MS)
            writeServices(context, others + component)
        }
        val ok = written && waitRunning(BIND_TIMEOUT_MS)
        lastFailureAtMs = if (ok) 0L else SystemClock.elapsedRealtime()
        Log.i(TAG, "re-enable result: written=$written running=$ok")
        return ok
    }

    private fun writeServices(context: Context, services: List<String>): Boolean {
        val value = services.joinToString(":")
        if (canWriteSettings(context)) {
            try {
                val resolver = context.contentResolver
                Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, value)
                Settings.Secure.putString(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
                return true
            } catch (e: SecurityException) {
                Log.w(TAG, "direct write denied: ${e.message}")
            }
        }
        val put =
            if (value.isEmpty()) {
                "settings delete secure enabled_accessibility_services"
            } else {
                "settings put secure enabled_accessibility_services ${RootShell.quote(value)}"
            }
        return RootShell.exec("$put && settings put secure accessibility_enabled 1").isSuccess
    }

    private fun canWriteSettings(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    private fun waitRunning(timeoutMs: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!isRunning()) {
            if (SystemClock.elapsedRealtime() >= end) return false
            Thread.sleep(200)
        }
        return true
    }

    /** Chỉ tự bật cho máy đã được nối server (hoặc ROM yêu cầu), không đụng máy đang chạy chế độ không trợ năng. */
    internal fun shouldHeal(romFlag: String?, reverseConnectionEnabled: Boolean, noA11yMode: Boolean): Boolean =
        when {
            noA11yMode || romFlag == "0" -> false
            romFlag == "1" || romFlag == "full" -> true
            else -> reverseConnectionEnabled
        }

    internal fun otherServices(current: String?, ourPackage: String): List<String> =
        current.orEmpty().split(':').map { it.trim() }.filter { it.contains('/') && !it.startsWith("$ourPackage/") }
}
