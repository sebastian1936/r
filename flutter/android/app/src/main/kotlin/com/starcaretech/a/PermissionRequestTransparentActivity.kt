package com.starcaretech.a

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log

/**
 * 开机全自动恢复（实验）：由 boot 自动流程在锁屏之上拉起本页时，
 * 30s 内没等到授权结果就自毁——开机早期 SystemUI/无障碍可能尚未就绪，
 * 自毁释放闸门后 MainService 会在 45s/90s 补弹全新一轮。
 * 用户手点通知进入（不带 EXT_BOOT_AUTO_CONSENT）不启用，永不替用户关窗。
 */
private const val BOOT_CONSENT_AUTO_FINISH_MS = 30_000L

/**
 * 等待本页成为有焦点的顶级窗口（解散锁屏动画/前台切换完成）后再弹系统框；
 * 焦点回调万一丢失，该兜底超时后也照样发起，避免永久挂起。
 */
private const val FOCUS_WAIT_FALLBACK_MS = 2_000L

/**
 * requestDismissKeyguard 在个别 ROM 上可能任何回调都不返回，
 * 该超时后回退旧路径（锁屏之上直弹+30s 自毁补弹），不死等。
 */
private const val DISMISS_FALLBACK_MS = 8_000L

/**
 * 系统确认框结果极速返回阈值：低于该耗时且无障碍本轮从未见到确认框窗口，
 * 判定为 ROM 静默拒弹（vivo Android16 实测 177ms 返回 resultCode=0），
 * 而非用户主动取消——前者安排有限自动重试，后者只保留通知等人。
 */
private const val SILENT_REJECT_FAST_RETURN_MS = 1_500L

/**
 * 发起系统录屏确认框的透明页。
 *
 * 单实例 + 全局闸门双保险（修复锁屏恢复后"点一个又一个"的弹窗风暴）：
 * - manifest launchMode=singleTask，重复启动只复用已存在实例；
 * - onCreate 必须先抢到 MainService 的全局授权闸门，抢不到直接 finish，
 *   杜绝亮屏 receiver/看门狗/多 startId 叠出多个确认框。
 *
 * 本页可能的来源：
 * 1. MainService 在 App 前台且亮屏解锁时自动拉起（已过门控）；
 * 2. 用户主动点击恢复通知（锁屏/后台场景的唯一入口，属用户行为）；
 * 3. 开机全自动恢复（实验）：无安全锁屏设备在锁屏之上被自动拉起，
 *    带 EXT_BOOT_AUTO_CONSENT，30s 无结果自毁以便服务补弹。
 */
class PermissionRequestTransparentActivity: Activity() {
    private val logTag = "permissionRequest"

    private val autoFinishHandler = Handler(Looper.getMainLooper())
    private val bootAutoFinish = Runnable {
        Log.i(logTag, "开机锁屏自动授权：${BOOT_CONSENT_AUTO_FINISH_MS}ms 内无结果，自毁以放行补弹")
        // onDestroy 会兜底 endConsentWait + endProjectionRequest，闸门随之释放
        finish()
    }

    /** 窗口焦点迟迟不来时兜底发起，避免解散锁屏后卡在本页不弹框 */
    private val focusFallback = Runnable {
        if (launchPendingFocus && !captureLaunched) {
            Log.i(logTag, "等待窗口焦点 ${FOCUS_WAIT_FALLBACK_MS}ms 超时，直接发起录屏确认框")
            traceDiag("焦点兜底 ${FOCUS_WAIT_FALLBACK_MS}ms 超时，直接发起确认框 entry=$recoveryEntry")
            launchCaptureIntent()
        }
    }

    /** requestDismissKeyguard 长时间无任何回调时回退旧路径 */
    private val dismissFallback = Runnable {
        if (!captureLaunched && !launchPendingFocus) {
            Log.i(logTag, "解散锁屏 ${DISMISS_FALLBACK_MS}ms 无回调，回退锁屏之上直弹")
            traceDiag("解散锁屏兜底 ${DISMISS_FALLBACK_MS}ms 无回调，回退锁屏之上直弹 entry=$recoveryEntry")
            scheduleCaptureAfterFocus()
        }
    }

