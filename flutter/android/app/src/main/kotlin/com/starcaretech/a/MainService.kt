package com.starcaretech.a

import ffi.FFI

/**
 * Capture screen,get video and audio,send to rust.
 * Dispatch notifications
 *
 * Inspired by [droidVNC-NG] https://github.com/bk138/droidVNC-NG
 */

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.app.usage.UsageStatsManager
import android.app.PendingIntent.FLAG_IMMUTABLE
import android.app.PendingIntent.FLAG_UPDATE_CURRENT
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Configuration.ORIENTATION_LANDSCAPE
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.*
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
import android.view.WindowManager
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import org.json.JSONException
import org.json.JSONObject
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

const val DEFAULT_NOTIFY_TITLE = "Rust-Desk"
const val DEFAULT_NOTIFY_TEXT = "Service is running"
const val DEFAULT_NOTIFY_ID = 1
const val NOTIFY_ID_OFFSET = 100

// 锁屏保活：AlarmManager 在 Doze 下周期唤醒（exact alarm 在 Doze 下最小约 9 分钟一次）
// 实测小米9锁屏约1小时离线：MIUI 深度待机后 15 分钟唤醒常被推迟，取 Doze 允许的
// 最高频率 9 分钟，缩短离线空窗（每次唤醒仅做一次 UDP 重新注册，耗电可忽略）
const val KEEPALIVE_INTERVAL_MS = 9 * 60_000L
const val KEEPALIVE_ALARM_REQUEST_CODE = 2002
// 信令主动重连最小间隔，避免网络抖动时频繁重启 RendezvousMediator
const val MIN_MEDIATOR_RESTART_INTERVAL_MS = 30_000L

// 录屏授权循环弹窗熔断：会话建立后存活不足 20s 即死算"短命失效"，
// 60s 窗口内连续超过 2 次则停止自动拉起系统确认框，只保留通知供用户手动重试
const val PROJECTION_STABLE_LIFETIME_MS = 20_000L
const val PROJECTION_FUSE_WINDOW_MS = 60_000L
const val PROJECTION_FUSE_MAX_FAILURES = 2

/**
 * 零帧升级重授权的会话级熔断：startCapture 即武装等帧后，僵尸 projection
 * 经软重建耗尽 → 作废 token 重授权，整条链在本服务生命周期内最多自动跑
 * [ZERO_FRAME_REAUTH_MAX] 次；超过后只保留通知引导并节流上报，避免
 * "僵尸 token→静默恢复→再僵尸"无限空转（首批帧恢复后计数清零）。
 */
const val ZERO_FRAME_REAUTH_MAX = 2
/** 熔断后零帧现场的上报节流，避免看门狗每 tick 刷一条 */
const val ZERO_FRAME_FUSED_REPORT_INTERVAL_MS = 60_000L
/**
 * 内存 token 恢复僵尸作废阈值：同一授权 token 第 N 次内存恢复出的会话若在
 * onStop 时仍全程零帧（healthy 从未翻转），实锤 ROM 恢复代次硬上限
 * （vivo Android16 / HyperOS Android17 均实测第 3 代必僵尸），立即作废内存
 * 与落盘 token，后续直接走重新授权，不再复用必然僵尸的 token。
 * 新鲜用户授权成功后 memoryRestoreTotalCount 清零，按 token 重新计数。
 */
const val MEM_RESTORE_ZOMBIE_THRESHOLD = 2
/** ADB 解屏软失败（回读 keyguard 仍显示）的诊断上报节流 */
const val ADB_DISMISS_REPORT_INTERVAL_MS = 60_000L

/**
 * 新 projection 代次建立后、首帧到达前的"启动宽限"：宽限内未验证会话仍视为
 * 存活，防止刚授权成功、首批帧尚在路上（正常 1~2s）的新会话被重复授权请求
 * 顶掉；超过宽限仍零帧则按僵尸会话处理（与 [NO_FRAME_EVER_MS] 探针阈值对齐）。
 */
const val PROJECTION_UNVERIFIED_GRACE_MS = 6_000L
/**
 * ADB shell 无人值守入口的激进宽限：shell 链本身要跑 2~3s，到达透明页时
 * restore 出的会话至少已 2s 龄。该入口只保护"2s 内的极新会话"与已证实供帧的
 * 健康会话，超 2s 仍 unverified 一律放行重授权——避免锁屏僵尸把 shell 链永久挡在门外。
 */
const val SHELL_ENTRY_UNVERIFIED_GRACE_MS = 2_000L
/** 系统静默拒绝（确认框根本没弹出、resultCode=0 极速返回）后的自动重试上限 */
const val SILENT_REJECT_MAX_RETRIES = 2
/** 静默拒绝两次重试之间的间隔（透明页 30s 自毁与闸门 30s 兜底内可容纳两轮） */
const val SILENT_REJECT_RETRY_DELAY_MS = 3_000L
/** 判定"系统静默拒绝"的最大返回耗时：耗时低于此且确认框从未出现，视为 ROM 瞬拒 */
const val SILENT_REJECT_FAST_MS = 1_500L

// 开机全自动恢复录屏（实验，仅无安全锁屏设备）：BOOT_COMPLETED 后的武装窗口，
// 以及两次补弹延时（与透明页 30s 自毁、授权闸门 30s 兜底超时对齐）
const val BOOT_AUTO_PROMPT_WINDOW_MS = 150_000L
const val BOOT_AUTO_PROMPT_RETRY1_MS = 45_000L
const val BOOT_AUTO_PROMPT_RETRY2_MS = 90_000L

// 远程诊断 logcat 降噪：实测噪声占比 85%（212 行中 181 行）的系统/MIUI 框架 tag。
// 只屏蔽这几个实锤高频源，未知 tag 全保留。
private val NOISY_LOGCAT_TAGS = setOf(
    "AudioManager",          // 系统在本进程内每 2s 一次 getMode
    "A11yInputMethod",       // MIUI 输入法桥接噪声
    "ViewRootImplStubImpl",  // MIUI 窗口桩
    "DecorViewImmersiveImpl",// MIUI 沉浸式实现
    "MiuiNBIManagerImpl",    // MIUI 无关 binder 管理
    "FileUtils"              // MIUI 禁止写 mi_exception_log 的已知无害报错
)
// "MM-DD HH:MM:SS.mmm PID TID LEVEL TAG: msg"（logcat -v time）
private val LOGCAT_TAG_RE =
    Regex("""^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+\d+\s+\d+\s+[VDIWEF]\s+([^:]+):.*""")

// 帧停滞看门狗：仅在屏幕经历过「息屏→亮屏/解锁」或 VirtualDisplay onResumed
// 之后才开始判定（部分 ROM 静态画面本就不持续推帧，纯无帧不能作为判据）。
// tick 2s；恢复事件后 4s 一帧没来即判定采集链僵死；采集刚（重）建给 5s 宽限；
// 30s 窗口内最多软重建 2 次，仍无帧则判 projection 僵尸、走重新授权。
// 实际时间线（解锁后）：~6s 第一次软重建 → ~12s 第二次 → ~18s 重新授权
// （旧参数为 ~27s，主控用户等待过长容易主动断开）
const val FRAME_WATCHDOG_INTERVAL_MS = 2_000L
const val FRAME_STALL_THRESHOLD_MS = 4_000L
const val FRAME_STALL_GRACE_MS = 5_000L
const val STALL_REBUILD_WINDOW_MS = 30_000L
const val STALL_REBUILD_MAX = 2
/** beginAwaitingFrames 后追加的一次提前巡检延迟（与 tick 对齐，比等下个周期更快） */
const val STALL_RECHECK_DELAY_MS = 2_000L
// 无事件静默探针：息屏恢复后这么久仍无帧，且重建链未触发，主动上传诊断（只传一次）
const val SILENT_NO_FRAME_MS = 10_000L
// 亮屏宽限：屏幕从灭到亮后，正常 ROM 恢复 VirtualDisplay 供帧也需要 1~2s，
// 亮屏后该窗口内不做无帧探针上报，避免恢复途中的瞬时无帧被误报
const val SCREEN_ON_GRACE_MS = 5_000L
// 采集启动后零帧探针：startCapture 成功后这么久一帧都没收到（仅亮屏时判定），
// 覆盖"从未息屏、一连入就等待画面传输"的僵死场景（只上报、不重建）
const val NO_FRAME_EVER_MS = 6_000L
// VirtualDisplay.onResumed 若发生在本次采集启动后该窗口内，视为我们自己
// stop/start 切 surface 引起，不触发停滞判定（防止重连后静态桌面误重建）
const val SELF_RESUME_SUPPRESS_MS = 3_000L
// 主控连入时主动亮屏的持续时长：覆盖帧停滞看门狗两次软重建+升级窗口
// （最坏时间线约 18s），之后无人操作随系统正常灭屏；升级后透明页自身
// setTurnScreenOn 会接续亮屏；期间任意触摸事件再按原逻辑续 5s
const val SCREEN_WAKE_ON_CONNECT_MS = 20_000L
// 授权前（密码输入窗口）亮屏保活时长：纯密码模式下空密码试探不产生
// add_connection 事件，由 Rust on_open 的 pre_login_connection 提前通知。
// 必须显著大于被控/中继两侧 30s 静默断连阈值，给慢速手动输入留足余量；
// 授权成功后会被 30s 连入亮屏锁顶替，上限封顶避免异常耗电
const val SCREEN_WAKE_PRE_LOGIN_MS = 120_000L

const val MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_VP9

// video const

const val MAX_SCREEN_SIZE = 1200

const val VIDEO_KEY_BIT_RATE = 1024_000
const val VIDEO_KEY_FRAME_RATE = 30

class MainService : Service() {

    @Keep
    @RequiresApi(Build.VERSION_CODES.N)
    fun rustPointerInput(kind: Int, mask: Int, x: Int, y: Int) {
        // turn on screen with LEFT_DOWN when screen off
        if (!powerManager.isInteractive && (kind == 0 || mask == LEFT_DOWN)) {
            if (wakeLock.isHeld) {
                Log.d(logTag, "Turn on Screen, WakeLock release")
                wakeLock.release()
            }
            Log.d(logTag,"Turn on Screen")
            wakeLock.acquire(5000)
        } else {
            when (kind) {
                0 -> { // touch
                    InputService.ctx?.onTouchInput(mask, x, y)
                }
                1 -> { // mouse
                    InputService.ctx?.onMouseInput(mask, x, y)
                }
                else -> {
                }
            }
        }
    }

    @Keep
    @RequiresApi(Build.VERSION_CODES.N)
    fun rustKeyEventInput(input: ByteArray) {
        InputService.ctx?.onKeyEvent(input)
    }

    @Keep
    fun rustGetByName(name: String): String {
        return when (name) {
            "screen_size" -> {
                JSONObject().apply {
                    put("width",SCREEN_INFO.width)
                    put("height",SCREEN_INFO.height)
                    put("scale",SCREEN_INFO.scale)
                }.toString()
            }
            "is_start" -> {
                isStart.toString()
            }
            else -> ""
        }
    }

    @Keep
    fun rustSetByName(name: String, arg1: String, arg2: String) {
        when (name) {
            // Rust 服务端 on_open：TCP/中继连接刚建立、密码框还在主控端，
            // 此时还没有 add_connection 事件。息屏待机设备须在这一步就亮屏
            // 保活，否则用户慢慢输密码期间被控重新 Doze/被冻结，心跳静默 30s
            // 后连接被被控或中继静默掐断（主控提示"连接被对方关闭"）。
            "pre_login_connection" -> wakeUpScreenPreLogin()
            "collect_remote_log" -> {
                // arg1 = 64hex nonce；Rust 侧最多等 8s，实际工作放后台线程
                thread { collectRemoteLog(arg1) }
            }
            "add_connection" -> {
                try {
                    val jsonObject = JSONObject(arg1)
                    val id = jsonObject["id"] as Int
                    val username = jsonObject["name"] as String
                    val peerId = jsonObject["peer_id"] as String
                    val authorized = jsonObject["authorized"] as Boolean
                    val isFileTransfer = jsonObject["is_file_transfer"] as Boolean
                    val type = if (isFileTransfer) {
                        translate("Transfer file")
                    } else {
                        translate("Share screen")
                    }
                    if (authorized) {
                        if (!isFileTransfer) {
                            // 新连接到达：取消尚未执行的迟到 stop_capture，防止误杀新会话
                            keepAliveHandler.removeCallbacks(pendingStopCaptureRunnable)
                            // 被控息屏待机时先主动亮屏：否则采集链僵死后主控无画面、
                            // 无法产生触摸事件，旧逻辑的"触摸才亮屏"永远触发不了
                            wakeUpScreenOnConnect()
                            if (!isStart) {
                                startCapture()
                            }
                            // 夜间 ROM 回收后无障碍可能未绑定：不等 60s 轮询，
                            // 连入即恢复，成功后扳手菜单按键当场回来
                            healInputOnConnect()
                        }
                        onClientAuthorizedNotification(id, type, username, peerId)
                    } else {
                        loginRequestNotification(id, type, username, peerId)
                    }
                } catch (e: JSONException) {
                    e.printStackTrace()
                }
            }
            "update_voice_call_state" -> {
                try {
                    val jsonObject = JSONObject(arg1)
                    val id = jsonObject["id"] as Int
                    val username = jsonObject["name"] as String
                    val peerId = jsonObject["peer_id"] as String
                    val inVoiceCall = jsonObject["in_voice_call"] as Boolean
                    val incomingVoiceCall = jsonObject["incoming_voice_call"] as Boolean
                    if (!inVoiceCall) {
                        if (incomingVoiceCall) {
                            voiceCallRequestNotification(id, "Voice Call Request", username, peerId)
                        } else {
                            if (!audioRecordHandle.switchOutVoiceCall(mediaProjection)) {
                                Log.e(logTag, "switchOutVoiceCall fail")
                                MainActivity.flutterMethodChannel?.invokeMethod("msgbox", mapOf(
                                    "type" to "custom-nook-nocancel-hasclose-error",
                                    "title" to "Voice call",
                                    "text" to "Failed to switch out voice call."))
                            }
                        }
                    } else {
                        if (!audioRecordHandle.switchToVoiceCall(mediaProjection)) {
                            Log.e(logTag, "switchToVoiceCall fail")
                            MainActivity.flutterMethodChannel?.invokeMethod("msgbox", mapOf(
                                "type" to "custom-nook-nocancel-hasclose-error",
                                "title" to "Voice call",
                                "text" to "Failed to switch to voice call."))
                        }
                    }
                } catch (e: JSONException) {
                    e.printStackTrace()
                }
            }
            "stop_capture" -> {
                Log.d(logTag, "from rust:stop_capture")
                // 不立即执行：延迟防抖（见 pendingStopCaptureRunnable 注释）；
                // resumeWanted 推迟到真正执行时再清——被新连接取消则保留
                keepAliveHandler.removeCallbacks(pendingStopCaptureRunnable)
                keepAliveHandler.postDelayed(pendingStopCaptureRunnable, STOP_CAPTURE_DEBOUNCE_MS)
            }
            "half_scale" -> {
                val halfScale = arg1.toBoolean()
                if (isHalfScale != halfScale) {
                    isHalfScale = halfScale
                    updateScreenInfo(resources.configuration.orientation)
                }
                
            }
            else -> {
            }
        }
    }

    private var serviceLooper: Looper? = null
    private var serviceHandler: Handler? = null

    private val powerManager: PowerManager by lazy { applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager }
    /** 锁屏页（未解锁）期间镜像行为各 ROM 不一，帧看门狗此时不做停滞判定 */
    private val keyguardManager: KeyguardManager? by lazy {
        applicationContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    }
    private val wakeLock: PowerManager.WakeLock by lazy { powerManager.newWakeLock(PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "starcare:wakelock")}

    // "保持屏幕开启"：服务运行期间的常驻亮屏锁（不带 ACQUIRE_CAUSES_WAKEUP：
    // 只阻止屏幕超时熄灭，不主动点亮已关的屏；远程输入时由上面的 wakeLock
    // 临时点亮 5 秒）。释放时机与服务一致
    private var keepAwakeLock: PowerManager.WakeLock? = null

    // ---- 锁屏保活（跟随 MainService 生命周期：服务在=用户期望被控在线）----
    /** 常驻 CPU 锁：锁屏/Doze 下维持 Rust 心跳与信令线程运行 */
    private var cpuWakeLock: PowerManager.WakeLock? = null
    /** WiFi 高性能锁：防止锁屏后 WiFi 进入省电/断连；移动数据机型 acquire 亦无害 */
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val keepAliveHandler = Handler(Looper.getMainLooper())
    /** registerNetworkCallback 会对当前网络立即回调一次，首次无需触发重连 */
    @Volatile
    private var skipFirstNetworkEvent = true
    @Volatile
    private var lastMediatorRestartMs = 0L
    /** 上次拉起 WakeScreenActivity 时刻：10s 节流，防打洞/中继多 on_open 拉起风暴 */
    @Volatile
    private var lastWakeActivityMs = 0L
    private val networkRestartRunnable = Runnable { restartRendezvousMediator() }

    /**
     * 迟到 stop_capture 防抖：弱网下连接亚秒级断开重连时，Rust 侧旧连接的
     * remove 与新连接的 add 在不同线程执行且无全局顺序，stop_capture 可能晚于
     * 新连接的 add_connection 到达。延迟执行给新连接一个取消窗口，避免迟到的
     * stop 误杀刚建立的新采集会话——交错释放 surface 会连带触发 VirtualDisplay
     * 异常，被误判成授权失效后接受控制开关会被关闭。
     */
    private val pendingStopCaptureRunnable = Runnable {
        Log.i(logTag, "延迟 stop_capture 到期：期间无新连接，执行停止采集")
        resumeWanted = false
        stopCapture()
    }