    /** 统一诊断出口：所有透明页埋点进同一份 192KB 环形缓冲，手动上传即可回看 */
    private fun traceDiag(text: String) {
        runCatching {
            com.starcaretech.a.adb.AdbAuthManager.trace(applicationContext, "录屏透明页：$text")
        }
    }

    /**
     * 入口完整现场快照：谁拉的、有没有可信会话、闸门/锁屏/电源/前台/FSI 各是什么态，
     * 一条日志回答"透明页为什么被挡回/为什么弹不出框"，无需复现抓 logcat。
     */
    private fun traceEntrySnapshot(gate: String) {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        traceDiag(
            "入口快照 entry=$recoveryEntry gate=$gate " +
                "hasActive=${MainService.hasActiveProjection()} " +
                "locked=${km?.isKeyguardLocked} interactive=${pm?.isInteractive} " +
                "fg=${MainApplication.isAppForeground} " +
                "fsi=${EnvCheckManager.canUseFullScreenIntent(this)} " +
                "bootAuto=${intent.getBooleanExtra(EXT_BOOT_AUTO_CONSENT, false)}"
        )
    }

    /** 授权结果已交给 MainService 处理，闸门由服务端释放；否则本页销毁时自行释放 */
    private var handedOffToService = false

    /** 系统录屏确认框是否已发起（防焦点回调/兜底超时重复发起） */
    private var captureLaunched = false

    /** 已请求解散锁屏/等待成为顶级前台，窗口拿到焦点后再发起 */
    private var launchPendingFocus = false

    /** 本次拉起来源（notice/fg_auto/boot_auto/shell/unknown），MainService am start 时写入 */
    private var recoveryEntry: String = "unknown"

    /** 系统确认框发起时刻，onActivityResult 据此计算返回耗时识别极速静默拒绝 */
    private var captureLaunchElapsedMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(logTag, "onCreate PermissionRequestTransparentActivity: intent.action: ${intent.action}")

        if (intent.action != ACT_REQUEST_MEDIA_PROJECTION) {
            Log.i(logTag, "action 非法，关闭透明页")
            finish()
            return
        }
        // 最早打点：即使下方因会话已存活/闸门占用提前 finish，也要留下本页
        // 活动时刻——onTaskRemoved 副作用判定依赖它识别 ROM 的独立 task 清理
        MainService.noteTransparentActivityCreate()
        // 拉起来源：notice=通知点击/FSI 展开，fg_auto=前台自动，boot_auto=开机武装，shell=ADB 拉起
        recoveryEntry = intent.getStringExtra(EXT_RECOVERY_ENTRY) ?: "unknown"
        // 导出组件（供 ADB shell am start 无人值守拉起）后的来源审计：
        // referrer 为 null 是 shell/通知/内部启动的常态，仅留痕不拦截——
        // 本页不直接授予任何权限，最终系统确认框仍需人工/无障碍点击。
        runCatching {
            com.starcaretech.a.adb.AdbAuthManager.trace(
                applicationContext,
                "录屏透明页：onCreate referrer=${referrer?.toString() ?: "null"}"
            )
        }
        // 兜底防御：服务已持有有效录屏会话时（残留全屏通知误触、国产 ROM
        // 对全屏 Intent 的重复展开、多触发源重复 startActivity），绝不重弹
        // 系统确认框——重弹会新建 MediaProjection 顶掉正在进行的被控采集，
        // 并把整个 App 带到前台（MIUI/OriginOS 上表现为"一被远程就弹前台"）。
        // shell 无人值守入口采用激进口径：未验证会话只给 2s 宽限，锁屏 restore
        // 出的僵尸会话超 2s 即放行重授权（健康会话仍被保护，不会顶掉正常采集）。
        val hasActiveProjection = if (recoveryEntry == "shell") {
            MainService.hasActiveProjectionForShellEntry()
        } else {
            MainService.hasActiveProjection()
        }
        if (hasActiveProjection) {
            Log.i(logTag, "录屏会话已存活，忽略重复的授权请求，直接关闭透明页 entry=$recoveryEntry")
            traceEntrySnapshot("active_projection_finish")
            finish()
            return
        }
        if (!MainService.beginProjectionRequest()) {
            // 已有授权请求在途（重复实例/重入触发）：不做任何事直接关掉
            Log.i(logTag, "授权请求已在途，关闭重复的透明页")
            traceEntrySnapshot("gate_busy_finish")
            finish()
            return
        }
        traceEntrySnapshot("gate_acquired")
        traceDiag("开始授权流程（等待自动点击闸门 20s）")