    companion object {
        // Rust 侧跨线程轮询 is_start/is_ready、多线程写状态，需保证可见性
        @Volatile
        private var _isReady = false // media permission ready status
        @Volatile
        private var _isStart = false // screen capture start status
        private var _isAudioStart = false // audio capture start status

        /** 迟到 stop_capture 防抖窗口：覆盖弱网下断开→重连的亚秒级竞态 */
        private const val STOP_CAPTURE_DEBOUNCE_MS = 400L

        // 录屏授权失效时的全屏引导通知（区别于常驻前台服务通知 DEFAULT_NOTIFY_ID）
        const val RECOVERY_NOTIFY_ID = 2
        // 无障碍连入自愈失败的引导通知（区别于录屏恢复通知）
        const val INPUT_RECOVERY_NOTIFY_ID = 3

        /** ADB shell 无人值守自动恢复：两次发起的最小间隔（节流，需短于看门狗 ~18s 升级链） */
        private const val ADB_RECOVER_THROTTLE_MS = 12_000L
        /** 连续失败此次数后熔断，仅按探活间隔重试（无线调试可能被 ROM 关闭） */
        private const val ADB_RECOVER_MAX_FAILURES = 3
        /** 熔断后的探活间隔：给无线调试被重新打开留恢复窗口 */
        private const val ADB_RECOVER_PROBE_MS = 10 * 60_000L
        /**
         * restore 刚完成时跳过 shell 链的竞争窗口：
         * onProjectionInvalid 提交 ADB shell 异步脚本（需 ~2s 跑完 am start），
         * 亮屏广播几乎同时触发 restore → startCapture，shell 链晚到会被
         * PermissionRequestTransparentActivity.hasActiveProjection() 挡掉
         * （但 restore 出来的会话可能是僵尸）。窗口内让看门狗先判断再走 ADB。
         */
        private const val RESTORE_RACE_WINDOW_MS = 3_000L

        /**
         * onTaskRemoved 副作用判定窗口：透明授权页 onCreate 后该时长内收到的
         * onTaskRemoved，结合锁屏态视为 ROM 清理透明页独立 task 的副作用
         * （覆盖透明页 45s 授权闸门内被秒毁的全部已知场景）。
         */
        private const val TASK_REMOVED_TRANSPARENT_GRACE_MS = 45_000L

        /** 连入自愈两次尝试的最小间隔，防弱网重连/多个主控连入时重复扫描 */
        private const val INPUT_HEAL_THROTTLE_MS = 60_000L
        @Volatile
        private var lastInputHealElapsedMs = 0L
        val isReady: Boolean
            get() = _isReady
        val isStart: Boolean
            get() = _isStart
        val isAudioStart: Boolean
            get() = _isAudioStart

        /**
         * 服务当前是否已持有"可信任"的 MediaProjection 会话。
         * 供授权透明页在弹系统确认框前兜底：健康会话（已实际产出帧）或仍在
         * 启动宽限内的新会话存在时（残留全屏通知误触、重复 startActivity），
         * 直接放弃，绝不重弹确认框顶掉正在进行的被控采集。
         *
         * 关键：onStop 后用缓存 token 静默恢复出的会话在首帧验证前为
         * unverified 状态（vivo Android16 实测对象非 null 但永不供帧的僵尸），
         * 本判断对其返回 false，放行重新授权，不再被僵尸对象占坑封死。
         */
        fun hasActiveProjection(): Boolean = aliveInstance?.hasUsableProjection() ?: false

        /**
         * ADB shell 无人值守入口专用门控：口径比 [hasActiveProjection] 更激进，
         * 未验证会话只给 [SHELL_ENTRY_UNVERIFIED_GRACE_MS] 极短宽限。已证实供帧的
         * 健康会话仍被保护（不会重弹顶掉正常采集）；锁屏 restore 出的僵尸会话
         * 超 2s 即放行 shell 重授权，不再被 10s 级宽限挡在门外。
         */
        fun hasActiveProjectionForShellEntry(): Boolean =
            aliveInstance?.hasUsableProjection(aggressiveGrace = true) ?: false

        /**
         * 透明授权页识别到"系统静默拒绝"（确认框未展示即 resultCode=0 极速返回）
         * 后的有限自动重试入口：由存活 Service 实例按节流/熔断安排下一轮引导。
         * 无服务实例时内部短路，无副作用。
         */
        @JvmStatic
        fun scheduleProjectionReauthRetryExternal() {
            aliveInstance?.scheduleProjectionReauthRetry()
        }

        /**
         * 透明授权页 [android.app.KeyguardManager.requestDismissKeyguard] 被 ROM
         * 拒绝（vivo Android16 实测 onDismissError 27ms 即回）时的转发入口：
         * 由存活的 Service 实例走已配对无线 ADB，用 shell 的 wm dismiss-keyguard
         * （WMS 系统级能力，无密码锁屏不受 App API 限制）完成解散。
         * 无服务实例/未配对/有安全锁屏时内部自行短路，无副作用。
         */
        @JvmStatic
        fun requestAdbDismissKeyguardExternal() {
            aliveInstance?.requestAdbDismissKeyguard()
        }

        /** MainService 进程内存活事实：进程外看门狗（Job/无障碍）据此判断是否需要拉起 */
        @JvmStatic
        @Volatile
        var isServiceAlive: Boolean = false
            private set

        @JvmStatic
        fun markServiceAlive(alive: Boolean) {
            isServiceAlive = alive
            if (!alive) aliveInstance = null
        }

        /**
         * 自愈存活事实：start intent 能投递到本实例，即证明它当前必然存活。
         * 必需场景：destroy()->stopSelf() 后实例被 MainActivity 的 bindService
         * 保活（不走 onDestroy/onCreate），[isServiceAlive] 停留在 false；
         * 用户重新打开开关只经 onStartCommand，若不在此修正，无障碍看门狗会
         * 每分钟空转 startForegroundService（实测 WATCHDOG_RESTART 风暴 28 次），
         * 且反复启动还会把主线程卡 4~15s。
         */
        @JvmStatic
        fun noteInstanceAlive(instance: MainService) {
            isServiceAlive = true
            aliveInstance = instance
        }

        /** 当前进程内的服务实例（onCreate 置位，onDestroy 清空），供进程外
         *  周期锚点（JobScheduler 看门狗）在不经过 onStartCommand、不受
         *  Android12+ 后台启动 FGS 限制的情况下直接补一次保活心跳 */
        @Volatile
        private var aliveInstance: MainService? = null

        /**
         * 进程外锚点调用：服务存活则在实例上补保活心跳（续命 alarm +
         * 重连信令），返回 true；不存活返回 false，调用方应转而拉起服务。
         */
        @JvmStatic
        fun pokeKeepAliveIfAlive(): Boolean {
            val s = aliveInstance ?: return false
            s.handleKeepAliveTick("external-anchor")
            return true
        }

        /**
         * 全局录屏授权请求闸门：同一时刻只允许一个系统确认框在途。
         * 看门狗/亮屏 receiver/Activity 重建/多次 startId 等多个触发源，
         * 若不加串行会叠出多个透明 Activity（日志实锤"点一个又一个"），
         * 多授权实例互顶会话 + 并发 MediaCodec 最终 native 崩溃。
         */
        @Volatile
        private var projectionRequestInFlight = false
        private val projectionGateLock = Any()
        private val projectionGateHandler = Handler(Looper.getMainLooper())
        private const val PROJECTION_REQUEST_TIMEOUT_MS = 30_000L
        private val projectionGateTimeout = Runnable {
            // Activity 被系统杀死/回调丢失时兜底释放闸门，避免永久锁死
            synchronized(projectionGateLock) { projectionRequestInFlight = false }
        }

        /** 尝试占位授权请求；已有请求在途时返回 false（调用方应放弃本次弹窗） */
        fun beginProjectionRequest(): Boolean = synchronized(projectionGateLock) {
            if (projectionRequestInFlight) {
                false
            } else {
                projectionRequestInFlight = true
                projectionGateHandler.removeCallbacks(projectionGateTimeout)
                projectionGateHandler.postDelayed(
                    projectionGateTimeout,
                    PROJECTION_REQUEST_TIMEOUT_MS
                )
                true
            }
        }

        /** 授权请求结束（成功回传/用户取消/失败），释放闸门供下一次请求使用 */
        fun endProjectionRequest() = synchronized(projectionGateLock) {
            projectionGateHandler.removeCallbacks(projectionGateTimeout)
            projectionRequestInFlight = false
        }

        /**
         * 最近一次录屏透明授权页 onCreate 的 elapsedRealtime 时刻（0=本进程从未拉起）。
         * onTaskRemoved 真伪判据之一：透明页以独立 task（taskAffinity=""）运行，
         * 锁屏上被系统秒毁后，vivo 等 ROM 会把该 task 清理的 onTaskRemoved 投给
         * MainService，需与"用户划掉主任务"区分。
         */
        @Volatile
        private var lastTransparentActivityElapsedMs = 0L

        /** 透明授权页 onCreate 时打点，供 onTaskRemoved 副作用判定使用 */
        @JvmStatic
        fun noteTransparentActivityCreate() {
            lastTransparentActivityElapsedMs = SystemClock.elapsedRealtime()
        }

        // ---- 保持屏幕开启（由 Dart 设置项驱动，无需 Activity/悬浮窗，后台也生效）----
        @JvmStatic
        @Volatile
        private var pendingKeepScreenOn: Boolean = false

        private var keepAwakeInstance: MainService? = null

        /** Dart 侧设置变化/服务状态变化时调用；服务未启动时记录意愿，启动即生效 */
        @JvmStatic
        fun setKeepScreenOn(on: Boolean) {
            pendingKeepScreenOn = on
            keepAwakeInstance?.applyKeepScreenOn(on)
        }

        /**
         * 设备是否设置了安全锁屏（PIN/图案/密码）的静态版本：
         * 供无 Service 实例持有方（如 PermissionRequestTransparentActivity）判定。
         * 拿不到 KeyguardManager 或读取异常时一律按 true（安全侧）处理，
         * 保守不解散锁屏，避免在有密码设备上误触 requestDismissKeyguard。
         */
        @JvmStatic
        fun isDeviceSecureLocked(ctx: Context): Boolean {
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                ?: return true
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    km.isDeviceSecure
                } else {
                    @Suppress("DEPRECATION")
                    km.isKeyguardSecure
                }
            } catch (e: Exception) {
                Log.w("LOG_SERVICE", "静态读取锁屏安全状态失败，按有安全锁屏处理", e)
                true
            }
        }
    }

    private val logTag = "LOG_SERVICE"
    private val useVP9 = false
    private val binder = LocalBinder()

    private var reuseVirtualDisplay = Build.VERSION.SDK_INT > 33

    // video
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null

    /**
     * 进程内内存态授权 Intent（无人值守静默恢复首选）。
     * 部分国产 ROM（vivo Android16 实测）的授权结果 Intent 含 Binder，
     * Parcel marshall 落盘必然失败，但同进程持有原始 Intent 不受影响；
     * targetSdk=33 走 legacy 路径，onStop 被系统收回后仍可用它重新
     * getMediaProjection，全程无需 Activity/弹窗，绕开锁屏与后台 BAL 限制。
     * 进程被杀即失效，届时回退落盘缓存/恢复通知/ADB shell 自动链。
     */
    @Volatile
    private var inMemoryProjectionIntent: Intent? = null

    /** 服务主动销毁标记：为 true 时忽略系统迟到的 MediaProjection.onStop 回调 */
    @Volatile
    private var serviceDestroyed = false

    /**
     * 采集是否因录屏会话失效被打断（而不是客户端主动断开）。
     * 录屏重新就绪后据此自动续上采集，主控端无需重连、无需开关服务
     */
    @Volatile
    private var resumeWanted = false

    /** 当前 MediaProjection 会话建立时刻；区分"正常收回"与"建立即死" */
    @Volatile
    private var projectionEstablishedMs = 0L
    /** 时间窗口内连续短命失效次数与窗口起点（熔断自动弹窗用） */
    @Volatile
    private var shortLivedProjectionFailures = 0
    @Volatile
    private var projectionFailWindowStartMs = 0L
    /** 上次"连接时无录屏会话"引导时间（节流） */
    @Volatile
    private var lastCapturePromptMs = 0L
    /** 上次自动拉起授权页时间（3s 去抖，多触发源只发一次） */
    @Volatile
    private var lastAutoPromptMs = 0L
    /** 上次 ADB shell 无人值守自动恢复发起时刻（节流，含 mDNS/TLS 成本） */
    @Volatile
    private var lastAdbRecoverMs = 0L
    /** ADB shell 自动恢复连续失败次数（熔断：无线调试被 ROM 关闭时不空转） */
    @Volatile
    private var adbRecoverFailures = 0
    /** wm dismiss-keyguard/上滑执行后回读 keyguard 仍显示的连续次数（软失败，仅诊断不熔断） */
    @Volatile
    private var adbDismissIneffectiveCount = 0
    /** 上次解屏软失败诊断上报时刻（节流，避免每次 shell 链都上传） */
    @Volatile
    private var lastAdbDismissReportMs = 0L
    /** 上次内存/落盘 token 静默恢复成功时刻（用于 tryAdbShellAutoRecovery 竞争窗口门控） */
    @Volatile
    private var lastRestoreOkMs = 0L
    /** 本次进程内已完成的内存 token 静默恢复总次数（诊断用：识别 vivo 等 ROM 的恢复硬上限） */
    @Volatile
    private var memoryRestoreTotalCount = 0

    // ---- MediaProjection 健康度与代次（僵尸会话识别 + 重新授权放行）----
    /**
     * 当前 projection 会话是否已实际产出至少一帧。
     * false = 刚建立或 onStop 后缓存 token 静默恢复、尚未验证供帧能力（unverified）；
     * true  = 首帧到达，证实采集链健康。锁屏态 VirtualDisplay 本就不产帧，
     * 因此 unverified 不等于故障，但 unverified 会话不得阻止重新授权流程。
     */
    @Volatile
    private var projectionHealthy = false
    /** projection 代次：每次 applyProjection 成功自增，日志据此串联同一会话的 onStop/恢复/首帧 */
    @Volatile
    private var projectionGeneration = 0L
    /** 当前代次建立时刻与首帧到达时刻（首帧延迟统计，区分"僵尸"与"恢复慢"） */
    @Volatile
    private var projectionGenEstablishedMs = 0L
    @Volatile
    private var projectionGenFirstFrameMs = 0L
    /** 当前代次来源：consent=用户确认框，mem=内存 token 静默恢复，disk=落盘缓存，none=无会话 */
    @Volatile
    private var projectionOrigin = "none"
    /** 系统静默拒绝后的自动重试计数（用户完成一次有效授权即清零） */
    @Volatile
    private var silentRejectRetries = 0
    /** 已上报过 zombie_projection_suspect 的代次，同一代次只上报一次，防看门狗刷量 */
    @Volatile
    private var zombieReportedGeneration = -1L
    private val silentRejectHandler = Handler(Looper.getMainLooper())
    private val silentRejectRetryRunnable = object : Runnable {
        override fun run() {
            // 健康会话已恢复/在途闸门/熔断/服务关闭都会放弃本轮重试
            if (serviceDestroyed || projectionRequestInFlight || isProjectionFused()) return
            if (hasUsableProjection()) return
            Log.i(logTag, "静默拒绝自动重试：再次发起录屏授权引导（#$silentRejectRetries）")
            captureDiag("silent reject: 自动重试 #$silentRejectRetries 发起授权引导")
            requestMediaProjectionWithNotice()
        }
    }

    // ---- 开机全自动恢复录屏（实验，仅无安全锁屏设备）----
    // 重启后无密码（滑动/无）锁屏设备：BOOT_COMPLETED 武装一个短窗口，窗口内
    // 放宽 promptProjectionRecovery 的解锁/前台门控，直接把带
    // showWhenLocked+turnScreenOn 的授权透明页拉到锁屏之上，由无障碍自动点
    // 系统确认框。有 PIN/图案/密码的设备绝不武装（Android 安全边界）。
    @Volatile
    private var bootAutoPromptArmed = false
    private var bootAutoPromptDeadlineElapsed = 0L
    // 武装来源标记（"boot" | "watchdog"），随 EXT_RECOVERY_ENTRY 透传给透明页做诊断区分
    @Volatile
    private var bootAutoPromptSource = "boot"
    private val bootAutoPromptHandler = Handler(Looper.getMainLooper())
    private val bootAutoPromptRetryRunnable = object : Runnable {
        override fun run() {
            // 就绪/在途/熔断/窗口过期都会拦截补弹，杜绝锁屏弹窗风暴复发
            if (serviceDestroyed || !bootAutoPromptArmed ||
                SystemClock.elapsedRealtime() > bootAutoPromptDeadlineElapsed ||
                _isReady || mediaProjection != null ||
                projectionRequestInFlight || isProjectionFused()
            ) {
                return
            }
            Log.i(logTag, "开机自动恢复：补一次锁屏之上授权引导")
            requestMediaProjectionWithNotice()
        }
    }

    /**
     * 亮屏/解锁监听：国产 ROM 普遍在锁屏后停止 MediaProjection 会话，
     * 亮屏时先用缓存 token 静默恢复（targetSdk33 下同开机周期 token 可复用），
     * 恢复成功则自动续采集；token 也被废时刷新全屏恢复通知，
     * 系统确认框由本应用的无障碍服务自动点击（见 InputService）
     */
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    // 亮屏沿：供无帧探针做亮屏宽限（USER_PRESENT 时屏幕早已亮，不更新）
                    lastInteractiveOnMs = SystemClock.elapsedRealtime()
                    handleScreenStateChanged("broadcast_screen_on")
                }
                Intent.ACTION_USER_PRESENT -> handleScreenStateChanged("broadcast_user_present")
            }
        }
    }

    private fun handleScreenStateChanged(source: String = "broadcast") {
        // 用户主动关服后，服务实例可能因 MainActivity 仍 bind 而存活、onDestroy
        // 不执行，本 receiver 也未注销。此时亮屏/解锁绝不能恢复录屏或重连信令，
        // 否则 FFI.startService() 会清掉 stop-service 标记并重新注册上线，
        // 表现为"关闭接受控制后主控依然能连上"。
        if (serviceDestroyed) {
            Log.i(logTag, "服务已关闭，忽略亮屏/解锁事件（不恢复录屏/信令）")
            return
        }
        // 亮屏/解锁后开始等帧：部分 ROM（红米 Android16 实测）解锁后
        // projection 未失效但帧流不恢复，由帧看门狗在阈值后软重建采集链。
        // 留痕广播到达事实——若云端只见 poll flip 不见 broadcast，即 ROM 掐广播
        captureDiag(
            "screen event src=$source isStart=$isStart hasProjection=${mediaProjection != null} " +
                "interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked}"
        )
        if (isStart && mediaProjection != null && powerManager.isInteractive) {
            // 亮屏即进入等帧判定，不再要求解锁：锁屏页本身就是可采集内容
            // （远程看到锁屏画面属正常功能）。真实故障场景是被控息屏待机时
            // 主控连入，电话唤醒后常停在锁屏页无人解锁，旧门控导致永不检测。
            // 误判由 6s 无帧阈值 + 亮屏宽限兜底；锁屏页正常供帧会立刻解除等待。
            beginAwaitingFrames(source)
        }
        if (!_isReady) {
            Log.i(logTag, "亮屏/解锁：尝试用缓存授权静默恢复录屏")
            if (tryRestoreMediaProjection()) {
                Log.i(logTag, "缓存授权静默恢复成功")
            } else {
                Log.w(logTag, "缓存授权已失效，刷新录屏恢复通知等待确认（前台时自动弹一次）")
                // 统一走引导入口（前台门控 + 在途闸门 + 熔断保护）；
                // App 不在前台/锁屏时只更新通知，不会连环弹确认框
                requestMediaProjectionWithNotice()
                return
            }
        }
        if (resumeWanted && !isStart && mediaProjection != null) {
            Log.i(logTag, "录屏已恢复，自动续上屏幕采集")
            resumeWanted = false
            startCapture()
        }
        // 锁屏期间信令长连可能已被挂起中断，亮屏网络恢复后主动重连（带 30s 去抖）
        restartRendezvousMediator()
    }

    // ===================== 锁屏保活 =====================
    // 现象（小米9/Android11）：锁屏一段时间后主控提示离线，进程并未死亡，亮屏（如来电）即恢复。
    // 根因：Doze/MIUI 锁屏后挂起 CPU 与 WiFi，Rust 信令长连心跳中断被判离线。
    // 组合手段：常驻 PARTIAL_WAKE_LOCK + WifiLock + 网络恢复主动重连 + AlarmManager 周期唤醒。

    private fun initKeepAlive() {
        // 1) CPU 常驻锁（无超时，服务销毁/进程死亡时自动释放）
        runCatching {
            if (cpuWakeLock == null) {
                cpuWakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "starcare:cpu-keepalive"
                ).apply { setReferenceCounted(false) }
            }
            if (cpuWakeLock?.isHeld != true) {
                cpuWakeLock?.acquire()
                Log.i(logTag, "PARTIAL_WAKE_LOCK acquired")
            }
        }.onFailure { Log.w(logTag, "acquire PARTIAL_WAKE_LOCK fail", it) }

        // 2) WiFi 高性能锁
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF, "starcare:wifi-keepalive"
                ).apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld != true) {
                wifiLock?.acquire()
                Log.i(logTag, "WifiLock acquired")
            }
        }.onFailure { Log.w(logTag, "acquire WifiLock fail", it) }

        // 3) 网络恢复主动重连（API26+；低版本靠周期 alarm 兜底）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && networkCallback == null) {
            registerNetworkCallback()
        }

        // 4) Doze 周期唤醒
        scheduleKeepAliveTick(KEEPALIVE_INTERVAL_MS)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun registerNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (skipFirstNetworkEvent) {
                    skipFirstNetworkEvent = false
                    return
                }
                Log.i(logTag, "网络恢复，2s 去抖后触发信令重连")
                captureDiag("network onAvailable: $network")
                keepAliveHandler.removeCallbacks(networkRestartRunnable)
                keepAliveHandler.postDelayed(networkRestartRunnable, 2000)
            }

            override fun onLost(network: Network) {
                // 断网时刻是判断"离线是信号问题还是被系统挂起"的关键证据
                Log.w(logTag, "网络断开 onLost: $network ${powerStateLine()}")
                captureDiag("network onLost: $network ${powerStateLine()}")
            }
        }
        runCatching { cm.registerNetworkCallback(request, cb) }
            .onSuccess { networkCallback = cb }
            .onFailure { Log.w(logTag, "registerNetworkCallback fail", it) }
    }

    /**
     * 保活相关系统电源状态单行摘要，用于区分"锁屏掉线"的具体成因：
     * Doze 深度休眠、省电模式、电池优化未豁免、待机桶降级、后台网络受限。
     * 个别 ROM 上某 API 抛异常时只跳过该字段，不影响其他信息。
     */
    private fun powerStateLine(): String {
        val sb = StringBuilder("interactive=").append(powerManager.isInteractive)
        runCatching { sb.append(" powerSave=").append(powerManager.isPowerSaveMode) }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                sb.append(" deviceIdle=")
                    .append(if (powerManager.isDeviceIdleMode) 1 else 0)
                sb.append(" ignoreBatteryOpt=")
                    .append(if (powerManager.isIgnoringBatteryOptimizations(packageName)) 1 else 0)
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                sb.append(" standbyBucket=")
                    .append(getSystemService(UsageStatsManager::class.java)?.appStandbyBucket)
            }
        }
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // RESTRICT_BACKGROUND_STATUS_*：1=白名单 2=受限 3=始终受限
                sb.append(" restrictBgStatus=").append(cm?.restrictBackgroundStatus)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                // isBackgroundRestricted 在 ActivityManager 上（API 28+），
                // ConnectivityManager 没有该方法
                val am = getSystemService(ActivityManager::class.java)
                sb.append(" bgRestricted=")
                    .append(if (am?.isBackgroundRestricted == true) 1 else 0)
            }
        }
        return sb.toString()
    }

    /** 触发 Rust 端 RendezvousMediator 重新注册信令服务器（幂等，带间隔去抖） */
    private fun restartRendezvousMediator() {
        // 纵深防御：用户关服后任何保活/网络/亮屏路径都不得重新拉起信令。
        // FFI.startService() 对应 Rust main_start_service()，会清空
        // stop-service 选项并重新向 hbbs 注册，使设备在开关关闭状态下重新上线。
        if (serviceDestroyed) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastMediatorRestartMs < MIN_MEDIATOR_RESTART_INTERVAL_MS) {
            Log.d(logTag, "信令重连间隔去抖，跳过")
            return
        }
        lastMediatorRestartMs = now
        Log.i(logTag, "触发 RendezvousMediator 重连")
        runCatching { FFI.startService() }
            .onFailure { Log.w(logTag, "FFI.startService fail", it) }
    }

    private fun keepAlivePendingIntent(): PendingIntent {
        val intent = Intent(this, MainService::class.java).apply { action = ACT_KEEPALIVE_TICK }
        val flags = FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) FLAG_IMMUTABLE else 0)
        // getForegroundService 为 API26+；低版本回退 getService
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, KEEPALIVE_ALARM_REQUEST_CODE, intent, flags)
        } else {
            PendingIntent.getService(this, KEEPALIVE_ALARM_REQUEST_CODE, intent, flags)
        }
    }

    @SuppressLint("MissingPermission")
    private fun scheduleKeepAliveTick(delayMs: Long) {
        val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        val pi = keepAlivePendingIntent()
        // API22 无 Doze，普通唤醒闹钟即可
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            runCatching { am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi) }
            return
        }
        runCatching {
            // API31+ 精确闹钟权限可能被用户撤销，无权限时退化非精确（仍可在 Doze 维护窗口送达）
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }.onFailure {
            Log.w(logTag, "schedule exact keepalive alarm fail, fallback to inexact", it)
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }
    }

    /**
     * 一次保活心跳（alarm 触发 / Job 看门狗锚点直接调用）：
     * 补前台通知与保活锁、续下一次 alarm（alarm 链若曾因后台 FGS 启动被拒
     * 而断链，只要任一锚点到达就能自愈）、主动重连信令服务器。
     * 可在任意线程调用（Job 在工作线程）。
     */
    fun handleKeepAliveTick(from: String) {
        if (serviceDestroyed) return
        val power = powerStateLine()
        Log.i(logTag, "keepalive tick from=$from $power")
        // 每次心跳都留一行电源状态：夜间掉线后可对照网络恢复时刻，
        // 判断是 Doze 挂起、省电模式还是后台数据限制
        captureDiag("keepalive tick from=$from $power")
        runCatching { createForegroundNotification() }
        initKeepAlive()
        restartRendezvousMediator()
    }

    private fun releaseKeepAlive() {
        keepAliveHandler.removeCallbacks(networkRestartRunnable)
        // 服务销毁/释放时撤掉尚未执行的迟到 stop（destroy 自身已同步 stopCapture）
        keepAliveHandler.removeCallbacks(pendingStopCaptureRunnable)
        runCatching { cpuWakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            networkCallback?.let { cb ->
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                runCatching { cm?.unregisterNetworkCallback(cb) }
            }
        }
        networkCallback = null
        runCatching {
            (getSystemService(Context.ALARM_SERVICE) as? AlarmManager)?.cancel(keepAlivePendingIntent())
        }
    }

    private var surface: Surface? = null
    private val sendVP9Thread = Executors.newSingleThreadExecutor()
    /** ADB shell 无人值守恢复专用单线程：mDNS 发现/TLS 握手均为阻塞 IO，与采集线程隔离 */
    private val adbRecoverExecutor = Executors.newSingleThreadExecutor()
    private var videoEncoder: MediaCodec? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    // ===================== 帧停滞看门狗 =====================
    // 僵尸会话场景（红米 Turbo 5 Max / Android 16 实测）：锁屏再亮屏后
    // MediaProjection 未被收回（系统"正在录屏"通知还在、onStop 不回调、
    // createVirtualDisplay 也不抛异常），但 VirtualDisplay/ImageReader 已
    // 停止供帧，主控一直"等待画面传输"，本应用既检测不到也不提示。
    /** 最近一次收到屏幕帧的时刻（onImageAvailable 实际取到 image 时更新，仅用于日志） */
    @Volatile
    private var lastFrameElapsedMs = 0L
    /** 采集进程累计收到的帧数（诊断用：区分"帧没到采集链"与"帧到了但下游断"） */
    @Volatile
    private var frameTotalCounter = 0L
    /** 本次采集启动时刻，启动初期给宽限，避免冷启动慢被误判 */
    @Volatile
    private var captureStartedMs = 0L
    /**
     * 非 0 表示正在等待屏幕恢复后的首批帧（值为等待起点）。
     * 由亮屏/解锁广播、VirtualDisplay.onResumed、或看门狗轮询到的屏幕状态翻转置位，
     * 收到任意帧清零；为 0 时不做重建判定——静态画面无帧属正常，避免误杀。
     */
    @Volatile
    private var awaitingFramesSinceMs = 0L
    /** 时间窗内僵尸重建次数与窗口起点（重建多次仍无帧则升级为重新授权） */
    @Volatile
    private var stallRebuildCount = 0
    @Volatile
    private var stallWindowStartMs = 0L

    // —— 不依赖系统广播/回调的轮询兜底（国产 ROM 可能掐掉 SCREEN_ON/USER_PRESENT
    // 或不回调 VirtualDisplay.onResumed）：看门狗每 tick 直接读系统状态比对翻转 ——
    @Volatile
    private var prevInteractive: Boolean = true
    @Volatile
    private var prevKeyguardLocked: Boolean = false
    /** 本次采集期间是否观察到息屏（tick 轮询到 interactive=false 即置位，startCapture 复位）。
     *  仅用于给"无事件静默探针"门控，保证从未息屏的纯静态桌面不会被误报 */
    @Volatile
    private var screenOffSeenDuringCapture = false
    /** 同一次无帧现场静默上报只发一次，帧流恢复后复位 */
    @Volatile
    private var silentProbeFired = false
    /** 最近一次屏幕由灭变亮的时刻（SCREEN_ON 广播/轮询翻转沿记录），用于亮屏宽限 */
    @Volatile
    private var lastInteractiveOnMs = 0L
    /** startCapture 时的帧计数基线与一次性探针标志：启动后长期零帧说明采集链没供帧 */
    @Volatile
    private var frameBaselineAtStart = 0L
    @Volatile
    private var noFrameEverFired = false
    /**
     * 本服务生命周期内"零帧 → 软重建耗尽 → 作废 token 重授权"的升级次数。
     * 首批帧到达证明采集链恢复后清零；达到 [ZERO_FRAME_REAUTH_MAX] 后熔断，
     * 不再自动作废重授权（无线调试关闭/无人点通知时空转没有意义），只保留通知。
     */
    @Volatile
    private var zeroFrameReauthCount = 0
    /** 熔断后零帧现场上次上报时刻（节流，防看门狗每 tick 刷上报） */
    @Volatile
    private var lastZeroFrameFusedReportMs = 0L

    private val frameStallCheckOnce = Runnable { runCatching { checkFrameStall() } }

    private val frameWatchdogRunnable = object : Runnable {
        override fun run() {
            // 顺序：先轮询屏幕翻转（可能置等帧状态），再跑停滞判定与静默探针
            runCatching { pollScreenStateFlip() }
            runCatching { checkFrameStall() }
            runCatching { silentNoFrameProbe() }
            runCatching { checkNoFrameEver() }
            serviceHandler?.postDelayed(this, FRAME_WATCHDOG_INTERVAL_MS)
        }
    }

    /** 统一置位"等待恢复后首批帧"并留痕（来源用于诊断哪条触发链生效） */
    private fun beginAwaitingFrames(source: String) {
        if (!isStart || mediaProjection == null) return
        val now = SystemClock.elapsedRealtime()
        val already = awaitingFramesSinceMs != 0L
        awaitingFramesSinceMs = now
        captureDiag(
            "await begin src=$source already=$already interactive=${powerManager.isInteractive} " +
                "locked=${keyguardManager?.isKeyguardLocked} totalFrames=$frameTotalCounter " +
                "lastFrameAge=${now - lastFrameElapsedMs}ms"
        )
        serviceHandler?.let { h ->
            h.removeCallbacks(frameStallCheckOnce)
            h.postDelayed(frameStallCheckOnce, STALL_RECHECK_DELAY_MS)
        }
    }

    /** 采集链诊断：写 AdbAuthManager 诊断缓冲（随任意一次 DiagUploader 上报带上云端） */
    private fun captureDiag(text: String) {
        runCatching {
            com.starcaretech.a.adb.AdbAuthManager.trace(applicationContext, "capture: $text")
        }
    }

    /** 采集链异常：立即静默上传诊断现场（不等 ADB 授权失败触发点） */
    private fun reportCaptureStall(reason: String) {
        runCatching {
            com.starcaretech.a.adb.DiagUploader.reportAsync(
                applicationContext, "capture_stall", reason
            )
        }
    }

    /**
     * 轮询屏幕交互/锁屏状态翻转。不依赖广播：即使 ROM 掐掉 SCREEN_ON/USER_PRESENT，
     * 3s 粒度的轮询也能在亮屏/解锁后识别恢复并进入等帧判定。
     */
    private fun pollScreenStateFlip() {
        if (serviceDestroyed) return
        val now = SystemClock.elapsedRealtime()
        val interactive = powerManager.isInteractive
        val locked = keyguardManager?.isKeyguardLocked == true
        if (!interactive) screenOffSeenDuringCapture = true
        if (isStart && mediaProjection != null) {
            if (!prevInteractive && interactive) {
                // 亮屏沿：记录时刻供探针亮屏宽限；亮屏即等帧，不要求解锁
                lastInteractiveOnMs = now
                captureDiag("poll flip: screen off->on（广播可能被 ROM 限制，轮询兜底生效）locked=$locked")
                beginAwaitingFrames("poll_screen_on")
            }
            if (prevKeyguardLocked && !locked && interactive) {
                captureDiag("poll flip: keyguard locked->unlocked")
                beginAwaitingFrames("poll_unlock")
            }
        }
        prevInteractive = interactive
        prevKeyguardLocked = locked
    }

    /**
     * 无事件静默探针（只诊断、不重建）：本次采集期间观察到过息屏，亮屏后
     * 超过 [SILENT_NO_FRAME_MS] 仍一帧未来（且系统广播/onResumed 触发链因
     * ROM 限制等原因没走到重建），主动上传一次现场。覆盖"看门狗活着但没动作"。
     * 典型现场：被控息屏待机→主控连入无画面→电话唤醒只亮屏停在锁屏页无人解锁。
     * 注意：帧持续到达 Kotlin 但主控无画面（下游 Rust 编码/传输嫌疑）不触发本探针，
     * 那种情况 lastFrameAge 一直很小，需后续在 Rust 侧加编码帧时间戳才能确诊。
     */
    private fun silentNoFrameProbe() {
        if (silentProbeFired) return
        if (!isStart || mediaProjection == null) return
        if (!powerManager.isInteractive) return
        val now = SystemClock.elapsedRealtime()
        // 亮屏宽限：刚亮屏的数秒内正常 ROM 仍可能在恢复供帧，不判定
        if (lastInteractiveOnMs != 0L && now - lastInteractiveOnMs < SCREEN_ON_GRACE_MS) return
        if (!screenOffSeenDuringCapture) return
        if (now - captureStartedMs < SILENT_NO_FRAME_MS) return
        val lastAge = if (lastFrameElapsedMs == 0L) -1L else now - lastFrameElapsedMs
        if (lastFrameElapsedMs == 0L || lastAge > SILENT_NO_FRAME_MS) {
            silentProbeFired = true
            captureDiag(
                "silent probe: 亮屏后 ${if (lastAge >= 0) "${lastAge}ms" else "从未"}无帧" +
                    "（awaiting=${awaitingFramesSinceMs != 0L} locked=${keyguardManager?.isKeyguardLocked}）" +
                    "totalFrames=$frameTotalCounter —— 帧未到采集链且重建链未触发"
            )
            reportCaptureStall("no_frame_silent")
        }
    }

    /**
     * 采集启动后零帧探针（只诊断、不重建）：startCapture 成功 [NO_FRAME_EVER_MS] 后
     * 帧计数相对启动基线一帧未涨，且当前亮屏。覆盖"从未息屏、一连入就等待画面传输"
     * 场景——静默探针要求采集期间见过息屏，覆盖不到该路径。
     * 静态桌面也会持续产生合成帧，totalFrames 长期为 0 是采集链死亡的强信号。
     */
    private fun checkNoFrameEver() {
        if (noFrameEverFired) return
        if (!isStart || mediaProjection == null) return
        if (!powerManager.isInteractive) return
        val now = SystemClock.elapsedRealtime()
        // 亮屏宽限：息屏中启动的采集，亮屏后给正常 ROM 恢复供帧的时间
        if (lastInteractiveOnMs != 0L && now - lastInteractiveOnMs < SCREEN_ON_GRACE_MS) return
        if (now - captureStartedMs < NO_FRAME_EVER_MS) return
        if (frameTotalCounter - frameBaselineAtStart > 0L) {
            // 已开始供帧，探针作废（不复位 fired 标志，本采集周期无需再查）
            noFrameEverFired = true
            return
        }
        noFrameEverFired = true
        captureDiag(
            "no_frame_ever: startCapture 后 ${now - captureStartedMs}ms 零帧" +
                "（locked=${keyguardManager?.isKeyguardLocked} screenOffSeen=$screenOffSeenDuringCapture）"
        )
        reportCaptureStall("no_frame_ever")
        // 兜底：正常情况下 startCapture 成功即已 beginAwaitingFrames，stall 链
        // 必然武装；若极端时序下 awaiting 被清零（stop/start 竞速、回调漏注册），
        // 这里补一次武装，让既有"软重建→重授权"两级处置链接管，而不是只上报等死。
        if (awaitingFramesSinceMs == 0L) {
            captureDiag("no_frame_ever: stall 链未武装，补位 beginAwaitingFrames 交由两级处置接管")
            beginAwaitingFrames("no_frame_ever_arm")
        }
    }

    /**
     * VirtualDisplay 生命周期回调（onPaused/onResumed 仅 API33+ 会回调，
     * 低版本注册无副作用）。部分 ROM 锁屏暂停镜像、解锁后不真正恢复，
     * onResumed 只代表系统"意图恢复"，必须以帧流是否真的回来为准。
     */
    private val virtualDisplayCallback = object : VirtualDisplay.Callback() {
        override fun onPaused() {
            Log.i(logTag, "VirtualDisplay onPaused（通常为锁屏，息屏期间不做停滞判定）")
            captureDiag("vd onPaused")
        }

        override fun onResumed() {
            // 客户端断开/重连时 stopCapture/startCapture 会 setSurface(null)->setSurface(s)，
            // 同样触发 onResumed；这种"我们自己切 surface"距本次采集启动很近，
            // 不能置等帧状态（重连后静态桌面本就可能长时间无帧，会误判重建）。
            // 只有采集已稳定运行后、系统侧（锁屏）自发的 resume 才需要校验。
            val sinceStart = SystemClock.elapsedRealtime() - captureStartedMs
            val selfCaused = sinceStart < SELF_RESUME_SUPPRESS_MS
            Log.i(logTag, "VirtualDisplay onResumed（sinceStart=${sinceStart}ms selfCaused=$selfCaused）")
            captureDiag("vd onResumed sinceStart=${sinceStart}ms selfCaused=$selfCaused")
            if (!selfCaused && isStart && mediaProjection != null
                && powerManager.isInteractive
            ) {
                // 亮屏即等帧（含停留在锁屏页）：锁屏画面同样应由 VD 持续供帧
                beginAwaitingFrames("vd_resumed")
            }
        }
    }

    // audio
    private val audioRecordHandle = AudioRecordHandle(this, { isStart }, { isAudioStart })

    // notification
    private lateinit var notificationManager: NotificationManager
    private lateinit var notificationChannel: String

    /**
     * 每条通知必须使用全新 Builder。
     * NotificationCompat.Builder 设置过的字段（尤其 fullScreenIntent/category）
     * 在 build() 之后不会清除：曾因全服务共用一个 builder，录屏恢复通知的
     * 全屏 Intent（指向授权透明页 + CATEGORY_CALL）残留到后续所有通知上，
     * 被控连接通知在 MIUI/OriginOS 被系统按来电类通知直接展开，每次被远程
     * 都把 RustDesk 强行拉到前台。
     */
    private fun newNotificationBuilder(): NotificationCompat.Builder =
        NotificationCompat.Builder(this, notificationChannel)
            // smallIcon 为通知必备项：连接类通知此前靠共享 builder 残留的
            // 图标"继承"，独立 builder 必须显式设置，否则 notify 不显示
            .setSmallIcon(R.mipmap.ic_stat_logo)

    override fun onCreate() {
        super.onCreate()
        StartWatchdog.stage("MainService.onCreate: enter")
        // 服务存活事实 + 用户期望在线：进程外看门狗（Job/无障碍/开机）据此拉起
        markServiceAlive(true)
        aliveInstance = this
        WatchdogScheduler.setServiceWanted(applicationContext, true)
        Log.d(logTag,"MainService onCreate, sdk int:${Build.VERSION.SDK_INT} reuseVirtualDisplay:$reuseVirtualDisplay")
        StartWatchdog.stage("MainService: FFI.init 前")
        FFI.init(this)
        StartWatchdog.stage("MainService: FFI.init 后")
        HandlerThread("Service", Process.THREAD_PRIORITY_BACKGROUND).apply {
            start()
            serviceLooper = looper
            serviceHandler = Handler(looper)
        }
        updateScreenInfo(resources.configuration.orientation)
        initNotification()

        // keep the config dir same with flutter
        val prefs = applicationContext.getSharedPreferences(KEY_SHARED_PREFERENCES, FlutterActivity.MODE_PRIVATE)
        val configPath = prefs.getString(KEY_APP_DIR_CONFIG_PATH, "") ?: ""
        StartWatchdog.stage("MainService: FFI.startServer 前")
        FFI.startServer(configPath, "")
        StartWatchdog.stage("MainService: FFI.startServer 后")

        createForegroundNotification()

        // SCREEN_ON / USER_PRESENT 只能动态注册
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenStateReceiver, filter)
        }

        // 锁屏保活：CPU/WiFi 锁 + 网络恢复重连 + Doze 周期唤醒
        initKeepAlive()

        // 保持屏幕开启：服务启动时按设置项恢复常亮状态
        keepAwakeInstance = this
        applyKeepScreenOn(pendingKeepScreenOn)

        // 防电诈：系统通话期间锁定被控输入（AudioManager 轮询，无需权限）
        CallStateMonitor.start(applicationContext)
        StartWatchdog.stage("MainService.onCreate: done")
    }

    override fun onDestroy() {
        // 静态状态复位：否则系统销毁本实例后（如绑定断开），新实例的 mediaProjection 为 null
        // 但 isReady 仍为 true，远程连接进来时 startCapture 会静默失败
        _isReady = false
        _isStart = false
        markServiceAlive(false)
        // 注意：这里不清 KEY_SERVICE_WANTED/不取消看门狗——
        // 用户主动关服走 destroy()；若是系统异常销毁，看门狗应把服务拉回来
        serviceDestroyed = true
        // 移除待执行的静默拒绝重试，防服务销毁后 Handler 仍持有 Runnable 回调本实例
        silentRejectHandler.removeCallbacks(silentRejectRetryRunnable)
        projectionCallback?.let { cb -> runCatching { mediaProjection?.unregisterCallback(cb) } }
        projectionCallback = null
        mediaProjection = null
        // 用户主动关服：内存授权一并作废，下次启动重新走完整授权
        inMemoryProjectionIntent = null
        checkMediaPermission()
        runCatching { unregisterReceiver(screenStateReceiver) }
        releaseKeepAlive()
        applyKeepScreenOn(false)
        keepAwakeInstance = null
        stopService(Intent(this, FloatingWindowService::class.java))
        // 防电诈：注销通话监听并恢复输入锁
        CallStateMonitor.stop()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    fun applyKeepScreenOn(on: Boolean) {
        runCatching {
            if (on) {
                if (keepAwakeLock == null) {
                    keepAwakeLock = powerManager.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                        "starcare:keep-screen-on"
                    )
                }
                if (keepAwakeLock?.isHeld != true) {
                    keepAwakeLock?.acquire()
                    Log.i(logTag, "保持屏幕开启：亮屏锁已持有")
                }
            } else {
                if (keepAwakeLock?.isHeld == true) {
                    keepAwakeLock?.release()
                    Log.i(logTag, "保持屏幕开启：亮屏锁已释放")
                }
            }
        }.onFailure { Log.w(logTag, "切换保持屏幕开启失败 on=$on", it) }
    }

    private var isHalfScale: Boolean? = null;
    private fun updateScreenInfo(orientation: Int) {
        var w: Int
        var h: Int
        var dpi: Int
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val m = windowManager.maximumWindowMetrics
            w = m.bounds.width()
            h = m.bounds.height()
            dpi = resources.configuration.densityDpi
        } else {
            val dm = DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(dm)
            w = dm.widthPixels
            h = dm.heightPixels
            dpi = dm.densityDpi
        }

        val max = max(w,h)
        val min = min(w,h)
        if (orientation == ORIENTATION_LANDSCAPE) {
            w = max
            h = min
        } else {
            w = min
            h = max
        }
        Log.d(logTag,"updateScreenInfo:w:$w,h:$h")
        var scale = 1
        if (w != 0 && h != 0) {
            if (isHalfScale == true && (w > MAX_SCREEN_SIZE || h > MAX_SCREEN_SIZE)) {
                scale = 2
                w /= scale
                h /= scale
                dpi /= scale
            }
            if (SCREEN_INFO.width != w) {
                SCREEN_INFO.width = w
                SCREEN_INFO.height = h
                SCREEN_INFO.scale = scale
                SCREEN_INFO.dpi = dpi
                if (isStart) {
                    stopCapture()
                    FFI.refreshScreen()
                    startCapture()
                } else {
                    FFI.refreshScreen()
                }
            }

        }
    }

    override fun onBind(intent: Intent): IBinder {
        Log.d(logTag, "service onBind")
        return binder
    }

    inner class LocalBinder : Binder() {
        init {
            Log.d(logTag, "LocalBinder init")
        }

        fun getService(): MainService = this@MainService
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d("whichService", "this service: ${Thread.currentThread()}")
        com.starcaretech.a.adb.AdbAuthManager.trace(
            applicationContext, "MainService.onStartCommand action=${intent?.action} startId=$startId")
        super.onStartCommand(intent, flags, startId)
        // 能收到 start intent 就是实例存活的铁证：修正 destroy() 后被绑定保活的
        // 僵尸实例上 isServiceAlive/aliveInstance 停留在 false 的问题（看门狗风暴根因）。
        noteInstanceAlive(this)
        // 关键修复：MainActivity 长期 bindService，stopSelf() 后服务实例可能
        // 因绑定仍存活，destroy() 里置的 serviceDestroyed=true 会残留——
        // 用户再次开启服务时走同一实例，promptProjectionRecovery 等恢复
        // 路径全部被 serviceDestroyed 短路，表现为"服务开了但录屏打不开"。
        // 只要收到新的启动类 action，就视为服务被重新启用，复位销毁态。
        if (intent?.action == ACT_INIT_MEDIA_PROJECTION_AND_SERVICE ||
            intent?.action == ACT_TRY_RESTORE_MEDIA_PROJECTION
        ) {
            if (serviceDestroyed) {
                Log.i(logTag, "服务在绑定保活中被重新启用，复位销毁标记")
            }
            serviceDestroyed = false
            WatchdogScheduler.setServiceWanted(applicationContext, true)
        }
        when (intent?.action) {
            ACT_INIT_MEDIA_PROJECTION_AND_SERVICE -> {
                createForegroundNotification()

                if (intent.getBooleanExtra(EXT_INIT_FROM_BOOT, false)) {
                    FFI.startService()
                    // 实验：无安全锁屏设备武装开机全自动授权（有密码设备内部不武装）
                    armBootAutoPromptIfUnsecured("boot")
                }
                Log.d(logTag, "service starting: ${startId}:${Thread.currentThread()}")
                val mediaProjectionManager =
                    getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

                intent.getParcelableExtra<Intent>(EXT_MEDIA_PROJECTION_RES_INTENT)?.let { token ->
                    // 用户刚完成确认：缓存 token 供后续静默恢复
                    if (_isReady && mediaProjection != null) {
                        // 多实例透明 Activity 曾各自回传一次结果（service starting 2~9），
                        // 重复 applyProjection 会互顶会话并并发创建 MediaCodec（-38 崩溃链），
                        // 已就绪时直接丢弃迟到的重复授权
                        Log.i(logTag, "录屏已就绪，忽略重复的授权结果回传")
                        com.starcaretech.a.adb.AdbAuthManager.trace(
                            applicationContext, "录屏 ACT_INIT：已就绪，忽略重复授权")
                        endProjectionRequest()
                    } else {
                        com.starcaretech.a.adb.AdbAuthManager.trace(
                            applicationContext, "录屏 ACT_INIT：applyProjection 前")
                        val projOk = applyProjection(mediaProjectionManager, token, origin = "consent")
                        com.starcaretech.a.adb.AdbAuthManager.trace(
                            applicationContext, "录屏 ACT_INIT：applyProjection=$projOk")
                        if (!projOk) {
                            Log.w(logTag, "新鲜授权 token 也无法建立 MediaProjection，回退重新请求")
                            endProjectionRequest()
                            // 同步失败同样计入熔断，避免异常 ROM 下"点允许→秒失败→再弹"的死循环
                            promptProjectionRecovery(recordProjectionFailure())
                        } else {
                            // 内存态保留原始 Intent：含 Binder 也无所谓，不跨进程 marshall，
                            // 供 onStop 收回后在本进程内静默重建（落盘缓存失败机型的主力恢复路径）
                            inMemoryProjectionIntent = token
                            MediaProjectionTokenStore.save(this, token)
                            _isReady = true
                            disarmBootAutoPrompt("录屏授权已就绪")
                            // 用户完成了一次有效授权：历史短命失败计数全部清零，
                            // 否则熔断后手动成功一次，下次单次抖动又会立即熔断
                            shortLivedProjectionFailures = 0
                            // 新 token 的内存恢复代次从零起算，ROM 恢复硬上限按 token 计数
                            memoryRestoreTotalCount = 0
                            // ADB shell 恢复熔断同步解除；静默拒绝自动重试计数一并清零
                            adbRecoverFailures = 0
                            silentRejectRetries = 0
                            silentRejectHandler.removeCallbacks(silentRejectRetryRunnable)
                            endProjectionRequest()
                            // checkMediaPermission 内部会撤下恢复通知并同步 Dart 状态
                            checkMediaPermission()
                            com.starcaretech.a.adb.AdbAuthManager.trace(
                                applicationContext, "录屏 ACT_INIT：授权就绪 checkMediaPermission 完成")
                            resumeCaptureIfWanted()
                        }
                    }
                } ?: let {
                    Log.d(logTag, "getParcelableExtra intent null, try restore then request")
                    // 开机/无 token 启动：先试缓存静默恢复，失败再弹窗
                    if (!tryRestoreMediaProjection(mediaProjectionManager)) {
                        requestMediaProjectionWithNotice()
                    }
                }
            }
            ACT_TRY_RESTORE_MEDIA_PROJECTION -> {
                // App 在前台（init_service）触发：先静默恢复，失败再走确认框
                createForegroundNotification()
                val mediaProjectionManager =
                    getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                if (!tryRestoreMediaProjection(mediaProjectionManager)) {
                    requestMediaProjectionWithNotice()
                }
            }
            ACT_WATCHDOG_RESTART -> {
                // 进程外看门狗（JobScheduler 周期任务 / 无障碍 onServiceConnected）拉起冷进程：
                // onCreate 已完成信令初始化与保活锁。录屏恢复顺序与开机路径对齐：
                // ① 先试静默恢复（落盘 token 在部分 Android 11~13 机型可用，成功则零打扰）；
                // ② 失败且设备无安全锁屏时，武装锁屏自动授权窗口并立即首弹，
                //    45s/90s 补弹、150s 窗口到期自动解除；有密码设备不武装，行为同旧版。
                Log.i(logTag, "watchdog restart：信令已恢复，尝试录屏自动恢复")
                runCatching { createForegroundNotification() }
                val mediaProjectionManager =
                    getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                if (tryRestoreMediaProjection(mediaProjectionManager)) {
                    captureDiag("watchdog restart：静默恢复成功，无需弹窗")
                } else {
                    val armed = armBootAutoPromptIfUnsecured("watchdog")
                    captureDiag("watchdog restart：静默恢复失败，自动授权武装=$armed")
                    if (armed) {
                        // 首弹：promptProjectionRecovery 内 bootBypass 放行锁屏/后台门控，
                        // 透明页带 EXT_BOOT_AUTO_CONSENT=true（30s 自毁），无密码锁屏由
                        // requestDismissKeyguard 解散后弹系统确认框，无障碍自动点击。
                        // 3s 去抖、在途闸门、熔断均在 promptProjectionRecovery 内部生效。
                        val outcome = requestMediaProjectionWithNotice()
                        captureDiag("watchdog restart：自动授权首弹结局=$outcome")
                    }
                }
            }
            ACT_KEEPALIVE_TICK -> {
                // Doze 周期唤醒（也可能在进程/服务被回收后由 alarm 重建投递）
                handleKeepAliveTick("alarm")
            }
        }
        return START_NOT_STICKY // don't use sticky (auto restart), the new service (from auto restart) will lose control
    }

    /**
     * 用户在最近任务列表划掉本应用：视为"主动退出"，彻底停止被控服务。
     * - 停 Rust 信令注册（真正从服务器离线），再 destroy Android 前台服务壳；
     * - destroy() 会清 KEY_SERVICE_WANTED 并取消看门狗/开机恢复，
     *   不会在 15 分钟后或重启手机后被自动拉起；InputService 巡检与 Job
     *   锚点同样先查该标记，不会把服务拉回，故无障碍无需关闭。
     * - 刻意不 disableSelf()：MIUI Android12 实测 disableSelf 后再经
     *   WRITE_SECURE_SETTINGS/ shell 把组件写回名单，系统经常只恢复开关
     *   显示而不真正绑定服务——表现为重开后录屏授权框无法自动确认、连上
     *   只能看不能控。保留无障碍绑定，重开即"already"，且 MainService
     *   已停、wanted=false，无障碍空转没有任何被控能力。
     * 注意区分：系统在后台因内存杀进程不会回调本方法，那条路径看门狗照常兜底。
     * 个别国产 ROM 上滑划任务直接杀进程、不保证回调，属尽力而为。
     *
     * 重要：本回调可能是 ROM 副作用而非用户操作。录屏透明授权页以独立 task
     * （taskAffinity=""）运行，锁屏上被系统秒毁（vivo Android16 实测 116ms）
     * 后，ROM 清理该 task 时会把 onTaskRemoved 投给同进程的 MainService，
     * 无条件 destroy 会造成"锁屏即掉线"。先经 [classifyTaskRemovedSideEffect]
     * 判定，确认是用户划掉主任务才销毁。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val ignoreReason = classifyTaskRemovedSideEffect()
        if (ignoreReason != null) {
            Log.i(logTag, "onTaskRemoved 判定为系统 task 清理副作用，忽略（不 destroy 服务）：$ignoreReason")
            captureDiag("onTaskRemoved ignored: $ignoreReason")
            super.onTaskRemoved(rootIntent)
            return
        }
        Log.i(logTag, "最近任务被划掉：用户主动退出，停止被控服务（保留无障碍绑定）")
        captureDiag("onTaskRemoved confirmed: user swipe, destroy service")
        // 注意：destroy() 内部已调 FFI.stopService()，这里不再重复
        // 避免 4ms 内两次 stopService 把 Rust 信令引擎干死的致命故障
        destroy()
        super.onTaskRemoved(rootIntent)
    }

    /**
     * onTaskRemoved 真伪判定：过滤 ROM 对透明授权页独立 task 的清理副作用。
     *
     * 实测事故链（vivo PA2573 Android16）：锁屏收回 MediaProjection → FSI 全屏
     * 通知在锁屏上自动展开透明页 → 透明页百毫秒级被系统销毁 → ROM 清独立 task
     * 连带向 MainService 投递 onTaskRemoved → 旧逻辑 destroy 整机掉线，全程
     * keyguardLocked=true，用户根本没有操作最近任务。
     *
     * 满足任一判据即返回原因串（副作用，忽略）；返回 null 才按真用户划任务处理：
     * 1. 主 task 存活：getAppTasks() 仍能查到根 Activity 为 MainActivity 的 task，
     *    说明被移除的只是透明页独立 task，主任务并未被划掉（API23+ 可用）；
     * 2. 锁屏中 + 透明页近期活动：keyguardLocked 且 [TASK_REMOVED_TRANSPARENT_GRACE_MS]
     *    内有透明页 onCreate——开机自启等主 task 本就不存在场景的兜底判据。
     */
    private fun classifyTaskRemovedSideEffect(): String? {
        val now = SystemClock.elapsedRealtime()
        val locked = keyguardManager?.isKeyguardLocked == true
        val sinceTransparent = if (lastTransparentActivityElapsedMs != 0L) {
            now - lastTransparentActivityElapsedMs
        } else {
            -1L
        }
        val recentTransparent = sinceTransparent in 0..TASK_REMOVED_TRANSPARENT_GRACE_MS

        // 判据1：主 task（MainActivity）是否仍在任务列表。getAppTasks 需 API23，
        // 低版本取不到时按 false 处理，退化为判据2 + 原有销毁行为。
        var mainTaskAlive = false
        val taskSummary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val tasks = am.appTasks
                val bases = tasks.mapNotNull {
                    it.taskInfo?.baseIntent?.component?.className
                }
                mainTaskAlive = bases.any { it == MainActivity::class.java.name }
                "appTasks=${tasks.size} bases=$bases"
            }.getOrElse {
                "appTasks读取异常:${it.javaClass.simpleName}"
            }
        } else {
            "appTasks不可用(sdk=${Build.VERSION.SDK_INT})"
        }

        Log.i(
            logTag,
            "onTaskRemoved 判据快照：$taskSummary mainTaskAlive=$mainTaskAlive " +
                "locked=$locked fg=${MainApplication.isAppForeground} " +
                "sinceTransparent=${sinceTransparent}ms gateInFlight=$projectionRequestInFlight"
        )
        captureDiag(
            "onTaskRemoved snapshot: $taskSummary mainTaskAlive=$mainTaskAlive " +
                "locked=$locked fg=${MainApplication.isAppForeground} " +
                "sinceTransparent=${sinceTransparent}ms gateInFlight=$projectionRequestInFlight"
        )

        return when {
            mainTaskAlive ->
                "主 task 仍存活（$taskSummary），被移除的是透明页独立 task"
            locked && recentTransparent ->
                "锁屏中且透明页 ${sinceTransparent}ms 前刚活动，判定为 FSI/task 清理副作用"
            else -> null
        }
    }

    /**
     * 用授权结果 Intent 建立 MediaProjection 并注册掉线回调。
     * @param origin 会话来源：consent=用户确认框 / mem=内存 token 静默恢复 / disk=落盘缓存，
     *   写入诊断时间线并随零帧上报，用于区分"新鲜授权即死"与"静默恢复僵尸"。
     * @return false 表示 token 已失效（SecurityException/IllegalStateException）
     */
    @Synchronized
    private fun applyProjection(
        manager: MediaProjectionManager,
        token: Intent,
        origin: String = "unknown"
    ): Boolean {
        // 建立新会话前必须彻底摘掉旧会话：旧会话残留时，新会话建立会顶掉旧会话，
        // 旧 callback 迟到的 onStop 又会把新会话误判为失效（崩溃恢复后无限弹框的根因）。
        // 先 unregister 再 stop，避免主动 stop 触发自己 callback 的 onStop 重入。
        projectionCallback?.let { cb -> runCatching { mediaProjection?.unregisterCallback(cb) } }
        projectionCallback = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null

        return try {
            val mp = manager.getMediaProjection(Activity.RESULT_OK, token)
            if (mp == null) {
                Log.w(logTag, "getMediaProjection 返回 null")
                captureDiag(
                    "mp apply fail origin=$origin reason=null_result " +
                        "interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked}"
                )
                false
            } else {
                val cb = object : MediaProjection.Callback() {
                    override fun onStop() {
                        // 只处理当前实例的回调；旧会话迟到的 onStop 直接忽略
                        if (mediaProjection !== mp) {
                            Log.i(logTag, "忽略旧 MediaProjection 实例的迟到 onStop")
                            return
                        }
                        // 关键现场：系统收回时刻的健康状态/存活时长/电源态/帧数，
                        // 是区分"锁屏正常收回"与"建立即死"的一手证据
                        captureDiag(
                            "mp onStop gen=$projectionGeneration origin=$projectionOrigin " +
                                "lived=${SystemClock.elapsedRealtime() - projectionGenEstablishedMs}ms " +
                                "healthy=$projectionHealthy interactive=${powerManager.isInteractive} " +
                                "locked=${keyguardManager?.isKeyguardLocked} totalFrames=$frameTotalCounter"
                        )
                        Log.w(logTag, "MediaProjection onStop：会话被系统收回")
                        onProjectionInvalid()
                    }
                }
                mp.registerCallback(cb, Handler(Looper.getMainLooper()))
                projectionCallback = cb
                mediaProjection = mp
                projectionEstablishedMs = SystemClock.elapsedRealtime()
                // 新代次：未验证供帧能力前 healthy=false，首帧到达才翻转
                projectionGeneration += 1
                projectionHealthy = false
                projectionOrigin = origin
                projectionGenEstablishedMs = projectionEstablishedMs
                projectionGenFirstFrameMs = 0L
                captureDiag(
                    "mp apply ok gen=$projectionGeneration origin=$origin " +
                        "interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked}"
                )
                true
            }
        } catch (e: SecurityException) {
            Log.w(logTag, "getMediaProjection SecurityException，授权 token 已失效", e)
            captureDiag("mp apply fail origin=$origin reason=SecurityException msg=${e.message}")
            false
        } catch (e: IllegalStateException) {
            Log.w(logTag, "getMediaProjection IllegalStateException，授权 token 已失效", e)
            captureDiag("mp apply fail origin=$origin reason=IllegalStateException msg=${e.message}")
            false
        }
    }

    /**
     * 尝试静默恢复 MediaProjection；成功返回 true，失败（无缓存/失效）返回 false。
     * 恢复顺序：① 进程内内存授权 Intent（含 Binder 无法落盘的 ROM 也能用，
     * 且无需弹窗/前台，锁屏后台均可）→ ② 落盘缓存（部分 Android 11~13 机型）。
     */
    @Synchronized
    fun tryRestoreMediaProjection(
        manager: MediaProjectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    ): Boolean {
        if (mediaProjection != null) return true
        // ① 内存态优先：绕开 Binder 无法 marshall 的 ROM 限制与一切 Activity/前台约束
        val memToken = inMemoryProjectionIntent
        if (memToken != null) {
            captureDiag(
                "mp restore: 尝试内存 token（gen=$projectionGeneration " +
                    "interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked}）"
            )
            if (applyProjection(manager, memToken, origin = "mem")) {
                Log.i(logTag, "MediaProjection 已用内存授权静默恢复（无需弹窗）")
                memoryRestoreTotalCount++
                lastRestoreOkMs = SystemClock.elapsedRealtime()
                captureDiag(
                    "mp restore: 内存 token 恢复成功 gen=$projectionGeneration " +
                        "totalRestore=$memoryRestoreTotalCount（待首帧验证 healthy=false）"
                )
                adbRecoverFailures = 0
                _isReady = true
                disarmBootAutoPrompt("内存授权静默恢复成功")
                checkMediaPermission()
                resumeCaptureIfWanted()
                return true
            }
            // ROM 拒绝复用（SecurityException/IllegalStateException）：内存 token 作废，
            // 落盘缓存存的是同一 Intent，大概率同样失效，但仍按顺序试一次以兼容历史机型
            Log.w(logTag, "内存授权 Intent 复用失败，清除后尝试落盘缓存")
            captureDiag("mp restore: 内存 token 复用失败，转落盘缓存 gen=$projectionGeneration")
            inMemoryProjectionIntent = null
        }
        // ② 落盘缓存（老机型同开机周期内 marshall 可恢复的路径）
        val token = MediaProjectionTokenStore.load(this) ?: run {
            captureDiag("mp restore: 无任何缓存 token，必须走系统确认框")
            return false
        }
        if (!applyProjection(manager, token, origin = "disk")) {
            captureDiag("mp restore: 落盘 token 同样失效，清除后走系统确认框")
            MediaProjectionTokenStore.clear(this)
            return false
        }
        Log.i(logTag, "MediaProjection 已用缓存授权静默恢复")
        lastRestoreOkMs = SystemClock.elapsedRealtime()
        captureDiag("mp restore: 落盘 token 恢复成功 gen=$projectionGeneration（待首帧验证 healthy=false）")
        adbRecoverFailures = 0
        _isReady = true
        disarmBootAutoPrompt("缓存授权静默恢复成功")
        checkMediaPermission()
        resumeCaptureIfWanted()
        return true
    }

    /** 录屏重新就绪后，若采集是被系统打断的则自动续上（主控无需重连） */
    private fun resumeCaptureIfWanted() {
        if (resumeWanted && !isStart && mediaProjection != null) {
            Log.i(logTag, "自动续上屏幕采集")
            resumeWanted = false
            startCapture()
        }
    }

    /**
     * 帧停滞检测（serviceHandler 周期调用 / 亮屏、VirtualDisplay.onResumed 后追加调用）。
     *
     * 只在以下条件全部满足时判定采集链僵死：
     *  - 采集进行中（isStart）且 projection 对象还在；
     *  - 屏幕处于交互态（息屏/AOD 不出帧是正常的）；
     *  - 经历过亮屏/解锁/onResumed 事件且之后一帧都没收到（awaitingFramesSinceMs≠0）；
     *  - 已超过启动宽限与无帧阈值。
     * 纯静态画面（从未息屏）不会触发，避免把"画面不动"误判成故障。
     *
     * 处置分两级：先强制释放并重建 VirtualDisplay/ImageReader（复用现存 projection，
     * 无授权弹窗，主控连接不断）；窗口内重建 [STALL_REBUILD_MAX] 次仍无帧，
     * 判定 projection 已僵尸（onStop 丢失），走 [onProjectionInvalid] 重新授权。
     */
    private fun checkFrameStall() {
        if (serviceDestroyed || !isStart || mediaProjection == null) return
        // 息屏（含 AOD）期间不供帧属正常，不判定也不重建
        if (!powerManager.isInteractive) return
        // 不再要求解锁：亮屏后停留在锁屏页也必须供帧（远程看到锁屏画面是正常功能）。
        // beginAwaitingFrames 只在亮屏沿置位，叠加 3s 检查延迟+6s 无帧阈值，
        // 亮屏后约 9s 才处置，正常 ROM 的锁屏帧远早于此到达。
        val awaitingSince = awaitingFramesSinceMs
        if (awaitingSince == 0L) return
        val now = SystemClock.elapsedRealtime()
        if (now - captureStartedMs < FRAME_STALL_GRACE_MS) return
        if (now - awaitingSince < FRAME_STALL_THRESHOLD_MS) return

        if (now - stallWindowStartMs > STALL_REBUILD_WINDOW_MS) {
            stallWindowStartMs = now
            stallRebuildCount = 0
        }
        val frameAgeMs = now - lastFrameElapsedMs
        if (stallRebuildCount >= STALL_REBUILD_MAX) {
            // 会话级熔断：重授权后新会话仍零帧、再次走到升级，说明现场无人可完成
            // 授权（无线调试关闭/没人点通知），继续作废重授权只会空转。撤等帧态
            // 静默等待，保留恢复通知；屏幕翻转/重连会重新武装，首帧到达后计数清零。
            if (zeroFrameReauthCount >= ZERO_FRAME_REAUTH_MAX) {
                awaitingFramesSinceMs = 0L
                if (now - lastZeroFrameFusedReportMs > ZERO_FRAME_FUSED_REPORT_INTERVAL_MS) {
                    lastZeroFrameFusedReportMs = now
                    captureDiag(
                        "frame stall: 零帧重授权已熔断（$zeroFrameReauthCount 次），" +
                            "保留通知等待人工/新会话 totalFrames=$frameTotalCounter"
                    )
                    reportCaptureStall("no_frame_reauth_fused")
                }
                return
            }
            zeroFrameReauthCount += 1
            Log.w(
                logTag,
                "屏幕恢复后 ${now - awaitingSince}ms 无帧，已软重建 $stallRebuildCount 次仍无帧，" +
                    "判定 MediaProjection 僵尸（onStop 丢失），作废缓存 token 转重新授权（第 $zeroFrameReauthCount/$ZERO_FRAME_REAUTH_MAX 次）"
            )
            captureDiag(
                "frame stall: 重建耗尽，invalidate projection（无帧 ${now - awaitingSince}ms，" +
                    "lastFrameAge=${frameAgeMs}ms totalFrames=$frameTotalCounter，" +
                    "reauth #$zeroFrameReauthCount）"
            )
            awaitingFramesSinceMs = 0L
            // 僵尸实锤：内存/落盘 token 复用出来的会话不供帧，必须作废，
            // 否则 onProjectionInvalid 后 startCapture 又会静默恢复到同一个僵尸
            // projection，形成"恢复→零帧→重建"死循环。onStop 正常收回路径
            // （fromStall=false）不作废，保留静默恢复能力。
            inMemoryProjectionIntent = null
            runCatching { MediaProjectionTokenStore.clear(this) }
                .onFailure { Log.w(logTag, "作废落盘 projection token 失败", it) }
            // onProjectionInvalid(fromStall=true) 内部会 trace 引导方式并立即上传
            // onProjectionInvalid 会 stopCapture、置 resumeWanted，授权恢复后自动续采集
            onProjectionInvalid(fromStall = true)
            return
        }

        stallRebuildCount++
        Log.w(
            logTag,
            "屏幕恢复后 ${now - awaitingSince}ms 无帧（最后一帧距今 ${frameAgeMs}ms），" +
                "第 $stallRebuildCount/$STALL_REBUILD_MAX 次软重建采集链"
        )
        captureDiag(
            "frame stall 无帧 ${now - awaitingSince}ms（lastFrameAge=${frameAgeMs}ms，" +
                "totalFrames=$frameTotalCounter），软重建 #$stallRebuildCount"
        )
        // 第一次确认僵死就上传，重建结果由后续 recovered / reauth 日志串起来
        reportCaptureStall("soft_rebuild_$stallRebuildCount")
        // 强制丢弃可能已被 ROM 冻结的 VirtualDisplay（而不是 setSurface(null) 复用），
        // 用现存 projection 全新创建；若 projection 实际已被收回，
        // createVirtualDisplay 抛 SecurityException 会自动转入重新授权
        stopCapture(forceReleaseDisplay = true)
        if (startCapture()) {
            // 关键：stopCapture 已清空 awaiting，startCapture 不负责置位。
            // 必须重新进入等帧状态——重建后仍无帧时，下一轮才能升级到重新授权；
            // 首帧到达会自动清零并复位熔断计数。
            awaitingFramesSinceMs = SystemClock.elapsedRealtime()
        } else {
            Log.w(logTag, "帧停滞软重建：startCapture 返回 false（按现有失败路径处理）")
            captureDiag("frame stall: 软重建后 startCapture=false，走既有失效路径")
            reportCaptureStall("rebuild_start_failed")
        }
    }

    /**
     * MediaProjection 会话失效（Callback.onStop 或 createVirtualDisplay 抛 SecurityException）。
     * 释放采集资源、同步状态，并重新拉起用户确认流程。
     * 对"建立即死"的连续失败做熔断：不再自动弹系统确认框（否则崩溃恢复/token 半死后
     * 会形成 允许→onStop→再弹 的无限循环），只保留通知由用户手动点重试。
     */
    private fun onProjectionInvalid(fromStall: Boolean = false) {
        if (serviceDestroyed) {
            Log.d(logTag, "服务已销毁，忽略 MediaProjection 失效回调")
            return
        }
        if (mediaProjection == null) {
            // Callback.onStop 与 createVirtualDisplay 的 SecurityException 可能先后到达，只处理一次
            return
        }
        val livedMs = SystemClock.elapsedRealtime() - projectionEstablishedMs
        // 健康位/来源/恢复次数在下方复位前快照：供系统 onStop 路径（fromStall=false）
        // 判定"内存恢复僵尸"——fromStall=true 的作废已在 checkFrameStall 完成，不重复处理
        val invalidOrigin = projectionOrigin
        val wasHealthy = projectionHealthy
        val memRestoreCount = memoryRestoreTotalCount
        if (isStart) {
            // 标记：录屏恢复后要自动续采集（区别于客户端主动断开的 stop_capture）
            resumeWanted = true
            stopCapture()
        }
        projectionCallback = null
        mediaProjection = null
        // 会话已失效：健康位同步复位，避免残留 true 让后续门控误判
        projectionHealthy = false
        _isReady = false
        checkMediaPermission()
        captureDiag(
            "projection invalid gen=$projectionGeneration origin=$projectionOrigin " +
                "fromStall=$fromStall lived=${livedMs}ms totalFrames=$frameTotalCounter"
        )

        // 僵尸实锤（系统 onStop 路径）：内存 token 恢复出的会话存活到被收回都没产出
        // 一帧（healthy 从未翻转），且同一授权 token 已恢复到代次硬上限。再保留 token
        // 只会让下次 tryRestoreMediaProjection 复用同一个必然僵尸的对象、白跑一轮
        // 看门狗（HyperOS Android17 gen=3 / vivo Android16 实测同构）。立即作废内存
        // 与落盘 token，后续恢复直接走系统确认框/ADB shell 重新授权。
        // 首两次恢复不作废：会话可能全程处于锁屏期（锁屏本就不产帧），解锁后仍可救回。
        if (!fromStall && invalidOrigin == "mem" && !wasHealthy &&
            memRestoreCount >= MEM_RESTORE_ZOMBIE_THRESHOLD
        ) {
            Log.w(
                logTag,
                "内存恢复第 $memRestoreCount 次会话仍全程零帧即被收回，判定 ROM 恢复代次硬上限，" +
                    "作废内存/落盘 token，后续走重新授权"
            )
            captureDiag(
                "mp zombie 实锤于 onStop：origin=mem totalRestore=$memRestoreCount " +
                    "lived=${livedMs}ms totalFrames=$frameTotalCounter，作废内存/落盘 token"
            )
            inMemoryProjectionIntent = null
            runCatching { MediaProjectionTokenStore.clear(this) }
                .onFailure { Log.w(logTag, "作废落盘 projection token 失败", it) }
            reportCaptureStall("zombie_token_invalidated_onstop")
        }

        val fused = if (livedMs < PROJECTION_STABLE_LIFETIME_MS) {
            recordProjectionFailure()
        } else {
            // 稳定运行过的会话被收回属正常情况（锁屏/ROM 回收），重置计数继续自动引导
            shortLivedProjectionFailures = 0
            false
        }
        if (fromStall) {
            // 关键现场：走到这说明软重建也救不回。用户能否无感恢复取决于引导结局：
            // 被控时 App 在后台通常得到 background_notice——只发通知等人点，
            // 这正是"十几秒仍无画面"的典型落点（新参数下看门狗升级链约 18s）
            val outcome = promptProjectionRecovery(fused)
            captureDiag(
                "projection invalidated（帧停滞升级）：lived=${livedMs}ms fused=$fused " +
                    "interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked} " +
                    "totalFrames=$frameTotalCounter outcome=$outcome"
            )
            reportCaptureStall("reauth_$outcome")
        } else {
            promptProjectionRecovery(fused)
        }
    }

    /** 记录一次"建立即死/授权失败"，返回是否已熔断（应停止自动弹窗） */
    private fun recordProjectionFailure(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - projectionFailWindowStartMs > PROJECTION_FUSE_WINDOW_MS) {
            projectionFailWindowStartMs = now
            shortLivedProjectionFailures = 1
        } else {
            shortLivedProjectionFailures += 1
        }
        return shortLivedProjectionFailures > PROJECTION_FUSE_MAX_FAILURES
    }

    /**
     * 引导用户重新完成录屏授权。
     *
     * 关键门控（修复锁屏后弹窗风暴/native 崩溃）：
     * - 恢复通知始终先发出（同 id 自动去重），锁屏/后台也能由用户手动点；
     * - 仅当 App 有 Activity 在前台 + 屏幕亮 + 已解锁 + 没有别的授权请求在途时，
     *   才主动 startActivity 弹系统确认框。
     *   看门狗拉起的冷进程、锁屏中一律只发通知，不再自动叠透明 Activity。
     *   唯一例外：BOOT_COMPLETED 后 150s 武装窗口内、且设备无安全锁屏
     *   （滑动/无）时，允许直接在锁屏之上弹授权页做开机全自动恢复（实验）。
     *
     * @param fused true=已熔断：不自动拉起系统确认框（避免无限循环弹框），
     *              只发/更新通知，由用户主动点击重试
     * @return 本次引导的结局标识（诊断用）：in_flight / fused_notice /
     *  already_ready / background_notice / debounced / auto_prompt_started / auto_prompt_blocked
     */
    private fun promptProjectionRecovery(fused: Boolean): String {
        if (serviceDestroyed) {
            return "service_destroyed"
        }
        // 系统录屏确认框已在屏幕上等待操作时（含 Android14+「整个屏幕/
        // 指定应用」选择式弹窗用户阅读选择的几秒）：弹窗本身就是引导，
        // 此时发"授权失效/开启失败"通知是自相矛盾的噪音（实测小米13
        // 安卓15：用户还没选，通知栏先报"录屏权限开启失败"），重复
        // startActivity 也会被在途闸门挡回。等用户选择完成后再处理：
        // 成功会撤通知，取消会释放闸门，后续触发才会重新引导。
        if (projectionRequestInFlight) {
            Log.i(logTag, "录屏授权请求在途（系统确认框显示中），跳过恢复通知与重复弹窗")
            return "in_flight"
        }
        val intent = Intent(this, PermissionRequestTransparentActivity::class.java).apply {
            action = ACT_REQUEST_MEDIA_PROJECTION
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        // 无论如何先发/更新通知，作为锁屏/后台场景的唯一恢复入口（notify 同 id 去重）
        postProjectionRecoveryNotification(intent, fused)

        if (fused) {
            Log.w(logTag, "录屏会话连续短命失效，已熔断自动弹窗，仅保留通知供手动重试")
            return "fused_notice"
        }
        // 仅健康会话（已供帧或启动宽限内）才算 already_ready；
        // 宽限外仍不供帧的 unverified 僵尸必须放行重新授权引导
        if (_isReady && hasUsableProjection()) {
            return "already_ready"
        }
        // 僵尸会话实锤：对象非 null 但宽限外始终未供帧。此前 hasActiveProjection()
        // 只判对象非 null，把重授权路径彻底封死（vivo Android16 死因链第 3 环）。
        // 同代次只上报一次，后续放行逻辑照走，不改变既有引导结局。
        if (mediaProjection != null && zombieReportedGeneration != projectionGeneration) {
            val zombieAge = SystemClock.elapsedRealtime() - projectionGenEstablishedMs
            if (zombieAge > PROJECTION_UNVERIFIED_GRACE_MS) {
                zombieReportedGeneration = projectionGeneration
                captureDiag(
                    "mp zombie suspect gen=$projectionGeneration origin=$projectionOrigin " +
                        "age=${zombieAge}ms healthy=$projectionHealthy totalFrames=$frameTotalCounter " +
                        "interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked}" +
                        " —— 放行重新授权"
                )
                reportCaptureStall("zombie_projection_suspect")
            }
        }
        val keyguardManager =
            getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val screenOn = powerManager.isInteractive
        val unlocked = keyguardManager?.isKeyguardLocked != true
        val foreground = MainApplication.isAppForeground
        // 开机武装窗口内 + 设备无安全锁屏：允许息屏/锁屏/后台态直接把授权页
        // 拉到锁屏之上（透明页 showWhenLocked+turnScreenOn，无障碍自动确认）。
        // 再次实时检查安全锁屏，防止开机后补设密码仍被放行。
        val bootBypass = bootAutoPromptArmed &&
            SystemClock.elapsedRealtime() <= bootAutoPromptDeadlineElapsed &&
            !isDeviceSecureLocked()
        if (bootAutoPromptArmed && !bootBypass) {
            // 窗口过期 / 设备有安全锁屏：解除武装，永久回到纯通知引导
            disarmBootAutoPrompt("窗口过期或设备存在安全锁屏")
        }
        if (!bootBypass && (!screenOn || !unlocked || !foreground)) {
            Log.i(
                logTag,
                "非可交互前台（亮屏=$screenOn 解锁=$unlocked 前台=$foreground），仅通知引导，不自动弹录屏框"
            )
            // 被控时 App 必然在后台：这是"十几秒仍无画面"的典型结局。
            // 无人值守兜底：已配对无线 ADB 时，由 shell(uid 2000，豁免 BAL)
            // 自动亮屏/解散无密码锁屏/拉起授权页，无障碍随后自动点确认，
            // 不依赖任何人点通知；未配对/有安全锁屏时内部自行短路。
            tryAdbShellAutoRecovery()
            return "background_notice(on=$screenOn,unlocked=$unlocked,fg=$foreground)"
        }
        // 仅自动流程携带：透明页据此 30s 无人应答自毁，服务才能在 45s/90s 补弹。
        // 注意上面的全屏通知 PendingIntent 在此之前已生成，不携带该标记，
        // 用户手点通知进入的授权页不会自毁。
        intent.putExtra(EXT_BOOT_AUTO_CONSENT, bootBypass)
        // 武装来源透传给透明页：诊断日志区分开机武装（boot_auto）与看门狗武装（watchdog_auto）
        if (bootBypass) {
            intent.putExtra(EXT_RECOVERY_ENTRY, "${bootAutoPromptSource}_auto")
        }
        // 注意：全局在途闸门由 PermissionRequestTransparentActivity 持有，
        // Service 端不能先占位——否则透明页 onCreate 抢闸门必败直接 finish，
        // 系统录屏框永远弹不出来（曾导致"服务开了但录屏打不开"）。
        // Service 端只做短时间去抖，防多触发源连续 startActivity；
        // 真正的单实例保证靠 manifest singleTask + 透明页 CAS 闸门。
        val now = SystemClock.elapsedRealtime()
        if (now - lastAutoPromptMs < 3_000L) {
            Log.i(logTag, "3s 内已发起过录屏授权引导，忽略重复请求")
            return "debounced"
        }
        lastAutoPromptMs = now
        return try {
            startActivity(intent)
            if (bootBypass) "boot_auto_prompt_started" else "auto_prompt_started"
        } catch (e: Exception) {
            Log.w(logTag, "后台拉起授权页被系统拦截，改由全屏通知引导", e)
            "auto_prompt_blocked:${e.javaClass.simpleName}"
        }
    }

    /**
     * 武装锁屏自动授权窗口。开机广播与看门狗冷启动两条路径共用。
     * 若设备没有安全锁屏（滑动/无），武装一个短窗口，让录屏授权确认框
     * 直接显示在锁屏之上并由无障碍自动确认，实现无人值守自动恢复被控。
     * 有 PIN/图案/密码、或状态无法判断时不武装。
     * @param source 诊断用来源标记："boot" | "watchdog"
     * @return true=已武装（含此前已武装且窗口仍有效的幂等情况）；
     *         false=设备有安全锁屏/状态未知，不武装，调用方维持通知引导
     */
    private fun armBootAutoPromptIfUnsecured(source: String = "boot"): Boolean {
        // 幂等：已武装且窗口仍有效，直接复用；窗口过期则先清理再重新判定
        if (bootAutoPromptArmed) {
            if (SystemClock.elapsedRealtime() <= bootAutoPromptDeadlineElapsed) {
                Log.i(logTag, "$source 恢复：自动授权窗口已在武装中，复用现有窗口")
                return true
            }
            disarmBootAutoPrompt("旧窗口已过期，$source 重新武装前清理")
        }
        if (isDeviceSecureLocked()) {
            Log.i(logTag, "$source 恢复：设备有安全锁屏（或状态未知），维持通知引导，不自动弹授权页")
            return false
        }
        bootAutoPromptArmed = true
        bootAutoPromptSource = source
        bootAutoPromptDeadlineElapsed =
            SystemClock.elapsedRealtime() + BOOT_AUTO_PROMPT_WINDOW_MS
        bootAutoPromptHandler.removeCallbacks(bootAutoPromptRetryRunnable)
        // onStartCommand 随后立即首弹；开机瞬间 SystemUI/锁屏/无障碍可能
        // 尚未就绪，按透明页 30s 自毁节奏再补两次。在途闸门、熔断、就绪态
        // 和 3s 去抖都会拦截重复弹窗，不会复发锁屏弹窗风暴。
        bootAutoPromptHandler.postDelayed(bootAutoPromptRetryRunnable, BOOT_AUTO_PROMPT_RETRY1_MS)
        bootAutoPromptHandler.postDelayed(bootAutoPromptRetryRunnable, BOOT_AUTO_PROMPT_RETRY2_MS)
        Log.i(
            logTag,
            "$source 恢复：设备无安全锁屏，已武装锁屏自动授权窗口 ${BOOT_AUTO_PROMPT_WINDOW_MS}ms"
        )
        return true
    }

    private fun disarmBootAutoPrompt(reason: String) {
        if (!bootAutoPromptArmed) return
        bootAutoPromptArmed = false
        bootAutoPromptSource = "boot"
        bootAutoPromptHandler.removeCallbacks(bootAutoPromptRetryRunnable)
        Log.i(logTag, "开机自动恢复解除武装：$reason")
    }

    /** 设备是否设置了安全锁屏（PIN/图案/密码）；无法判断时按 true（安全侧）处理。
     *  委托 companion 静态版本，保持现有两个调用点（promptProjectionRecovery、
     *  armBootAutoPromptIfUnsecured）签名不变。 */
    private fun isDeviceSecureLocked(): Boolean = isDeviceSecureLocked(this)

    /** 当前是否处于录屏短命失效熔断态（熔断时开机自动弹框也必须让路） */
    private fun isProjectionFused(): Boolean =
        shortLivedProjectionFailures > PROJECTION_FUSE_MAX_FAILURES &&
            SystemClock.elapsedRealtime() - projectionFailWindowStartMs <= PROJECTION_FUSE_WINDOW_MS

    /**
     * 当前 projection 会话是否"可信任"：对象存在且满足以下任一条件——
     * 1. 已实际产出首帧（[projectionHealthy]=true）；
     * 2. 建立尚在启动宽限内（首批帧正常 1~2s 到达）。
     * 宽限外仍未供帧的 unverified 会话视为僵尸，返回 false 以放行重新授权。
     *
     * 额外门控：若 isStart=true 且 captureStartedMs 已走过宽限仍零帧，即使会话建立时间短
     * 也视为僵尸（区分"刚建立还没 startCapture"与"startCapture 后真不供帧"）。
     *
     * @param aggressiveGrace true=ADB shell 入口专用，采用
     * [SHELL_ENTRY_UNVERIFIED_GRACE_MS] 极短宽限（shell 链自身耗时 2~3s，到达时
     * 新会话必然已超过该宽限），健康会话仍受保护，僵尸会话尽早放行重授权。
     */
    private fun hasUsableProjection(aggressiveGrace: Boolean = false): Boolean {
        if (mediaProjection == null) return false
        if (projectionHealthy) return true
        val graceMs = if (aggressiveGrace) SHELL_ENTRY_UNVERIFIED_GRACE_MS
        else PROJECTION_UNVERIFIED_GRACE_MS
        val now = SystemClock.elapsedRealtime()
        val age = now - projectionGenEstablishedMs
        if (age > graceMs) return false
        // 已 startCapture 且宽限内仍零帧：视为僵尸（看门狗接手前的主动放行）
        if (captureStartedMs != 0L) {
            val sinceCapture = now - captureStartedMs
            if (sinceCapture > graceMs) {
                captureDiag(
                    "hasUsableProjection: 僵尸判定 gen=$projectionGeneration " +
                        "aggressive=$aggressiveGrace " +
                        "age=${age}ms sinceCapture=${sinceCapture}ms 宽限=${graceMs}ms"
                )
                return false
            }
        }
        return true
    }

    /**
     * 透明页上报"系统静默拒绝"后安排有限自动重试。受 [SILENT_REJECT_MAX_RETRIES]
     * 上限、在途闸门与既有短命失效熔断保护，杜绝弹窗风暴；用户完成有效授权后
     * 计数在 ACT_INIT 成功分支清零。
     */
    fun scheduleProjectionReauthRetry() {
        if (serviceDestroyed || hasUsableProjection()) return
        if (projectionRequestInFlight || isProjectionFused()) {
            captureDiag("silent reject: 闸门在途或已熔断，跳过自动重试安排")
            return
        }
        if (silentRejectRetries >= SILENT_REJECT_MAX_RETRIES) {
            captureDiag(
                "silent reject: 已达自动重试上限 $SILENT_REJECT_MAX_RETRIES，" +
                    "保留恢复通知等待人工（gen=$projectionGeneration origin=$projectionOrigin）"
            )
            reportCaptureStall("reauth_silent_reject_fused")
            return
        }
        silentRejectRetries += 1
        captureDiag(
            "silent reject: ${SILENT_REJECT_RETRY_DELAY_MS}ms 后自动重试" +
                "（#$silentRejectRetries/$SILENT_REJECT_MAX_RETRIES gen=$projectionGeneration）"
        )
        silentRejectHandler.removeCallbacks(silentRejectRetryRunnable)
        silentRejectHandler.postDelayed(silentRejectRetryRunnable, SILENT_REJECT_RETRY_DELAY_MS)
    }

    private fun requestMediaProjectionWithNotice(): String =
        promptProjectionRecovery(fused = false)

    /**
     * 无人值守兜底（ADB shell 全自动重授权链）：借已配对的无线 ADB，
     * 用 shell(uid 2000) 完成"亮屏 → 解散无密码锁屏 → 拉起透明授权页"。
     *
     * 为什么能全自动：
     * - shell 启动 Activity 天然豁免后台启动限制（BAL），App 在后台/锁屏也能拉前台；
     * - 无密码（滑动/无）锁屏可由 wm/input 直接解散，无需凭据；
     * - 授权页弹出后 InputService 无障碍自动点"立即开始"（既有能力）。
     * 有 PIN/图案/密码的设备越不过系统凭据边界，直接短路。
     *
     * 含 mDNS 发现与 TLS 握手（秒级阻塞），只在 [adbRecoverExecutor] 后台执行；
     * 带 30s 节流与连续失败熔断（无线调试被 ROM 夜间关闭时不空转耗电）。
     */
    private fun tryAdbShellAutoRecovery() {
        // 每个静默门控都留痕：线上日志要能回答"自动链为什么没跑"
        if (serviceDestroyed) {
            captureDiag("adb recover: 跳过，serviceDestroyed")
            return
        }
        // 健康会话（含启动宽限内的新会话）不需要自动链；unverified 僵尸必须放行，
        // 否则僵尸对象占坑时 ADB 链永远进不来（vivo Android16 实测死因之一）
        if (hasUsableProjection()) {
            captureDiag(
                "adb recover: 跳过，存在可信会话 ready=$_isReady healthy=$projectionHealthy " +
                    "gen=$projectionGeneration"
            )
            return
        }
        // 竞争窗口门控：系统锁屏收回后，promptProjectionRecovery 提交 shell 脚本（需 ~2s 跑完），
        // 亮屏广播几乎同时触发 tryRestoreMediaProjection → restore 成功。若 shell 链在 restore
        // 之后才跑完 am start，PermissionRequestTransparentActivity 会被 hasActiveProjection
        // 挡掉——但 restore 出来的会话可能是僵尸（vivo Android16 gen=3 案例）。
        // 解决：restore 刚完成时跳过 shell 链，等看门狗（~18s 自愈链）判定僵尸后再走 adb；
        // 透明页 shell 入口另有 2s 激进宽限，僵尸会话不会被长期占坑。
        val now = SystemClock.elapsedRealtime()
        val restoreGap = if (lastRestoreOkMs > 0L) now - lastRestoreOkMs else Long.MAX_VALUE
        if (restoreGap in 0 until RESTORE_RACE_WINDOW_MS) {
            captureDiag(
                "adb recover: 竞争窗口跳过，restore 刚完成 ${restoreGap}ms < ${RESTORE_RACE_WINDOW_MS}ms " +
                    "gen=$projectionGeneration totalRestore=$memoryRestoreTotalCount"
            )
            return
        }
        if (projectionRequestInFlight) {
            captureDiag("adb recover: 跳过，授权请求在途")
            return
        }
        // 安全锁屏必须有人输入凭据，shell 同样无法绕过，不做无意义尝试
        if (isDeviceSecureLocked()) {
            captureDiag("adb recover: 跳过，设备存在安全锁屏（PIN/图案/密码）")
            return
        }
        if (!com.starcaretech.a.adb.AdbAuthManager.isPaired(this)) {
            captureDiag("adb recover: 跳过，无线 ADB 未配对")
            return
        }
        if (now - lastAdbRecoverMs < ADB_RECOVER_THROTTLE_MS) {
            captureDiag(
                "adb recover: 节流跳过，距上次 ${now - lastAdbRecoverMs}ms " +
                    "< ${ADB_RECOVER_THROTTLE_MS}ms"
            )
            return
        }
        if (adbRecoverFailures >= ADB_RECOVER_MAX_FAILURES &&
            now - lastAdbRecoverMs < ADB_RECOVER_PROBE_MS
        ) {
            Log.i(
                logTag,
                "ADB shell 自动恢复熔断中（连续失败 $adbRecoverFailures 次），等待下次探活窗口"
            )
            captureDiag("adb recover: 熔断探活窗口内跳过 failures=$adbRecoverFailures")
            return
        }
        captureDiag(
            "adb recover: 发起自动恢复 gen=$projectionGeneration origin=$projectionOrigin " +
                "interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked}"
        )
        lastAdbRecoverMs = now
        adbRecoverExecutor.execute {
            val pkg = packageName
            // 单条复合脚本一次连接跑完，避免每个动作都付一次 mDNS 发现+TLS 往返。
            // 每步输出 STAGE 标记与 keyguard 状态：回收日志可定位卡在亮屏/解散/拉页哪一步。
            // sleep 取 0.5s（toybox 支持小数）：三段等待共 1.5s，整条链 ~2.5s，减少主控无画面等待
            val script = buildString {
                appendLine("input keyevent KEYCODE_WAKEUP 2>/dev/null")
                appendLine("echo STAGE_wakeup_rc=\$?")
                appendLine("sleep 0.5")
                // 手段1：MENU 键是 AOSP 无密码锁屏的经典解散方式，部分 ROM 仍生效
                appendLine("input keyevent KEYCODE_MENU 2>/dev/null")
                appendLine("echo STAGE_menu_rc=\$?")
                // 手段2：WMS 系统级解散接口；被 ROM 拒绝（vivo 实测 requestDismissKeyguard
                // 同路径）时 rc 仍可能为 0，最终以 STAGE_POST_KEYGUARD 回读为准
                appendLine("wm dismiss-keyguard 2>/dev/null")
                appendLine("echo STAGE_dismiss_rc=\$?")
                // 解散后回读锁屏真实状态（不同 ROM 字段名不同，grep 不到也不影响后续步骤）
                appendLine("dumpsys window 2>/dev/null | grep -E 'mShowingLockscreen|isStatusBarKeyguard|mDreamingLockscreen|keyguardShowing' | head -4")
                appendLine("size=\$(wm size 2>/dev/null | grep -oE '[0-9]+x[0-9]+' | tail -1)")
                appendLine("w=\${size%x*}; h=\${size#*x}")
                // 锁屏判定函数：只有仍锁着才继续手势，避免已解锁后上滑误触手势导航/最近任务
                appendLine("locked() { dumpsys window 2>/dev/null | grep -qE 'mDreamingLockscreen=true|mShowingLockscreen=true|isStatusBarKeyguard=true|keyguardShowing=true'; }")
                // 手段3：常规上滑（4/5 屏高 -> 1/5 屏高，300ms）
                appendLine("if [ -n \"\$w\" ] && [ -n \"\$h\" ] && locked; then input swipe \$((w/2)) \$((h*4/5)) \$((w/2)) \$((h/5)) 300 2>/dev/null; fi")
                appendLine("echo STAGE_swipe1_rc=\$?")
                appendLine("sleep 0.5")
                // 手段4：HyperOS/MIUI 常要求从最底边缘起、长时长上滑，常规手势被吞时兜底
                appendLine("if [ -n \"\$w\" ] && [ -n \"\$h\" ] && locked; then input swipe \$((w/2)) \$((h*95/100)) \$((w/2)) \$((h/10)) 500 2>/dev/null; fi")
                appendLine("echo STAGE_swipe2_rc=\$?")
                appendLine("sleep 0.5")
                // 全部手段后再次回读：Kotlin 侧只解析该标记之后的内容，据此判定
                // 各手段对此 ROM 是否真的有效（HyperOS 实测 rc=0 但锁屏仍在）
                appendLine("echo STAGE_POST_KEYGUARD")
                appendLine("dumpsys window 2>/dev/null | grep -E 'mShowingLockscreen|isStatusBarKeyguard|mDreamingLockscreen|keyguardShowing' | head -4")
                // shell uid 2000 豁免 BAL。flags = NEW_TASK(0x10000000)
                // | SHOW_WHEN_LOCKED(0x00800000) | TURN_SCREEN_ON(0x00200000)
                // | DISMISS_KEYGUARD(0x00400000)：手段5，无密码锁屏下 Activity
                // 启动即由框架解散锁屏（公开窗口标志，非隐藏 API/root）
                appendLine("am start -n $pkg/.PermissionRequestTransparentActivity -a $ACT_REQUEST_MEDIA_PROJECTION --ez $EXT_BOOT_AUTO_CONSENT true --es $EXT_RECOVERY_ENTRY shell -f 0x10E00000 2>&1")
                appendLine("echo RC_AM=\$?")
            }
            try {
                val result = com.starcaretech.a.adb.AdbAuthManager
                    .executeShellScript(applicationContext, script)
                if (result.connected) {
                    // 连接本身可用：adbd 不可达熔断计数清零。解屏是否生效另算软失败
                    adbRecoverFailures = 0
                    if (shellOutputSaysKeyguardLocked(result.output)) {
                        adbDismissIneffectiveCount += 1
                        Log.w(
                            logTag,
                            "ADB 解屏软失败 #$adbDismissIneffectiveCount：wm dismiss/上滑 rc=0 " +
                                "但回读 keyguard 仍显示，授权页将尝试锁屏之上直弹"
                        )
                        captureDiag(
                            "adb recover: 解屏无效 #$adbDismissIneffectiveCount，" +
                                "回读 keyguard 仍 true output=${result.output.take(300)}"
                        )
                        val reportNow = SystemClock.elapsedRealtime()
                        if (reportNow - lastAdbDismissReportMs > ADB_DISMISS_REPORT_INTERVAL_MS) {
                            lastAdbDismissReportMs = reportNow
                            reportCaptureStall("adb_dismiss_ineffective")
                        }
                    } else {
                        adbDismissIneffectiveCount = 0
                        Log.i(logTag, "ADB shell 自动恢复脚本已执行，输出：${result.output.take(500)}")
                        com.starcaretech.a.adb.AdbAuthManager.trace(
                            applicationContext,
                            "adb shell 自动恢复：已亮屏/解散锁屏/拉起授权页 output=${result.output.take(500)}"
                        )
                    }
                } else {
                    adbRecoverFailures += 1
                    Log.w(
                        logTag,
                        "ADB shell 自动恢复连接失败（第 $adbRecoverFailures 次），adbd 不可达（无线调试可能被关闭）"
                    )
                    com.starcaretech.a.adb.AdbAuthManager.trace(
                        applicationContext,
                        "adb shell 自动恢复连接失败 #$adbRecoverFailures"
                    )
                }
            } catch (e: Exception) {
                adbRecoverFailures += 1
                Log.w(logTag, "ADB shell 自动恢复异常（第 $adbRecoverFailures 次）", e)
                captureDiag("adb recover: 执行异常 #$adbRecoverFailures ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /**
     * 解析 shell 输出中 [STAGE_POST_KEYGUARD] 标记之后的 keyguard 回读段，
     * 任一字段为 true 即判定锁屏仍在（解屏软失败）。标记缺失时退化为扫描全文；
     * grep 不到任何字段（ROM 改了字段名）返回 false——不可证实则不误判失败。
     */
    private fun shellOutputSaysKeyguardLocked(output: String): Boolean {
        val section = output.substringAfter("STAGE_POST_KEYGUARD", output)
        val keyguardTrueRegex = Regex(
            """(?:mDreamingLockscreen|mShowingLockscreen|isStatusBarKeyguard|keyguardShowing)\s*=\s*true"""
        )
        return keyguardTrueRegex.containsMatchIn(section)
    }

    /**
     * 仅用 shell 解散无密码锁屏（不拉起授权页）：供透明授权页 requestDismissKeyguard
     * 被 ROM 拒绝（vivo 实测 onDismissError）时回退。与 [tryAdbShellAutoRecovery]
     * 的区别：本方法不检查授权在途闸门（透明页本身就持有闸门），也不再 am start
     * ——页面已在前台，shell 解散成功后其窗口焦点回调会自然续上系统确认框。
     * 复用同一节流字段与失败熔断，adbd 不可达时与完整恢复链一致地进入探活节奏。
     */
    fun requestAdbDismissKeyguard() {
        if (serviceDestroyed) return
        // 安全锁屏 shell 同样越不过凭据边界，不做无意义尝试
        if (isDeviceSecureLocked()) return
        if (!com.starcaretech.a.adb.AdbAuthManager.isPaired(this)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAdbRecoverMs < ADB_RECOVER_THROTTLE_MS) return
        if (adbRecoverFailures >= ADB_RECOVER_MAX_FAILURES &&
            now - lastAdbRecoverMs < ADB_RECOVER_PROBE_MS
        ) {
            Log.i(logTag, "ADB shell 解散锁屏：熔断探活窗口内，跳过")
            return
        }
        lastAdbRecoverMs = now
        adbRecoverExecutor.execute {
            val script = buildString {
                appendLine("input keyevent KEYCODE_WAKEUP 2>/dev/null")
                appendLine("sleep 0.5")
                // MENU 键：AOSP 无密码锁屏经典解散方式
                appendLine("input keyevent KEYCODE_MENU 2>/dev/null")
                // WMS 系统级解散：App API requestDismissKeyguard 被 ROM 拒绝时，
                // shell(uid 2000) 的 wm 命令仍可解散无密码锁屏
                appendLine("wm dismiss-keyguard 2>/dev/null")
                appendLine("size=\$(wm size 2>/dev/null | grep -oE '[0-9]+x[0-9]+' | tail -1)")
                appendLine("w=\${size%x*}; h=\${size#*x}")
                // 仍锁着才做手势，避免已解锁后误触手势导航
                appendLine("locked() { dumpsys window 2>/dev/null | grep -qE 'mDreamingLockscreen=true|mShowingLockscreen=true|isStatusBarKeyguard=true|keyguardShowing=true'; }")
                appendLine("if [ -n \"\$w\" ] && [ -n \"\$h\" ] && locked; then input swipe \$((w/2)) \$((h*4/5)) \$((w/2)) \$((h/5)) 300 2>/dev/null; fi")
                appendLine("sleep 0.5")
                // HyperOS/MIUI 兜底：最底边缘起、长时长上滑
                appendLine("if [ -n \"\$w\" ] && [ -n \"\$h\" ] && locked; then input swipe \$((w/2)) \$((h*95/100)) \$((w/2)) \$((h/10)) 500 2>/dev/null; fi")
                appendLine("sleep 0.5")
                appendLine("echo STAGE_POST_KEYGUARD")
                appendLine("dumpsys window 2>/dev/null | grep -E 'mShowingLockscreen|isStatusBarKeyguard|mDreamingLockscreen|keyguardShowing' | head -4")
            }
            try {
                val result = com.starcaretech.a.adb.AdbAuthManager
                    .executeShellScript(applicationContext, script)
                if (result.connected) {
                    adbRecoverFailures = 0
                    if (shellOutputSaysKeyguardLocked(result.output)) {
                        adbDismissIneffectiveCount += 1
                        Log.w(
                            logTag,
                            "ADB 解散锁屏软失败 #$adbDismissIneffectiveCount：全部手段后回读仍 locked"
                        )
                        com.starcaretech.a.adb.AdbAuthManager.trace(
                            applicationContext,
                            "adb shell 解散锁屏：无效 #$adbDismissIneffectiveCount " +
                                "output=${result.output.take(300)}"
                        )
                    } else {
                        Log.i(logTag, "ADB shell 解散锁屏脚本已执行：${result.output.take(200)}")
                        com.starcaretech.a.adb.AdbAuthManager.trace(
                            applicationContext,
                            "adb shell 解散锁屏：已执行 output=${result.output.take(200)}"
                        )
                    }
                } else {
                    adbRecoverFailures += 1
                    com.starcaretech.a.adb.AdbAuthManager.trace(
                        applicationContext,
                        "adb shell 解散锁屏：adbd 不可达 #$adbRecoverFailures"
                    )
                }
            } catch (e: Exception) {
                adbRecoverFailures += 1
                Log.w(logTag, "ADB shell 解散锁屏异常（第 $adbRecoverFailures 次）", e)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateScreenInfo(newConfig.orientation)
    }

    /**
     * 发送/更新录屏授权恢复通知（带全屏 Intent，锁屏也可一键到达确认页）。
     * 熔断态文案明确告知用户手动点击重试，不再自动连环弹框。
     */
    private fun postProjectionRecoveryNotification(fullScreenTarget: Intent, fused: Boolean = false) {
        try {
            // 发通知瞬间的完整现场：FSI 实际授权值决定系统会不会自动展开透明页，
            // 是排查"通知发了但锁屏上没反应"的关键证据（同 id notify 自带去重）
            val fsiAllowed = EnvCheckManager.canUseFullScreenIntent(this)
            captureDiag(
                "recovery notice: 发通知 fused=$fused fsi=$fsiAllowed " +
                    "healthy=$projectionHealthy gen=$projectionGeneration origin=$projectionOrigin " +
                    "interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked}"
            )
            val pendingIntent = PendingIntent.getActivity(
                this, 0, fullScreenTarget,
                FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE
            )
            val notification = newNotificationBuilder()
                .setOngoing(false)
                .setSmallIcon(R.mipmap.ic_stat_logo)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setAutoCancel(true)
                .setContentTitle(if (fused) "录屏权限开启失败" else "录屏授权已失效")
                .setContentText(
                    when {
                        fused -> "请点击重试（已停止自动弹窗）"
                        // FSI 未授予时 setFullScreenIntent 退化为普通横幅通知，
                        // 透明页不会被系统自动展开：文案提示手动点击并去开启
                        // 「全屏通知」权限（检测项 full_screen_intent 可直达）
                        !EnvCheckManager.canUseFullScreenIntent(this) ->
                            "点击即可恢复；若未自动弹出，请先开启本应用的全屏通知权限"
                        else -> "点击即可自动恢复，无需手动确认"
                    }
                )
                .setContentIntent(pendingIntent)
                // 锁屏/无前台界面时由系统直接展开为全屏授权页
                .setFullScreenIntent(pendingIntent, true)
                .setWhen(System.currentTimeMillis())
                .build()
            notificationManager.notify(RECOVERY_NOTIFY_ID, notification)
            captureDiag("recovery notice: notify 完成 id=$RECOVERY_NOTIFY_ID fsi=$fsiAllowed")
        } catch (e: Exception) {
            Log.w(logTag, "发送授权恢复通知失败", e)
            captureDiag("recovery notice: notify 异常 ${e.javaClass.simpleName} msg=${e.message}")
        }
    }

    @SuppressLint("WrongConstant")
    private fun createSurface(): Surface? {
        return if (useVP9) {
            // TODO
            null
        } else {
            Log.d(logTag, "ImageReader.newInstance:INFO:$SCREEN_INFO")
            imageReader =
                ImageReader.newInstance(
                    SCREEN_INFO.width,
                    SCREEN_INFO.height,
                    PixelFormat.RGBA_8888,
                    4
                ).apply {
                    setOnImageAvailableListener({ imageReader: ImageReader ->
                        try {
                            // If not call acquireLatestImage, listener will not be called again
                            imageReader.acquireLatestImage().use { image ->
                                if (image == null || !isStart) return@setOnImageAvailableListener
                                val frameNow = SystemClock.elapsedRealtime()
                                frameTotalCounter++
                                // 新代次首帧：证实采集链真正供帧，翻转健康位并记录首帧延迟。
                                // 锁屏态 VirtualDisplay 本就不产帧，首帧可能解锁后才到，
                                // delay 时长是区分"僵尸恢复"与"恢复慢"的一手证据；每代次只打一次。
                                if (!projectionHealthy && mediaProjection != null) {
                                    projectionHealthy = true
                                    projectionGenFirstFrameMs = frameNow
                                    captureDiag(
                                        "mp first frame gen=$projectionGeneration " +
                                            "delay=${frameNow - projectionGenEstablishedMs}ms " +
                                            "origin=$projectionOrigin totalFrames=$frameTotalCounter " +
                                            "interactive=${powerManager.isInteractive} " +
                                            "locked=${keyguardManager?.isKeyguardLocked}"
                                    )
                                }
                                // 帧流存活证据：看门狗据此解除"亮屏后等帧"状态
                                if (awaitingFramesSinceMs != 0L) {
                                    val waitedMs = frameNow - awaitingFramesSinceMs
                                    // 恢复事件后的首批帧到达：采集链自愈确认，清零熔断计数
                                    awaitingFramesSinceMs = 0L
                                    stallRebuildCount = 0
                                    stallWindowStartMs = 0L
                                    silentProbeFired = false
                                    // 新会话已证实能供帧：零帧重授权熔断一并解除，
                                    // 后续再次僵死时允许完整两级处置重新跑一轮
                                    if (zeroFrameReauthCount != 0) {
                                        captureDiag("frames recovered：零帧重授权计数清零（原值 $zeroFrameReauthCount）")
                                        zeroFrameReauthCount = 0
                                    }
                                    captureDiag(
                                        "frames recovered：等待 ${waitedMs}ms 后首批帧到达，" +
                                            "totalFrames=$frameTotalCounter"
                                    )
                                }
                                lastFrameElapsedMs = frameNow
                                val planes = image.planes
                                val buffer = planes[0].buffer
                                buffer.rewind()
                                FFI.onVideoFrameUpdate(buffer)
                            }
                        } catch (ignored: java.lang.Exception) {
                        }
                    }, serviceHandler)
                }
            Log.d(logTag, "ImageReader.setOnImageAvailableListener done")
            imageReader?.surface
        }
    }

    fun onVoiceCallStarted(): Boolean {
        return audioRecordHandle.onVoiceCallStarted(mediaProjection)
    }

    fun onVoiceCallClosed(): Boolean {
        return audioRecordHandle.onVoiceCallClosed(mediaProjection)
    }

    // 与 stopCapture/applyProjection 共用同一把实例锁：Rust 侧启停调用来自不同
    // 线程，不加锁时迟到的 stopCapture 可能交错进 startCapture 中段，把新会话
    // 刚建好的 surface/imageReader 释放掉（内建锁可重入，同线程嵌套调用安全）
    @Synchronized
    fun startCapture(): Boolean {
        if (isStart) {
            return true
        }
        com.starcaretech.a.adb.AdbAuthManager.trace(
            applicationContext, "startCapture: enter（vp9=$useVP9 projection=${mediaProjection != null}）")
        if (mediaProjection == null) {
            // ① 先试静默恢复（内存 token 优先、落盘缓存兜底）：成功则零 UI 续采，
            //    锁屏/后台均可完成，避免走到亮屏拉页的 shell 链或等人点通知。
            //    本方法与 startCapture 同为实例锁，同线程递归重入安全。
            if (tryRestoreMediaProjection()) {
                Log.i(logTag, "startCapture 前静默恢复 projection 成功，直接续采")
                return startCapture()
            }
            Log.w(logTag, "startCapture fail,mediaProjection is null")
            // 主控连接进来但录屏会话不存在（锁屏后进程被看门狗重建、token 不可缓存机型）：
            // 触发恢复引导——前台则弹一次确认框，锁屏/后台则刷新恢复通知等用户点。
            // 10s 节流，避免 Rust 重试 startCapture 时反复 notify
            val now = SystemClock.elapsedRealtime()
            if (now - lastCapturePromptMs > 10_000L) {
                lastCapturePromptMs = now
                // 真实故障现场：被控息屏待机时 projection 已被 ROM 收回，主控连入
                // 只收到失败、用户看到"等待画面传输"。立即静默上报，不再只发本地通知。
                captureDiag(
                    "startCapture 失败: mediaProjection=null（连入时无录屏会话）" +
                        "interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked}"
                )
                reportCaptureStall("start_no_projection")
                requestMediaProjectionWithNotice()
            }
            return false
        }

        // 必须在任何 setSurface/createVirtualDisplay 之前刷新：这些调用可能立刻
        // 把 onResumed 回调投递给 serviceHandler，回调据此判断是不是"我们自己
        // 切 surface"（@Volatile 保证回调线程先看到本次时间戳而非上一轮旧值）
        captureStartedMs = SystemClock.elapsedRealtime()

        updateScreenInfo(resources.configuration.orientation)
        Log.d(logTag, "Start Capture")
        surface = createSurface()
        if (surface == null) {
            Log.w(logTag, "startCapture fail,surface is null")
            captureDiag("startCapture 失败: surface=null（vp9=$useVP9）")
            reportCaptureStall("start_surface_null")
            return false
        }

        val displayReady = if (useVP9) {
            startVP9VideoRecorder(mediaProjection!!)
        } else {
            startRawVideoRecorder(mediaProjection!!)
        }
        if (!displayReady) {
            com.starcaretech.a.adb.AdbAuthManager.trace(
                applicationContext, "startCapture: 编码器/VirtualDisplay 启动失败 displayReady=false")
            // 主控连入时编码器/VD 建不起来必然无画面，立即静默上报告警
            reportCaptureStall("start_encoder_fail")
            // MediaProjection 已失效：onProjectionInvalid 已清理会话并弹出授权引导。
            // 必须在这里中止——旧实现吞掉异常后继续把 _isStart 置 true 并向 Rust
            // 声明 video 可用，但根本没有 VirtualDisplay 供帧，连接进来时会状态错乱。
            // 标记：新授权建立后自动续采集（客户端无需重连）
            resumeWanted = true
            stopCapture()
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!audioRecordHandle.createAudioRecorder(false, mediaProjection)) {
                Log.d(logTag, "createAudioRecorder fail")
            } else {
                Log.d(logTag, "audio recorder start")
                audioRecordHandle.startAudioRecorder()
            }
        }
        checkMediaPermission()
        _isStart = true
        FFI.setFrameRawEnable("video",true)
        MainActivity.rdClipboardManager?.setCaptureStarted(_isStart)
        // 启动帧停滞看门狗：只做巡检，是否判定由"亮屏/onResumed 后等帧"状态门控
        captureStartedMs = SystemClock.elapsedRealtime()
        silentProbeFired = false
        // 零帧探针：以启动时累计帧为基线，新采集周期重新评估；息屏标志也按
        // 注释语义在新采集周期复位（此前无复位点，见过一次息屏后会终身为 true）
        frameBaselineAtStart = frameTotalCounter
        noFrameEverFired = false
        screenOffSeenDuringCapture = !powerManager.isInteractive
        serviceHandler?.let { h ->
            h.removeCallbacks(frameWatchdogRunnable)
            h.postDelayed(frameWatchdogRunnable, FRAME_WATCHDOG_INTERVAL_MS)
        }
        // 构建标识：任何一次 capture_stall 上报带上此行，即可确认用户装的是含
        // 看门狗+轮询兜底+静默探针的新包（DiagUploader 另自带 ver_code 可交叉验证）
        captureDiag(
            "watchdog armed sdk=${Build.VERSION.SDK_INT} reuseVD=$reuseVirtualDisplay " +
                "tick=${FRAME_WATCHDOG_INTERVAL_MS}ms stall=${FRAME_STALL_THRESHOLD_MS}ms"
        )
        // 关键：启动即进入等帧态，不再依赖锁屏/亮屏翻转事件。
        // 旧逻辑下若解锁翻转发生在 isStart=false 的竞速窗口，pollScreenStateFlip
        // 会把 prev 状态无条件刷新，startCapture 后再也看不到 locked→unlocked 沿，
        // awaiting 恒为 0，checkFrameStall 整条软重建/重授权链永不触发
        // （vivo Android16 实测僵尸 projection 只上报 no_frame_ever 不自救的根因）。
        // 正常供帧时首批帧 1~2s 内到达并自动清零，静态桌面零误判。
        beginAwaitingFrames("start_capture")
        return true
    }

    @Synchronized
    fun stopCapture(forceReleaseDisplay: Boolean = false) {
        Log.d(logTag, "Stop Capture（forceReleaseDisplay=$forceReleaseDisplay）")
        // 停止帧停滞巡检与一切待执行的单次校验
        serviceHandler?.let { h ->
            h.removeCallbacks(frameWatchdogRunnable)
            h.removeCallbacks(frameStallCheckOnce)
        }
        awaitingFramesSinceMs = 0L
        FFI.setFrameRawEnable("video",false)
        _isStart = false
        MainActivity.rdClipboardManager?.setCaptureStarted(_isStart)
        // release video
        // forceReleaseDisplay：帧停滞软重建时使用。常规断开只 setSurface(null)
        // 复用 VirtualDisplay；僵尸场景病根常在 display 层，必须彻底 release
        // 让 startCapture 全新创建（API>33 默认走复用分支）
        if (reuseVirtualDisplay && !forceReleaseDisplay) {
            // The virtual display video projection can be paused by calling `setSurface(null)`.
            // https://developer.android.com/reference/android/hardware/display/VirtualDisplay.Callback
            // https://learn.microsoft.com/en-us/dotnet/api/android.hardware.display.virtualdisplay.callback.onpaused?view=net-android-34.0
            virtualDisplay?.setSurface(null)
        } else {
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null
        }
        // suface needs to be release after `imageReader.close()` to imageReader access released surface
        // https://github.com/rustdesk/rustdesk/issues/4118#issuecomment-1515666629
        imageReader?.close()
        imageReader = null
        videoEncoder?.let {
            // VP9 走 ImageReader 输入模式时 signalEndOfInputStream 会抛异常，不影响释放
            runCatching { it.signalEndOfInputStream() }
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        videoEncoder = null
        // suface needs to be release after `imageReader.close()` to imageReader access released surface
        // https://github.com/rustdesk/rustdesk/issues/4118#issuecomment-1515666629
        surface?.release()

        // release audio
        _isAudioStart = false
        audioRecordHandle.tryReleaseAudio()
    }

    fun destroy() {
        // 幂等守卫：onTaskRemoved / MainActivity stop_service / 系统销毁迟到回调
        // 可能并发或重复进入。旧实现无早退，第二次调用会再发一次 FFI.stopService()
        // （历史事故：3.6ms 内双发把 Rust 信令引擎干死，永久离线）。
        // onStartCommand 收到启动类 action 时会复位此标记，重新启用服务不受影响。
        if (serviceDestroyed) {
            Log.i(logTag, "destroy() 重复调用已忽略：首次 destroy 已完成停服（serviceDestroyed=true）")
            captureDiag("destroy() skipped: already destroyed gen=$projectionGeneration")
            return
        }
        // 调用栈诊断：Rust 侧两次 FFI.stopService 的来源追踪
        val stack = Thread.currentThread().stackTrace
            .filter { it.className.contains("starcaretech") || it.className.contains("rustdesk") }
            .take(6)
            .joinToString(" → ") { "${it.fileName}:${it.lineNumber}#${it.methodName}" }
        Log.d(logTag, "destroy service from: $stack")
        captureDiag("destroy() called gen=$projectionGeneration from_stack=$stack")
        // 用户主动关服：清除在线意愿并取消进程外看门狗，避免被 Job/无障碍重新拉起
        WatchdogScheduler.setServiceWanted(applicationContext, false)
        markServiceAlive(false)
        // 先注销回调并置位销毁标记，防止系统随后回调 onStop 又弹出授权请求
        serviceDestroyed = true
        // 移除待执行的静默拒绝重试，防 destroy 后 Runnable 残留回调已释放实例
        silentRejectHandler.removeCallbacks(silentRejectRetryRunnable)
        disarmBootAutoPrompt("服务销毁")
        _isReady = false
        _isAudioStart = false

        // 纵深防御：无论从哪个入口调用 destroy，都保证 Rust 信令真正停止
        // （stop-service=Y + 重启 mediator 后不再向 hbbs 注册）。
        // 重复调用已在函数入口被 serviceDestroyed 守卫拦截，此处全程只执行一次。
        runCatching { FFI.stopService() }

        stopCapture()

        if (reuseVirtualDisplay) {
            virtualDisplay?.release()
            virtualDisplay = null
        }

        projectionCallback?.let { cb -> runCatching { mediaProjection?.unregisterCallback(cb) } }
        projectionCallback = null
        mediaProjection = null
        // 主动停服：内存授权同步作废，避免下次启动绕过完整授权流程
        inMemoryProjectionIntent = null
        checkMediaPermission()
        releaseKeepAlive()
        stopForeground(true)
        stopService(Intent(this, FloatingWindowService::class.java))
        stopSelf()
    }

    fun checkMediaPermission(): Boolean {
        if (isReady) {
            // 授权恢复成功，撤下"录屏授权已失效"的引导通知
            runCatching { notificationManager.cancel(RECOVERY_NOTIFY_ID) }
        }
        Handler(Looper.getMainLooper()).post {
            MainActivity.flutterMethodChannel?.invokeMethod(
                "on_state_changed",
                mapOf("name" to "media", "value" to isReady.toString())
            )
        }
        Handler(Looper.getMainLooper()).post {
            MainActivity.flutterMethodChannel?.invokeMethod(
                "on_state_changed",
                mapOf("name" to "input", "value" to InputService.isOpen.toString())
            )
        }
        return isReady
    }

    private fun startRawVideoRecorder(mp: MediaProjection): Boolean {
        Log.d(logTag, "startRawVideoRecorder,screen info:$SCREEN_INFO")
        if (surface == null) {
            Log.d(logTag, "startRawVideoRecorder failed,surface is null")
            return false
        }
        return createOrSetVirtualDisplay(mp, surface!!)
    }

    private fun startVP9VideoRecorder(mp: MediaProjection): Boolean {
        createMediaCodec()
        videoEncoder?.let {
            surface = it.createInputSurface()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                surface!!.setFrameRate(1F, FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
            it.setCallback(cb)
            it.start()
            return createOrSetVirtualDisplay(mp, surface!!)
        }
        return false
    }

    // https://github.com/bk138/droidVNC-NG/blob/b79af62db5a1c08ed94e6a91464859ffed6f4e97/app/src/main/java/net/christianbeier/droidvnc_ng/MediaProjectionService.java#L250
    // Reuse virtualDisplay if it exists, to avoid media projection confirmation dialog every connection.
    private fun createOrSetVirtualDisplay(mp: MediaProjection, s: Surface): Boolean {
        return try {
            virtualDisplay?.let {
                it.resize(SCREEN_INFO.width, SCREEN_INFO.height, SCREEN_INFO.dpi)
                it.setSurface(s)
            } ?: let {
                virtualDisplay = mp.createVirtualDisplay(
                    "StarcareVD",
                    SCREEN_INFO.width, SCREEN_INFO.height, SCREEN_INFO.dpi, VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    // 注册生命周期回调：onPaused/onResumed（API33+）用于识别
                    // 锁屏暂停镜像后"假恢复"的僵尸 VirtualDisplay
                    s, virtualDisplayCallback, serviceHandler
                )
            }
            true
        } catch (e: SecurityException) {
            Log.w(logTag, "createOrSetVirtualDisplay: got SecurityException, projection revoked")
            // 会话已失效：释放状态并重新拉起用户确认流程（带全屏通知兜底）
            onProjectionInvalid()
            false
        } catch (e: IllegalStateException) {
            // 部分 ROM 在 projection 已停止时 createVirtualDisplay 抛 IllegalStateException；
            // 也可能只是启停交错下的 VirtualDisplay 复用状态抖动。先释放旧 display 用
            // 同一 projection 原子重建一次，仍失败才判定授权失效——避免一次瞬时异常
            // 就把录屏会话判死（接受控制开关被连带关闭、还要用户重新授权）
            Log.w(logTag, "createOrSetVirtualDisplay: IllegalStateException, retry once with same projection", e)
            runCatching { virtualDisplay?.release() }
            virtualDisplay = try {
                mp.createVirtualDisplay(
                    "StarcareVD",
                    SCREEN_INFO.width, SCREEN_INFO.height, SCREEN_INFO.dpi, VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    s, virtualDisplayCallback, serviceHandler
                )
            } catch (e2: Exception) {
                Log.w(logTag, "createVirtualDisplay retry fail, projection invalid", e2)
                onProjectionInvalid()
                null
            }
            virtualDisplay != null
        }
    }

    private val cb: MediaCodec.Callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}
        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}

        override fun onOutputBufferAvailable(
            codec: MediaCodec,
            index: Int,
            info: MediaCodec.BufferInfo
        ) {
            codec.getOutputBuffer(index)?.let { buf ->
                sendVP9Thread.execute {
                    val byteArray = ByteArray(buf.limit())
                    buf.get(byteArray)
                    // sendVp9(byteArray)
                    codec.releaseOutputBuffer(index, false)
                }
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(logTag, "MediaCodec.Callback error:$e")
        }
    }

    private fun createMediaCodec() {
        Log.d(logTag, "MediaFormat.MIMETYPE_VIDEO_VP9 :$MIME_TYPE")
        videoEncoder = MediaCodec.createEncoderByType(MIME_TYPE)
        val mFormat =
            MediaFormat.createVideoFormat(MIME_TYPE, SCREEN_INFO.width, SCREEN_INFO.height)
        mFormat.setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_KEY_BIT_RATE)
        mFormat.setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_KEY_FRAME_RATE)
        mFormat.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        )
        mFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
        try {
            videoEncoder!!.configure(mFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            Log.e(logTag, "mEncoder.configure fail!")
        }
    }

    private fun initNotification() {
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationChannel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channelId = "starcare"
            // 清理技术指纹整改前的旧渠道，避免系统通知设置里残留废弃条目
            notificationManager.deleteNotificationChannel("RustDesk")
            val channelName = "Rust-Desk Service"
            val channel = NotificationChannel(
                channelId,
                channelName, NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Rust-Desk Service Channel"
            }
            channel.lightColor = Color.BLUE
            channel.lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            notificationManager.createNotificationChannel(channel)
            channelId
        } else {
            ""
        }
    }

    @SuppressLint("UnspecifiedImmutableFlag")
    private fun createForegroundNotification() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            putExtra("type", type)
        }
        val pendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.getActivity(this, 0, intent, FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE)
        } else {
            PendingIntent.getActivity(this, 0, intent, FLAG_UPDATE_CURRENT)
        }
        val notification = newNotificationBuilder()
            .setOngoing(true)
            .setSmallIcon(R.mipmap.ic_stat_logo)
            .setDefaults(Notification.DEFAULT_ALL)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentTitle(DEFAULT_NOTIFY_TITLE)
            .setContentText(translate(DEFAULT_NOTIFY_TEXT))
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .setColor(ContextCompat.getColor(this, R.color.primary))
            .setWhen(System.currentTimeMillis())
            .build()
        startForeground(DEFAULT_NOTIFY_ID, notification)
    }

    private fun loginRequestNotification(
        clientID: Int,
        type: String,
        username: String,
        peerId: String
    ) {
        val notification = newNotificationBuilder()
            .setOngoing(false)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentTitle(translate("Do you accept?"))
            .setContentText("$type:$username-$peerId")
            // .setStyle(MediaStyle().setShowActionsInCompactView(0, 1))
            // .addAction(R.drawable.check_blue, "check", genLoginRequestPendingIntent(true))
            // .addAction(R.drawable.close_red, "close", genLoginRequestPendingIntent(false))
            .build()
        notificationManager.notify(getClientNotifyID(clientID), notification)
    }

    private fun onClientAuthorizedNotification(
        clientID: Int,
        type: String,
        username: String,
        peerId: String
    ) {
        cancelNotification(clientID)
        val notification = newNotificationBuilder()
            .setOngoing(false)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentTitle("$type ${translate("Established")}")
            .setContentText("$username - $peerId")
            .build()
        notificationManager.notify(getClientNotifyID(clientID), notification)
    }

    private fun voiceCallRequestNotification(
        clientID: Int,
        type: String,
        username: String,
        peerId: String
    ) {
        val notification = newNotificationBuilder()
            .setOngoing(false)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentTitle(translate("Do you accept?"))
            .setContentText("$type:$username-$peerId")
            .build()
        notificationManager.notify(getClientNotifyID(clientID), notification)
    }

    private fun getClientNotifyID(clientID: Int): Int {
        return clientID + NOTIFY_ID_OFFSET
    }

    fun cancelNotification(clientID: Int) {
        notificationManager.cancel(getClientNotifyID(clientID))
    }

    @SuppressLint("UnspecifiedImmutableFlag")
    private fun genLoginRequestPendingIntent(res: Boolean): PendingIntent {
        val intent = Intent(this, MainService::class.java).apply {
            action = ACT_LOGIN_REQ_NOTIFY
            putExtra(EXT_LOGIN_REQ_NOTIFY, res)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.getService(this, 111, intent, FLAG_IMMUTABLE)
        } else {
            PendingIntent.getService(this, 111, intent, FLAG_UPDATE_CURRENT)
        }
    }

    private fun setTextNotification(_title: String?, _text: String?) {
        val title = _title ?: DEFAULT_NOTIFY_TITLE
        val text = _text ?: translate(DEFAULT_NOTIFY_TEXT)
        val notification = newNotificationBuilder()
            .clearActions()
            .setStyle(null)
            .setContentTitle(title)
            .setContentText(text)
            .build()
        notificationManager.notify(DEFAULT_NOTIFY_ID, notification)
    }

    /**
     * 远程取日志：设备头 + logcat + 采集链诊断快照，写到
     * <Rust APP_DIR>/remote_diag/remote_diag_<nonce>.log（Rust log_collect.rs 轮询此路径，
     * 8s 超时）。APP_DIR 取自主服务同源 prefs（Flutter documents 目录，本机即 app_flutter，
     * 不是 filesDir）。任何异常只落本地错误，不抛出（JNI 回调不能崩）。
     */
    private fun collectRemoteLog(nonce: String) {
        val tag = "remote_diag"
        if (!Regex("^[0-9a-f]{64}$").matches(nonce)) {
            Log.w(tag, "非法 nonce，拒绝: $nonce"); return
        }
        // 产物根目录必须与 Rust Config::path("")（APP_DIR）逐字一致，Rust 只轮询该路径。
        // APP_DIR 来自 Flutter getApplicationDocumentsDirectory()：Flutter 3.24.5 引擎
        // 实际是 Context.getDir("flutter")=/data/user/0/<pkg>/app_flutter，并非 filesDir
        // （filesDir 是 .../<pkg>/files）。MainService.onCreate 用同一 prefs 值调
        // FFI.startServer，故以该 prefs 为唯一准绳；prefs 缺失时按引擎推导兜底。
        val prefAppDir = applicationContext
            .getSharedPreferences(KEY_SHARED_PREFERENCES, MODE_PRIVATE)
            .getString(KEY_APP_DIR_CONFIG_PATH, "")
            ?.takeIf { it.isNotBlank() }
        val appDir = prefAppDir
            ?: filesDir.parentFile?.let { java.io.File(it, "app_flutter").absolutePath }
            ?: filesDir.absolutePath
        val out = java.io.File(java.io.File(appDir, "remote_diag"), "remote_diag_$nonce.log")
        try {
            out.parentFile?.mkdirs()
            if (out.exists()) out.delete()
            val sb = StringBuilder()
            // ① 设备/应用信息头
            sb.append("===== DEVICE =====\n")
                .append("time=").append(java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())).append('\n')
                .append("manufacturer=").append(android.os.Build.MANUFACTURER)
                .append(" model=").append(android.os.Build.MODEL)
                .append(" device=").append(android.os.Build.DEVICE).append('\n')
                .append("android=").append(android.os.Build.VERSION.RELEASE)
                .append(" sdk=").append(android.os.Build.VERSION.SDK_INT).append('\n')
                .append("package=").append(packageName)
                .append(" diag_root=").append(appDir).append('\n')
            runCatching {
                @Suppress("DEPRECATION")
                val pi = packageManager.getPackageInfo(packageName, 0)
                val vc = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
                sb.append("versionName=").append(pi.versionName).append(" versionCode=").append(vc).append('\n')
            }.onFailure { sb.append("version=<error: ${it.javaClass.simpleName}>\n") }
            runCatching { sb.append("flavor=").append(com.starcaretech.a.BuildConfig.FLAVOR).append('\n') }
                .onFailure { /* BuildConfig 引用不到时忽略，不影响主功能 */ }
            // 构建溯源：git 提交/分支/脏标记/构建时间，出问题的包可直接映射到源码提交
            runCatching {
                sb.append("gitCommit=").append(com.starcaretech.a.BuildConfig.GIT_COMMIT)
                    .append(" gitBranch=").append(com.starcaretech.a.BuildConfig.GIT_BRANCH)
                    .append(" gitDirty=").append(com.starcaretech.a.BuildConfig.GIT_DIRTY)
                    .append('\n')
                    .append("buildTime=").append(com.starcaretech.a.BuildConfig.BUILD_TIME).append('\n')
            }.onFailure { sb.append("build=<error: ${it.javaClass.simpleName}>\n") }
            sb.append("locked=").append(keyguardManager?.isKeyguardLocked)
                .append(' ').append(powerStateLine()).append("\n\n")
            // ② logcat（先最近 2000 行；失败退回按 pid 过滤；再失败占位）
            // 已用黑名单剔除 ROM/系统框架灌进本 uid 缓冲的高频噪声（实测占 85%：
            // AudioManager.getMode 每 2s 一行、A11yInputMethod、ViewRootImplStubImpl 等），
            // 未知 tag 一律保留，避免误杀将来出现的新异常。
            sb.append("===== LOGCAT =====\n")
            var got = false
            for (cmd in listOf(arrayOf("logcat", "-d", "-t", "2000"),
                               arrayOf("logcat", "-d", "--pid=${android.os.Process.myPid()}"))) {
                runCatching {
                    val p = Runtime.getRuntime().exec(cmd)
                    val txt = filterLogcatNoise(p.inputStream.bufferedReader().readText())
                    // 单段限 ~1MB，防异常 ROM 灌爆
                    sb.append(if (txt.length > 1_000_000) txt.substring(txt.length - 1_000_000) else txt)
                    p.waitFor()
                    if (txt.isNotBlank()) got = true
                }
                if (got) break
            }
            if (!got) sb.append("<logcat unavailable on this ROM>\n")
            sb.append("\n===== CAPTURE/ADB DIAG SNAPSHOT =====\n")
            // ③ 采集链/亮屏/ADB 诊断环形缓冲（含本次连入亮屏时间线）
            runCatching { sb.append(com.starcaretech.a.adb.AdbAuthManager.diagSnapshot()) }
                .onFailure { sb.append("<diagSnapshot error: ${it.javaClass.simpleName}: ${it.message}>") }
            out.writeText(sb.toString(), Charsets.UTF_8)
            Log.i(tag, "远程诊断已生成: ${out.absolutePath} size=${out.length()}")
            captureDiag("remote_diag: 生成 size=${out.length()} interactive=${powerManager.isInteractive}")
        } catch (e: Throwable) {
            Log.w(tag, "生成远程诊断失败", e)
            runCatching { out.writeText("collectRemoteLog fatal: ${e.javaClass.simpleName}: ${e.message}\n", Charsets.UTF_8) }
        }
    }

    /**
     * logcat 降噪：剔除系统/MIUI 框架在本进程 uid 缓冲里灌的高频无用行。
     * 采用黑名单（而非白名单）——不在名单内的 tag 全部保留，异常栈续行
     * （无 logcat 头）默认保留，避免误杀真正的问题证据。
     */
    private fun filterLogcatNoise(txt: String): String {
        if (txt.isEmpty()) return txt
        val sb = StringBuilder(txt.length)
        for (line in txt.lineSequence()) {
            val m = LOGCAT_TAG_RE.matchEntire(line)
            if (m != null && m.groupValues[1].trim() in NOISY_LOGCAT_TAGS) continue
            sb.append(line).append('\n')
        }
        return sb.toString()
    }

    /**
     * 主控授权连入时主动点亮被控屏幕。
     * 旧逻辑只在收到远程触摸事件时才亮屏（[rustPointerInput]），但息屏后
     * 采集链若已被 ROM 冻结，主控无画面可操作、永远不会产生触摸事件，形成
     * 死循环。在连入这一刻主动亮屏，帧停滞看门狗才能捕获亮屏沿并恢复供帧。
     * - 仅屏幕熄灭时动作，亮屏中重复连入/重连零打扰
     * - 持锁 [SCREEN_WAKE_ON_CONNECT_MS] 覆盖看门狗处置窗口，超时自动释放，
     *   不做连接期间常亮（避免异常耗电），后续触摸事件按原逻辑续 5s
     * - 只点亮、不绕过锁屏密码（系统安全边界）：无密码机主控可上滑进桌面，
     *   有密码机停在锁屏页，锁屏页同样供帧
     */
    private fun wakeUpScreenOnConnect() = requestWakeWithTimeline("connect", SCREEN_WAKE_ON_CONNECT_MS)

    /**
     * 授权前连入（密码输入窗口）的亮屏保活，由 Rust on_open 的
     * pre_login_connection 触发。
     * 纯密码模式下空密码试探不走 CM，MainService 收不到 add_connection，
     * 唯一能感知"主控已在密码框前"的时机就是 TCP/中继连接建立。此时若不
     * 亮屏，息屏设备会在用户输密码的几十秒里重新 Doze/被 ROM 冻结，
     * TestDelay 心跳静默满 30s 即被被控自身或 hbbr 中继静默断连，主控端
     * 只看到"连接被对方关闭"；快速粘贴抢在 30s 内完成则无此问题。
     * - 持锁 [SCREEN_WAKE_PRE_LOGIN_MS]，远大于两侧 30s 断连阈值
     * - 授权成功后 [wakeUpScreenOnConnect] 会立即用 30s 锁顶替本锁
     * - 打洞/中继竞争可能产生多个 on_open，重复调用仅续期，封顶 120s
     */
    private fun wakeUpScreenPreLogin() = requestWakeWithTimeline("pre_login", SCREEN_WAKE_PRE_LOGIN_MS)

    /**
     * 亮屏 + 取证时间线：acquire 后 300ms/1200ms 两次复查 isInteractive，
     * 300ms 仍息屏且 SDK≥27 时拉 WakeScreenActivity 兜底，拉起后再 +2s 复查。
     * 全部走 captureDiag → diagBuffer，随远程取日志回云端，用于区分
     * "wakelock 被 ROM 静默掐掉" vs "屏亮了但息屏采集冻结"。
     * 保留废弃 wakelock acquire：旧机型仍依赖，新 ROM 上 acquire 无害。
     */
    private fun requestWakeWithTimeline(source: String, holdMs: Long) {
        if (powerManager.isInteractive) return
        val heldBefore = wakeLock.isHeld
        var acquireErr: String? = null
        runCatching {
            if (wakeLock.isHeld) wakeLock.release()
            wakeLock.acquire(holdMs)
            Log.i(logTag, "($source) 主动亮屏 wakelock ${holdMs}ms")
        }.onFailure {
            acquireErr = "${it.javaClass.simpleName}:${it.message}"
            Log.w(logTag, "($source) wakeLock acquire 失败", it)
        }
        captureDiag(
            "wake($source): t=0 held_before=$heldBefore acquire_err=$acquireErr " +
                "interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked} sdk=${Build.VERSION.SDK_INT}"
        )
        // 300ms：足够 ROM 响应 ACQUIRE_CAUSES_WAKEUP；仍息屏说明 wakelock 在该机无效
        keepAliveHandler.postDelayed({
            val interactive = powerManager.isInteractive
            captureDiag("wake($source): t=+300ms interactive=$interactive locked=${keyguardManager?.isKeyguardLocked}")
            if (!interactive) tryLaunchWakeActivity(source)
        }, 300)
        // 1200ms：无 Activity 兜底（旧 SDK）或兜底后的自然复查点
        keepAliveHandler.postDelayed({
            captureDiag("wake($source): t=+1200ms interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked}")
        }, 1200)
    }

    /** 现代 API 兜底：息屏且 wakelock 300ms 复查无效时拉透明亮屏页（10s 节流，只点亮不解锁） */
    private fun tryLaunchWakeActivity(source: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            captureDiag("wake($source): sdk<27 无现代兜底，放弃")
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeActivityMs < 10_000L) {
            captureDiag("wake($source): 10s 节流内，跳过透明页")
            return
        }
        lastWakeActivityMs = now
        runCatching {
            startActivity(Intent(this, WakeScreenActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            captureDiag("wake($source): 拉起 WakeScreenActivity")
            // +2s 复查：判定现代 API 在该 ROM 是否也被掐
            keepAliveHandler.postDelayed({
                captureDiag("wake($source): activity+2s interactive=${powerManager.isInteractive} locked=${keyguardManager?.isKeyguardLocked}")
            }, 2_000)
        }.onFailure {
            captureDiag("wake($source): wake_activity=denied:${it.javaClass.simpleName}:${it.message}")
        }
    }

    /**
     * 主控连入时的无障碍自愈。
     * 真实故障：被控放一晚上（息屏/Doze/ROM 省电）后 InputService 被解绑，
     * 进程内 AdbSelfHeal 的 60s 轮询在深度休眠下迟迟不跑，主控连入后扳手
     * 菜单的返回/主页/任务键整次会话缺失。
     * - pm_grant 设备：本地写名单/强制重绑，离线、瞬时
     * - shell_direct 设备：无线调试仍开着则经 adbd 恢复，并自动尝试升级 pm_grant
     * 60s 节流防弱网重连/多个主控连入时重复扫描；恢复失败发通知引导手动开启。
     */
    private fun healInputOnConnect() {
        if (InputService.isOpen) return
        // 仅对曾完成无线调试授权（或已持 WSS）的设备自愈：从未配对的纯手动
        // 设备自动恢复本就无通道，对从未开启输入控制的用户发通知更是骚扰
        if (!com.starcaretech.a.adb.AdbAuthManager.isPaired(applicationContext) &&
            !com.starcaretech.a.adb.AdbAuthManager.isWriteSecureSettingsGranted(applicationContext)
        ) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastInputHealElapsedMs < INPUT_HEAL_THROTTLE_MS) {
            Log.d(logTag, "连入无障碍自愈：节流窗口内跳过")
            return
        }
        lastInputHealElapsedMs = now
        Log.i(logTag, "连入时无障碍未绑定，尝试自动恢复")
        com.starcaretech.a.adb.AdbAuthManager.trace(
            applicationContext,
            "connect: InputService 未绑定，触发连入自愈"
        )
        // enableInput 内含 mDNS 扫描/网络连接，必须在非主线程执行
        thread(name = "input-heal-on-connect") {
            val r = try {
                com.starcaretech.a.adb.AdbAuthManager.enableInput(applicationContext)
            } catch (e: Exception) {
                Log.w(logTag, "连入无障碍自愈异常", e)
                null
            }
            if (r != null && r.ok && InputService.isOpen) {
                Log.i(logTag, "连入无障碍自愈成功 mode=${r.mode}")
                com.starcaretech.a.adb.AdbAuthManager.trace(
                    applicationContext,
                    "connect: 无障碍自愈成功 mode=${r.mode}"
                )
                runCatching { notificationManager.cancel(INPUT_RECOVERY_NOTIFY_ID) }
                // 不经 Flutter：落盘 enable-keyboard 并实时同步所有在线主控，
                // Flutter engine 未启动（纯 Service 进程）时也生效
                runCatching { FFI.setOption("enable-keyboard", "Y") }
                    .onFailure { Log.w(logTag, "FFI.setOption(enable-keyboard,Y) 失败", it) }
                // engine 存活时同步 Dart 侧输入开关（changeStatue 内有去重）
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        MainActivity.flutterMethodChannel?.invokeMethod(
                            "on_state_changed",
                            mapOf("name" to "input", "value" to "true")
                        )
                    }
                }
            } else {
                val mode = r?.mode ?: "exception"
                val detail = r?.detail.orEmpty()
                Log.w(logTag, "连入无障碍自愈失败 mode=$mode detail=$detail")
                com.starcaretech.a.adb.AdbAuthManager.trace(
                    applicationContext,
                    "connect: 无障碍自愈失败 mode=$mode detail=${detail.take(200)}"
                )
                postInputRecoveryNotification(mode)
            }
        }
    }

    /**
     * 连入自愈失败通知：shell_direct 设备夜间无线调试被系统关闭、配对失效等
     * 场景下自动恢复无通道。点击直达 App 并写一次性手动授权标记，弹出传统
     * 手动开启无障碍清单（离线可操作，不依赖无线调试）。
     */
    private fun postInputRecoveryNotification(mode: String) {
        try {
            val text = when (mode) {
                "wireless_debug_off" -> "无线调试已关闭，点击可手动重新开启"
                "not_paired" -> "点击按引导重新开启无障碍服务"
                else -> "自动恢复未成功，点击手动重新开启"
            }
            val intent = Intent(this, MainActivity::class.java)
                .putExtra(
                    com.starcaretech.a.adb.AdbPairingService.EXTRA_MANUAL_FALLBACK,
                    true
                )
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pendingIntent = PendingIntent.getActivity(
                this, 0, intent,
                FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE
            )
            val notification = newNotificationBuilder()
                .setOngoing(false)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentTitle("输入控制已失效")
                .setContentText(text)
                .setContentIntent(pendingIntent)
                .setWhen(System.currentTimeMillis())
                .build()
            notificationManager.notify(INPUT_RECOVERY_NOTIFY_ID, notification)
        } catch (e: Exception) {
            Log.w(logTag, "发送输入控制恢复通知失败", e)
        }
    }
}