        // 锁屏恢复场景：点亮屏幕并把本页显示在锁屏之上（无密码锁屏随后会用
        // requestDismissKeyguard 解散；有密码锁屏仍需先解锁，这是系统安全边界）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        val bootAutoConsent = intent.getBooleanExtra(EXT_BOOT_AUTO_CONSENT, false)
        if (bootAutoConsent) {
            Log.i(logTag, "开机自动授权：${BOOT_CONSENT_AUTO_FINISH_MS}ms 无结果将自毁")
            autoFinishHandler.postDelayed(bootAutoFinish, BOOT_CONSENT_AUTO_FINISH_MS)
        }

        // HyperOS Android16 实测：setShowWhenLocked/setTurnScreenOn 只作用于本页，
        // 不会传递给 startActivityForResult 拉起的系统 MediaProjection 确认
        // Activity——确认框不显示在锁屏之上，无障碍点击器无框可点；解锁瞬间
        // 挂起的请求还会被系统直接 resultCode=0 取消。对无密码（滑动/无）
        // 锁屏，官方 requestDismissKeyguard 可无需手势/凭据直接代码解散，
        // 在 onDismissSucceeded（解锁后的真前台）再发起确认框即可正常显示并被
        // 自动点击。有安全锁屏时回调立即取消，走旧路径（锁屏之上直弹）兜底。
        val keyguardManager =
            getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        // 无密码（滑动/无）锁屏：无论入口是开机武装、FSI 全屏通知展开还是用户
        // 手点通知，都先代码解散锁屏，解散成功后在真前台再弹系统确认框。
        // 有安全锁屏（PIN/图案/密码）绝不进此分支——系统安全边界不允许绕过，
        // 行为与旧版完全一致（最终由 MainService 门控拦在通知引导）。
        val secureLocked = MainService.isDeviceSecureLocked(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            keyguardManager?.isKeyguardLocked == true &&
            !secureLocked
        ) {
            try {
                com.starcaretech.a.adb.AdbAuthManager.trace(
                    applicationContext,
                    "录屏透明页：无密码锁屏，请求 requestDismissKeyguard（bootAuto=$bootAutoConsent）")
                Log.i(logTag, "无密码锁屏中（bootAuto=$bootAutoConsent），先请求代码解散锁屏")
                autoFinishHandler.postDelayed(dismissFallback, DISMISS_FALLBACK_MS)
                keyguardManager.requestDismissKeyguard(
                    this,
                    object : KeyguardManager.KeyguardDismissCallback() {
                        override fun onDismissSucceeded() {
                            com.starcaretech.a.adb.AdbAuthManager.trace(
                                applicationContext,
                                "锁屏已解散（onDismissSucceeded），真前台发起确认框")
                            Log.i(logTag, "锁屏已解散（onDismissSucceeded），准备在真前台发起录屏确认框")
                            scheduleCaptureAfterFocus()
                        }

                        override fun onDismissCancelled() {
                            // 理论上无密码锁屏不会走到；走到说明 ROM 行为变化，回退旧路径
                            com.starcaretech.a.adb.AdbAuthManager.trace(
                                applicationContext, "解散被取消，回退锁屏之上直弹")
                            Log.i(logTag, "解散锁屏被取消，回退锁屏之上直弹")
                            // ROM 取消 App API 解散时，已配对 ADB 可改走 shell wm 兜底
                            MainService.requestAdbDismissKeyguardExternal()
                            scheduleCaptureAfterFocus()
                        }

                        override fun onDismissError() {
                            com.starcaretech.a.adb.AdbAuthManager.trace(
                                applicationContext, "解散出错，回退锁屏之上直弹")
                            Log.w(logTag, "解散锁屏出错，回退锁屏之上直弹")
                            // vivo Android16 实测：requestDismissKeyguard 27ms 即
                            // onDismissError，且本页在锁屏上拿不到窗口焦点，纯焦点
                            // 兜底必然空转。已配对无线 ADB 时转 shell(uid 2000)
                            // wm dismiss-keyguard（WMS 级，无密码锁屏不受 App API 限制），
                            // 解散成功后本页焦点回调自然续上系统确认框；未配对则原样兜底。
                            MainService.requestAdbDismissKeyguardExternal()
                            scheduleCaptureAfterFocus()
                        }
                    }
                )
                return
            } catch (e: Exception) {
                com.starcaretech.a.adb.AdbAuthManager.trace(
                    applicationContext,
                    "requestDismissKeyguard 异常，回退锁屏之上直弹：${e.javaClass.simpleName}")
                Log.w(logTag, "requestDismissKeyguard 异常，回退锁屏之上直弹", e)
            }
        }

        // 有密码锁屏 / 未上锁 / SDK 低：保持旧路径
        scheduleCaptureAfterFocus()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 解散锁屏动画/前台切换完成、本页成为有焦点的顶级窗口后，
        // Android14+ 要求的"发起方可见前台"条件才真正满足，
        // 避免 USER_PRESENT 沿上 229ms 即被系统瞬拒。
        if (hasFocus && launchPendingFocus && !captureLaunched) {
            launchCaptureIntent()
        }
    }

    /**
     * 生命周期全链路埋点：下次日志可直接区分「FSI 未展开（页根本没 created）」
     * 「keyguard 清理（created→destroy 无 pause 之外信息）」「焦点丢失
     * （pause/stop 时序）」三类死因，无需再复现抓 logcat。
     */
    private fun lifecycleTrace(stage: String) {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        com.starcaretech.a.adb.AdbAuthManager.trace(
            applicationContext,
            "录屏透明页#$stage hasFocus=${hasWindowFocus()} finishing=$isFinishing " +
                "captureLaunched=$captureLaunched pendingFocus=$launchPendingFocus " +
                "locked=${km?.isKeyguardLocked}")
    }

    override fun onResume() {
        super.onResume()
        lifecycleTrace("onResume")
    }

    override fun onPause() {
        super.onPause()
        lifecycleTrace("onPause")
    }

    override fun onStop() {
        super.onStop()
        lifecycleTrace("onStop")
    }

    /**
     * 等本页拿到窗口焦点后再发起系统录屏确认框；焦点回调可能丢失，
     * [FOCUS_WAIT_FALLBACK_MS] 兜底超时直接发起。
     */
    private fun scheduleCaptureAfterFocus() {
        if (captureLaunched || isFinishing) return
        autoFinishHandler.removeCallbacks(dismissFallback)
        launchPendingFocus = true
        if (hasWindowFocus()) {
            launchCaptureIntent()
        } else {
            autoFinishHandler.removeCallbacks(focusFallback)
            autoFinishHandler.postDelayed(focusFallback, FOCUS_WAIT_FALLBACK_MS)
        }
    }

    private fun launchCaptureIntent() {
        if (captureLaunched || isFinishing) return
        captureLaunched = true
        launchPendingFocus = false
        autoFinishHandler.removeCallbacks(focusFallback)
        // 记录发起时刻：结果返回耗时是区分"用户取消"与"系统静默拒弹"的核心证据
        captureLaunchElapsedMs = SystemClock.elapsedRealtime()
        traceDiag("launchCaptureIntent 发起系统确认框 entry=$recoveryEntry")

        // 点击闸门在确认框真正发起时才开：解散锁屏/等焦点的耗时不吞 20s TTL
        InputService.beginConsentWait()

        val mediaProjectionManager =
            getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Android 14+ 默认弹"整个屏幕/单个应用"两段式选择框（多一步且
        // 无障碍自动点选标签在 HyperOS 等 ROM 上不可靠）。按官方文档用
        // createConfigForDefaultDisplay() 明确声明只投整个显示屏：
        // 系统跳过应用/整屏选择器，直接回到老样式的"立即开始/取消"
        // 单确认框，无障碍自动点击即可重新生效。
        // 最终一次"立即开始"用户确认是系统安全边界，无法用 API 跳过；
        // 忽略本 config 仍弹选择器的 ROM，由 InputService 的
        // handleProjectionChooser 兜底接管：自动点选整个屏幕→下一步→确认，
        // 找不到整屏选项时放弃点击等人处理，杜绝单应用授权零帧。
        val captureIntent =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                mediaProjectionManager.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForDefaultDisplay()
                )
            } else {
                mediaProjectionManager.createScreenCaptureIntent()
            }
        try {
            startActivityForResult(captureIntent, REQ_REQUEST_MEDIA_PROJECTION)
        } catch (e: Exception) {
            Log.w(logTag, "拉起系统录屏确认框失败，结束本轮授权", e)
            com.starcaretech.a.adb.AdbAuthManager.trace(
                applicationContext, "录屏透明页：拉起系统确认框异常 ${e.javaClass.simpleName}")
            InputService.endConsentWait()
            MainService.endProjectionRequest()
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        autoFinishHandler.removeCallbacks(bootAutoFinish)
        if (requestCode == REQ_REQUEST_MEDIA_PROJECTION) {
            // 系统确认框已有结果，立即关闭闸门（endConsentWait 内的结束汇总
            // 会输出 dialogEverSeen 与窗口快照，静态标志本身不复位，仍可读取）
            InputService.endConsentWait()
            if (resultCode == RESULT_OK && data != null) {
                traceDiag(
                    "授权成功 返回耗时=${SystemClock.elapsedRealtime() - captureLaunchElapsedMs}ms " +
                        "entry=$recoveryEntry"
                )
                // 授权成功：闸门保持到 MainService 处理完 ACT_INIT 再释放，
                // 防止处理间隙其它触发源又弹一个
                handedOffToService = true
                launchService(data)
            } else {
                // 失败定性：极速返回 + 无障碍本轮从未见到确认框窗口 = ROM 静默拒弹；
                // 框真实出现过则是用户取消/控件没识别到，只保留通知不自动重试
                val elapsed = SystemClock.elapsedRealtime() - captureLaunchElapsedMs
                val dialogSeen = InputService.wasProjectionDialogEverSeen()
                val silentReject = !dialogSeen && elapsed <= SILENT_REJECT_FAST_RETURN_MS
                traceDiag(
                    "授权失败 resultCode=$resultCode data=${data != null} " +
                        "返回耗时=${elapsed}ms dialogEverSeen=$dialogSeen " +
                        "silentReject=$silentReject entry=$recoveryEntry"
                )
                if (silentReject) {
                    // 交 Service 按上限/闸门/熔断安排有限重试，达上限转 reauth_silent_reject_fused
                    runCatching {
                        com.starcaretech.a.adb.DiagUploader.reportAsync(
                            applicationContext, "capture_stall", "reauth_silent_reject"
                        )
                    }
                    MainService.scheduleProjectionReauthRetryExternal()
                }
                setResult(RES_FAILED)
                MainService.endProjectionRequest()
            }
        }

        finish()
    }

    override fun onDestroy() {
        autoFinishHandler.removeCallbacks(bootAutoFinish)
        autoFinishHandler.removeCallbacks(focusFallback)
        autoFinishHandler.removeCallbacks(dismissFallback)
        // 用户没完成授权页面就被销毁（系统回收/按返回/开机自毁超时）：兜底释放闸门
        if (!handedOffToService) {
            InputService.endConsentWait()
            MainService.endProjectionRequest()
        }
        // 必须在 super.onDestroy() 前取窗口/锁屏状态，销毁后状态可能已翻转
        lifecycleTrace("onDestroy")
        super.onDestroy()
    }

    private fun launchService(mediaProjectionResultIntent: Intent) {
        Log.d(logTag, "Launch MainService")
        val serviceIntent = Intent(this, MainService::class.java)
        serviceIntent.action = ACT_INIT_MEDIA_PROJECTION_AND_SERVICE
        serviceIntent.putExtra(EXT_MEDIA_PROJECTION_RES_INTENT, mediaProjectionResultIntent)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }

}
