package com.starcaretech.a

/**
 * Handle remote input and dispatch android gesture
 *
 * Inspired by [droidVNC-NG] https://github.com/bk138/droidVNC-NG
 */

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.EditText
import android.view.accessibility.AccessibilityEvent
import android.view.ViewGroup.LayoutParams
import android.view.accessibility.AccessibilityNodeInfo
import android.view.KeyEvent as KeyEventAndroid
import android.view.ViewConfiguration
import android.graphics.Rect
import android.media.AudioManager
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
import android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import java.util.*
import java.lang.Character
import kotlin.math.abs
import kotlin.math.max
import hbb.MessageOuterClass.KeyEvent
import hbb.MessageOuterClass.KeyboardMode
import hbb.KeyEventConverter

// const val BUTTON_UP = 2
// const val BUTTON_BACK = 0x08

const val LEFT_DOWN = 9
const val LEFT_MOVE = 8
const val LEFT_UP = 10
const val RIGHT_UP = 18
// (BUTTON_BACK << 3) | BUTTON_UP
const val BACK_UP = 66
const val WHEEL_BUTTON_DOWN = 33
const val WHEEL_BUTTON_UP = 34
const val WHEEL_DOWN = 523331
const val WHEEL_UP = 963

const val TOUCH_SCALE_START = 1
const val TOUCH_SCALE = 2
const val TOUCH_SCALE_END = 3
const val TOUCH_PAN_START = 4
const val TOUCH_PAN_UPDATE = 5
const val TOUCH_PAN_END = 6

const val WHEEL_STEP = 120
const val WHEEL_DURATION = 50L
const val LONG_TAP_DELAY = 200L

// 无障碍存活期间巡检 MainService 的间隔（进程被 MIUI 异常销毁后快速自愈）
private const val SERVICE_WATCHDOG_INTERVAL_MS = 60_000L

// 录屏弹窗扫描"未找到按钮"属于高频静默路径（每 400ms 一轮），
// 诊断埋点按该间隔节流，避免刷爆 192KB 的 diag 环形缓冲
private const val CONSENT_NO_BUTTON_TRACE_INTERVAL_MS = 2_000L

class InputService : AccessibilityService() {

    companion object {
        // 主线程 onServiceConnected/onDestroy 写，AdbAuthManager 后台线程
        // awaitBound 轮询读：必须 volatile 保证跨线程立即可见
        @Volatile
        var ctx: InputService? = null
        val isOpen: Boolean
            get() = ctx != null

        /**
         * 无障碍真实绑定状态变化时同步给 Flutter：驱动被控端输入开关与
         * enable-keyboard 选项，主控端扳手菜单（返回/主页/任务）据此显隐。
         * 夜间 ROM 回收后服务被重绑/解绑都会实时推送，不必等下次连入。
         * Flutter engine 未启动时 channel 为 null，静默跳过——该场景由
         * MainService 连入自愈后经 FFI.setOption 直写 Rust 兜底。
         */
        fun reportInputStateChanged(open: Boolean) {
            runCatching {
                MainActivity.flutterMethodChannel?.invokeMethod(
                    "on_state_changed",
                    mapOf("name" to "input", "value" to open.toString())
                )
            }
        }

        // ---- 系统录屏授权弹窗自动点击的安全闸门 ----
        // 仅当本应用主动发起 MediaProjection 授权（透明授权页拉起系统确认框）
        // 前后 20 秒内才允许点击，绝不触碰任何其他界面的按钮
        @Volatile
        private var consentPending = false
        @Volatile
        private var consentSince = 0L
        private const val CONSENT_TTL_MS = 20_000L
        // 选择器完整链：展开下拉(1)+选整屏(1)+下一步(1)+最终确认(1)=4，
        // 留 2 次余量应对下拉展开失败重试与多级确认
        private const val CONSENT_MAX_CLICKS = 6

        /**
         * 本轮闸门期间是否真的"见到"过系统录屏确认框窗口（扫描时包名命中白名单）。
         * 透明授权页据此区分两种 resultCode=0：true=框弹过（用户取消或按钮没识别到），
         * false=系统根本没弹框的静默拒绝（vivo Android16 实测 177ms 极速返回）。
         * beginConsentWait 武装时复位，scanAndClickProjectionDialog 命中 pkgOk 置 true。
         */
        @Volatile
        private var dialogEverSeen = false

        /** 供透明授权页查询：本轮闸门是否见过系统确认框窗口 */
        @JvmStatic
        fun wasProjectionDialogEverSeen(): Boolean = dialogEverSeen

        /** 透明授权页发起系统录屏确认前调用 */
        @JvmStatic
        fun beginConsentWait() {
            // Android 14+ 默认录屏授权框是"整个屏幕/单个应用"选择式，
            // 自动点选标签在 HyperOS 等 ROM 不可靠。但透明授权页已通过
            // MediaProjectionConfig.createConfigForDefaultDisplay() 声明
            // 只投整个显示屏，系统会跳过选择器，给只含
            // "应用范围：整个屏幕"静态标签 + "开始/取消"的简化确认框
            //（该框也会出现"整个屏幕"字样，但没有"单个应用"入口）。
            // 若个别 ROM 无视 config 仍弹完整选择器，
            // scanAndClickProjectionDialog 里的 handleProjectionChooser
            // 检测到"单个应用/选择应用"备选入口后接管：先点选"整个屏幕"，
            // 再点"下一步"和最终确认；找不到整屏选项时宁可不点，
            // 绝不会带着默认的单应用范围授权。
            consentPending = true
            consentSince = System.currentTimeMillis()
            // 新一轮授权：复位"见过确认框"标志，保证本轮判定不受上一轮残留污染
            dialogEverSeen = false
            val c = ctx
            if (c == null) {
                // 无服务实例时拿不到 Context 写 diag，仅落 logcat；
                // 服务解绑在快照里另有 InputService#onDestroy 记录可对账
                Log.w(
                    "input service",
                    "自动点击闸门武装失败：无障碍服务未绑定（ctx=null）"
                )
            } else {
                c.startConsentRescue()
            }
        }

        /** 授权结果返回（同意/拒绝）后调用 */
        @JvmStatic
        fun endConsentWait() {
            consentPending = false
            ctx?.let {
                it.stopConsentRescue()
                it.traceConsentEnd("closed")
            }
        }

        /**
         * 关闭"接受控制"总开关时调用：停用无障碍服务本身。
         * API 24+ 走 disableSelf()（Android 11+ 一键授权场景必然满足）；
         * 低版本无无线调试，不会走到这里。
         */
        @JvmStatic
        fun requestDisable() {
            val c = ctx ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Log.i("input service", "按总开关要求停用无障碍服务")
                com.starcaretech.a.adb.AdbAuthManager.trace(
                    c, "InputService#requestDisable 调用 disableSelf（App 主动关闭）"
                )
                c.disableSelf()
            }
        }
    }

    private val logTag = "input service"
    private var leftIsDown = false
    private var touchPath = Path()
    private var stroke: GestureDescription.StrokeDescription? = null
    private var lastTouchGestureStartTime = 0L
    private var mouseX = 0
    private var mouseY = 0
    private var timer = Timer()
    private var recentActionTask: TimerTask? = null
    // 100(tap timeout) + 400(long press timeout)
    private val longPressDuration = ViewConfiguration.getTapTimeout().toLong() + ViewConfiguration.getLongPressTimeout().toLong()

    private val wheelActionsQueue = LinkedList<GestureDescription>()
    private var isWheelActionsPolling = false
    private var isWaitingLongPress = false

    private var fakeEditTextForTextStateCalculation: EditText? = null

    private var lastX = 0
    private var lastY = 0

    private val volumeController: VolumeController by lazy { VolumeController(applicationContext.getSystemService(AUDIO_SERVICE) as AudioManager) }

    @RequiresApi(Build.VERSION_CODES.N)
    fun onMouseInput(mask: Int, _x: Int, _y: Int) {
        val x = max(0, _x)
        val y = max(0, _y)

        if (mask == 0 || mask == LEFT_MOVE) {
            val oldX = mouseX
            val oldY = mouseY
            mouseX = x * SCREEN_INFO.scale
            mouseY = y * SCREEN_INFO.scale
            if (isWaitingLongPress) {
                val delta = abs(oldX - mouseX) + abs(oldY - mouseY)
                Log.d(logTag,"delta:$delta")
                if (delta > 8) {
                    isWaitingLongPress = false
                }
            }
        }

        // left button down, was up
        if (mask == LEFT_DOWN) {
            isWaitingLongPress = true
            timer.schedule(object : TimerTask() {
                override fun run() {
                    if (isWaitingLongPress) {
                        isWaitingLongPress = false
                        continueGesture(mouseX, mouseY)
                    }
                }
            }, longPressDuration)

            leftIsDown = true
            startGesture(mouseX, mouseY)
            return
        }

        // left down, was down
        if (leftIsDown) {
            continueGesture(mouseX, mouseY)
        }

        // left up, was down
        if (mask == LEFT_UP) {
            if (leftIsDown) {
                leftIsDown = false
                isWaitingLongPress = false
                endGesture(mouseX, mouseY)
                return
            }
        }

        if (mask == RIGHT_UP) {
            longPress(mouseX, mouseY)
            return
        }

        if (mask == BACK_UP) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            return
        }

        // long WHEEL_BUTTON_DOWN -> GLOBAL_ACTION_RECENTS
        if (mask == WHEEL_BUTTON_DOWN) {
            timer.purge()
            recentActionTask = object : TimerTask() {
                override fun run() {
                    performGlobalAction(GLOBAL_ACTION_RECENTS)
                    recentActionTask = null
                }
            }
            timer.schedule(recentActionTask, LONG_TAP_DELAY)
        }

        // wheel button up
        if (mask == WHEEL_BUTTON_UP) {
            if (recentActionTask != null) {
                recentActionTask!!.cancel()
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
            return
        }

        if (mask == WHEEL_DOWN) {
            if (mouseY < WHEEL_STEP) {
                return
            }
            val path = Path()
            path.moveTo(mouseX.toFloat(), mouseY.toFloat())
            path.lineTo(mouseX.toFloat(), (mouseY - WHEEL_STEP).toFloat())
            val stroke = GestureDescription.StrokeDescription(
                path,
                0,
                WHEEL_DURATION
            )
            val builder = GestureDescription.Builder()
            builder.addStroke(stroke)
            wheelActionsQueue.offer(builder.build())
            consumeWheelActions()

        }

        if (mask == WHEEL_UP) {
            if (mouseY < WHEEL_STEP) {
                return
            }
            val path = Path()
            path.moveTo(mouseX.toFloat(), mouseY.toFloat())
            path.lineTo(mouseX.toFloat(), (mouseY + WHEEL_STEP).toFloat())
            val stroke = GestureDescription.StrokeDescription(
                path,
                0,
                WHEEL_DURATION
            )
            val builder = GestureDescription.Builder()
            builder.addStroke(stroke)
            wheelActionsQueue.offer(builder.build())
            consumeWheelActions()
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    fun onTouchInput(mask: Int, _x: Int, _y: Int) {
        when (mask) {
            TOUCH_PAN_UPDATE -> {
                mouseX -= _x * SCREEN_INFO.scale
                mouseY -= _y * SCREEN_INFO.scale
                mouseX = max(0, mouseX);
                mouseY = max(0, mouseY);
                continueGesture(mouseX, mouseY)
            }
            TOUCH_PAN_START -> {
                mouseX = max(0, _x) * SCREEN_INFO.scale
                mouseY = max(0, _y) * SCREEN_INFO.scale
                startGesture(mouseX, mouseY)
            }
            TOUCH_PAN_END -> {
                endGesture(mouseX, mouseY)
                mouseX = max(0, _x) * SCREEN_INFO.scale
                mouseY = max(0, _y) * SCREEN_INFO.scale
            }
            else -> {}
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun consumeWheelActions() {
        if (isWheelActionsPolling) {
            return
        } else {
            isWheelActionsPolling = true
        }
        wheelActionsQueue.poll()?.let {
            dispatchGesture(it, null, null)
            timer.purge()
            timer.schedule(object : TimerTask() {
                override fun run() {
                    isWheelActionsPolling = false
                    consumeWheelActions()
                }
            }, WHEEL_DURATION + 10)
        } ?: let {
            isWheelActionsPolling = false
            return
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun performClick(x: Int, y: Int, duration: Long) {
        val path = Path()
        path.moveTo(x.toFloat(), y.toFloat())
        try {
            val longPressStroke = GestureDescription.StrokeDescription(path, 0, duration)
            val builder = GestureDescription.Builder()
            builder.addStroke(longPressStroke)
            Log.d(logTag, "performClick x:$x y:$y time:$duration")
            dispatchGesture(builder.build(), null, null)
        } catch (e: Exception) {
            Log.e(logTag, "performClick, error:$e")
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun longPress(x: Int, y: Int) {
        performClick(x, y, longPressDuration)
    }

    private fun startGesture(x: Int, y: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            touchPath.reset()
        } else {
            touchPath = Path()
        }
        touchPath.moveTo(x.toFloat(), y.toFloat())
        lastTouchGestureStartTime = System.currentTimeMillis()
        lastX = x
        lastY = y
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun doDispatchGesture(x: Int, y: Int, willContinue: Boolean) {
        touchPath.lineTo(x.toFloat(), y.toFloat())
        var duration = System.currentTimeMillis() - lastTouchGestureStartTime
        if (duration <= 0) {
            duration = 1
        }
        try {
            if (stroke == null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    stroke = GestureDescription.StrokeDescription(
                        touchPath,
                        0,
                        duration,
                        willContinue
                    )
                } else {
                    stroke = GestureDescription.StrokeDescription(
                        touchPath,
                        0,
                        duration
                    )
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    stroke = stroke?.continueStroke(touchPath, 0, duration, willContinue)
                } else {
                    stroke = null
                    stroke = GestureDescription.StrokeDescription(
                        touchPath,
                        0,
                        duration
                    )
                }
            }
            stroke?.let {
                val builder = GestureDescription.Builder()
                builder.addStroke(it)
                Log.d(logTag, "doDispatchGesture x:$x y:$y time:$duration")
                dispatchGesture(builder.build(), null, null)
            }
        } catch (e: Exception) {
            Log.e(logTag, "doDispatchGesture, willContinue:$willContinue, error:$e")
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun continueGesture(x: Int, y: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            doDispatchGesture(x, y, true)
            touchPath.reset()
            touchPath.moveTo(x.toFloat(), y.toFloat())
            lastTouchGestureStartTime = System.currentTimeMillis()
            lastX = x
            lastY = y
        } else {
            touchPath.lineTo(x.toFloat(), y.toFloat())
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun endGestureBelowO(x: Int, y: Int) {
        try {
            touchPath.lineTo(x.toFloat(), y.toFloat())
            var duration = System.currentTimeMillis() - lastTouchGestureStartTime
            if (duration <= 0) {
                duration = 1
            }
            val stroke = GestureDescription.StrokeDescription(
                touchPath,
                0,
                duration
            )
            val builder = GestureDescription.Builder()
            builder.addStroke(stroke)
            Log.d(logTag, "end gesture x:$x y:$y time:$duration")
            dispatchGesture(builder.build(), null, null)
        } catch (e: Exception) {
            Log.e(logTag, "endGesture error:$e")
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun endGesture(x: Int, y: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            doDispatchGesture(x, y, false)
            touchPath.reset()
            stroke = null
        } else {
            endGestureBelowO(x, y)
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    fun onKeyEvent(data: ByteArray) {
        val keyEvent = KeyEvent.parseFrom(data)
        val keyboardMode = keyEvent.getMode()

        var textToCommit: String? = null

        // [down] indicates the key's state(down or up).
        // [press] indicates a click event(down and up).
        // https://github.com/rustdesk/rustdesk/blob/3a7594755341f023f56fa4b6a43b60d6b47df88d/flutter/lib/models/input_model.dart#L688
        if (keyEvent.hasSeq()) {
            textToCommit = keyEvent.getSeq()
        } else if (keyboardMode == KeyboardMode.Legacy) {
            if (keyEvent.hasChr() && (keyEvent.getDown() || keyEvent.getPress())) {
                val chr = keyEvent.getChr()
                if (chr != null) {
                    textToCommit = String(Character.toChars(chr))
                }
            }
        } else if (keyboardMode == KeyboardMode.Translate) {
        } else {
        }

        Log.d(logTag, "onKeyEvent $keyEvent textToCommit:$textToCommit")

        var ke: KeyEventAndroid? = null
        if (Build.VERSION.SDK_INT < 33 || textToCommit == null) {
            ke = KeyEventConverter.toAndroidKeyEvent(keyEvent)
        }
        ke?.let { event ->
            if (tryHandleVolumeKeyEvent(event)) {
                return
            } else if (tryHandlePowerKeyEvent(event)) {
                return
            }
        }

        if (Build.VERSION.SDK_INT >= 33) {
            getInputMethod()?.let { inputMethod ->
                inputMethod.getCurrentInputConnection()?.let { inputConnection ->
                    if (textToCommit != null) {
                        textToCommit?.let { text ->
                            inputConnection.commitText(text, 1, null)
                        }
                    } else {
                        ke?.let { event ->
                            inputConnection.sendKeyEvent(event)
                            if (keyEvent.getPress()) {
                                val actionUpEvent = KeyEventAndroid(KeyEventAndroid.ACTION_UP, event.keyCode)
                                inputConnection.sendKeyEvent(actionUpEvent)
                            }
                        }
                    }
                }
            }
        } else {
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                ke?.let { event ->
                    val possibleNodes = possibleAccessibiltyNodes()
                    Log.d(logTag, "possibleNodes:$possibleNodes")
                    for (item in possibleNodes) {
                        val success = trySendKeyEvent(event, item, textToCommit)
                        if (success) {
                            if (keyEvent.getPress()) {
                                val actionUpEvent = KeyEventAndroid(KeyEventAndroid.ACTION_UP, event.keyCode)
                                trySendKeyEvent(actionUpEvent, item, textToCommit)
                            }
                            break
                        }
                    }
                }
            }
        }
    }

    private fun tryHandleVolumeKeyEvent(event: KeyEventAndroid): Boolean {
        when (event.keyCode) {
            KeyEventAndroid.KEYCODE_VOLUME_UP -> {
                if (event.action == KeyEventAndroid.ACTION_DOWN) {
                    volumeController.raiseVolume(null, true, AudioManager.STREAM_SYSTEM)
                }
                return true
            }
            KeyEventAndroid.KEYCODE_VOLUME_DOWN -> {
                if (event.action == KeyEventAndroid.ACTION_DOWN) {
                    volumeController.lowerVolume(null, true, AudioManager.STREAM_SYSTEM)
                }
                return true
            }
            KeyEventAndroid.KEYCODE_VOLUME_MUTE -> {
                if (event.action == KeyEventAndroid.ACTION_DOWN) {
                    volumeController.toggleMute(true, AudioManager.STREAM_SYSTEM)
                }
                return true
            }
            else -> {
                return false
            }
        }
    }

    private fun tryHandlePowerKeyEvent(event: KeyEventAndroid): Boolean {
        if (event.keyCode == KeyEventAndroid.KEYCODE_POWER) {
            // Perform power dialog action when action is up
            if (event.action == KeyEventAndroid.ACTION_UP) {
                performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
            }
            return true
        }
        return false
    }

    private fun insertAccessibilityNode(list: LinkedList<AccessibilityNodeInfo>, node: AccessibilityNodeInfo) {
        if (node == null) {
            return
        }
        if (list.contains(node)) {
            return
        }
        list.add(node)
    }

    private fun findChildNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) {
            return null
        }
        if (node.isEditable() && node.isFocusable()) {
            return node
        }
        val childCount = node.getChildCount()
        for (i in 0 until childCount) {
            val child = node.getChild(i)
            if (child != null) {
                if (child.isEditable() && child.isFocusable()) {
                    return child
                }
                if (Build.VERSION.SDK_INT < 33) {
                    child.recycle()
                }
            }
        }
        for (i in 0 until childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val result = findChildNode(child)
                if (Build.VERSION.SDK_INT < 33) {
                    if (child != result) {
                        child.recycle()
                    }
                }
                if (result != null) {
                    return result
                }
            }
        }
        return null
    }

    private fun possibleAccessibiltyNodes(): LinkedList<AccessibilityNodeInfo> {
        val linkedList = LinkedList<AccessibilityNodeInfo>()
        val latestList = LinkedList<AccessibilityNodeInfo>()

        val focusInput = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        var focusAccessibilityInput = findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)

        val rootInActiveWindow = getRootInActiveWindow()

        Log.d(logTag, "focusInput:$focusInput focusAccessibilityInput:$focusAccessibilityInput rootInActiveWindow:$rootInActiveWindow")

        if (focusInput != null) {
            if (focusInput.isFocusable() && focusInput.isEditable()) {
                insertAccessibilityNode(linkedList, focusInput)
            } else {
                insertAccessibilityNode(latestList, focusInput)
            }
        }

        if (focusAccessibilityInput != null) {
            if (focusAccessibilityInput.isFocusable() && focusAccessibilityInput.isEditable()) {
                insertAccessibilityNode(linkedList, focusAccessibilityInput)
            } else {
                insertAccessibilityNode(latestList, focusAccessibilityInput)
            }
        }

        val childFromFocusInput = findChildNode(focusInput)
        Log.d(logTag, "childFromFocusInput:$childFromFocusInput")

        if (childFromFocusInput != null) {
            insertAccessibilityNode(linkedList, childFromFocusInput)
        }

        val childFromFocusAccessibilityInput = findChildNode(focusAccessibilityInput)
        if (childFromFocusAccessibilityInput != null) {
            insertAccessibilityNode(linkedList, childFromFocusAccessibilityInput)
        }
        Log.d(logTag, "childFromFocusAccessibilityInput:$childFromFocusAccessibilityInput")

        if (rootInActiveWindow != null) {
            insertAccessibilityNode(linkedList, rootInActiveWindow)
        }

        for (item in latestList) {
            insertAccessibilityNode(linkedList, item)
        }

        return linkedList
    }

    private fun trySendKeyEvent(event: KeyEventAndroid, node: AccessibilityNodeInfo, textToCommit: String?): Boolean {
        node.refresh()
        this.fakeEditTextForTextStateCalculation?.setSelection(0,0)
        this.fakeEditTextForTextStateCalculation?.setText(null)

        val text = node.getText()
        var isShowingHint = false
        if (Build.VERSION.SDK_INT >= 26) {
            isShowingHint = node.isShowingHintText()
        }

        var textSelectionStart = node.textSelectionStart
        var textSelectionEnd = node.textSelectionEnd

        if (text != null) {
            if (textSelectionStart > text.length) {
                textSelectionStart = text.length
            }
            if (textSelectionEnd > text.length) {
                textSelectionEnd = text.length
            }
            if (textSelectionStart > textSelectionEnd) {
                textSelectionStart = textSelectionEnd
            }
        }

        var success = false

        Log.d(logTag, "existing text:$text textToCommit:$textToCommit textSelectionStart:$textSelectionStart textSelectionEnd:$textSelectionEnd")

        if (textToCommit != null) {
            if ((textSelectionStart == -1) || (textSelectionEnd == -1)) {
                val newText = textToCommit
                this.fakeEditTextForTextStateCalculation?.setText(newText)
                success = updateTextForAccessibilityNode(node)
            } else if (text != null) {
                this.fakeEditTextForTextStateCalculation?.setText(text)
                this.fakeEditTextForTextStateCalculation?.setSelection(
                    textSelectionStart,
                    textSelectionEnd
                )
                this.fakeEditTextForTextStateCalculation?.text?.insert(textSelectionStart, textToCommit)
                success = updateTextAndSelectionForAccessibiltyNode(node)
            }
        } else {
            if (isShowingHint) {
                this.fakeEditTextForTextStateCalculation?.setText(null)
            } else {
                this.fakeEditTextForTextStateCalculation?.setText(text)
            }
            if (textSelectionStart != -1 && textSelectionEnd != -1) {
                Log.d(logTag, "setting selection $textSelectionStart $textSelectionEnd")
                this.fakeEditTextForTextStateCalculation?.setSelection(
                    textSelectionStart,
                    textSelectionEnd
                )
            }

            this.fakeEditTextForTextStateCalculation?.let {
                // This is essiential to make sure layout object is created. OnKeyDown may not work if layout is not created.
                val rect = Rect()
                node.getBoundsInScreen(rect)

                it.layout(rect.left, rect.top, rect.right, rect.bottom)
                it.onPreDraw()
                if (event.action == KeyEventAndroid.ACTION_DOWN) {
                    val succ = it.onKeyDown(event.getKeyCode(), event)
                    Log.d(logTag, "onKeyDown $succ")
                } else if (event.action == KeyEventAndroid.ACTION_UP) {
                    val success = it.onKeyUp(event.getKeyCode(), event)
                    Log.d(logTag, "keyup $success")
                } else {}
            }

            success = updateTextAndSelectionForAccessibiltyNode(node)
        }
        return success
    }

    fun updateTextForAccessibilityNode(node: AccessibilityNodeInfo): Boolean {
        var success = false
        this.fakeEditTextForTextStateCalculation?.text?.let {
            val arguments = Bundle()
            arguments.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                it.toString()
            )
            success = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        }
        return success
    }

    fun updateTextAndSelectionForAccessibiltyNode(node: AccessibilityNodeInfo): Boolean {
        var success = updateTextForAccessibilityNode(node)

        if (success) {
            val selectionStart = this.fakeEditTextForTextStateCalculation?.selectionStart
            val selectionEnd = this.fakeEditTextForTextStateCalculation?.selectionEnd

            if (selectionStart != null && selectionEnd != null) {
                val arguments = Bundle()
                arguments.putInt(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT,
                    selectionStart
                )
                arguments.putInt(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                    selectionEnd
                )
                success = node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, arguments)
                Log.d(logTag, "Update selection to $selectionStart $selectionEnd success:$success")
            }
        }

        return success
    }


    // ---- 系统录屏授权弹窗自动点击 ----
    private val consentHandler = Handler(Looper.getMainLooper())
    private var consentClicks = 0
    private var consentRescueScheduled = false

    // 单轮授权内的埋点节流状态，startConsentRescue 每轮重置。
    // 扫描每 400ms 一轮、一轮最多 50 次，静默路径必须去重/限频，
    // 否则会刷爆 AdbAuthManager 的 192KB diag 环形缓冲。
    private var consentScanCount = 0
    private var consentRootNullTraced = false
    private var consentEmptyPkgTraced = false
    private var consentChoiceTraced = false
    private var consentEndTraced = false
    private var consentNoButtonTraceAt = 0L
    // 本轮闸门是否已点过"整个屏幕"单选项（选择器只点一次，防止每轮重复点）
    private var consentWholeScreenChosen = false
    // 粘性选择器标志：一旦在本轮闸门中确认过两步选择器，后续扫描即使
    // rootInActiveWindow 瞬时切到别的窗口树也不回落常规确认逻辑
    private var consentChooserConfirmed = false
    // 应用范围下拉是否已尝试展开（HyperOS 整屏项折叠在下拉菜单里）
    private var consentDropdownExpanded = false
    private var consentDropdownExpandAtScan = 0
    // 残留弹出菜单的 dismiss/返回兜底（间隔 2 轮扫描，BACK 全局只发一次）
    private var consentPopupDismissAtScan = 0
    private var consentPopupBackSent = false
    // 关键证据：ROM 实际使用的弹窗宿主包名，每个未知包名每轮只记一次
    private val consentUnknownPkgsTraced = hashSetOf<String>()

    /** 写入与 ADB 诊断同一份环形缓冲，手动上传日志即可回看 */
    private fun consentTrace(text: String) {
        runCatching {
            com.starcaretech.a.adb.AdbAuthManager.trace(
                applicationContext, "录屏自动点击：$text"
            )
        }
    }

    /** 闸门生命周期结束汇总，每轮只输出一次（正常关闭/TTL 超时共用） */
    private fun traceConsentEnd(reason: String) {
        if (consentSince == 0L || consentEndTraced) return
        consentEndTraced = true
        val elapsed = System.currentTimeMillis() - consentSince
        // 结束瞬间的窗口现场快照：dialogEverSeen=false 且顶层仍不是系统弹窗，
        // 即为"系统静默拒弹"的实锤；控件摘要用于事后判读 ROM 把弹窗改成了什么样
        val snapshot = buildConsentWindowSnapshot()
        consentTrace(
            "闸门结束 reason=$reason elapsed=${elapsed}ms " +
                "扫描=$consentScanCount 次 点击=$consentClicks 次 " +
                "dialogEverSeen=$dialogEverSeen$snapshot"
        )
        consentSince = 0L
    }

    /** 闸门结束瞬间的顶层窗口快照：包名 + 最多 12 个可见控件（id/文案/可点击标记） */
    private fun buildConsentWindowSnapshot(): String {
        return runCatching {
            val root = rootInActiveWindow
                ?: return@runCatching " 顶层窗口=null（无障碍取不到活动窗口）"
            val pkg = root.packageName?.toString() ?: "null"
            val items = mutableListOf<String>()
            collectConsentNodeSummary(root, items, 0)
            " 顶层pkg=$pkg 控件=[${items.joinToString(" | ")}]"
        }.getOrElse { " 窗口快照异常 ${it.javaClass.simpleName}: ${it.message}" }
    }

    /** 递归收集控件摘要，深度与数量双封顶，单条文案截断防刷爆诊断缓冲 */
    private fun collectConsentNodeSummary(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
        depth: Int
    ) {
        node ?: return
        if (out.size >= 12 || depth > 8) return
        val label = nodeLabel(node)
        val id = node.viewIdResourceName
        if (label.isNotEmpty() || !id.isNullOrEmpty()) {
            val clickMark = if (node.isClickable) "*" else ""
            val shortLabel = if (label.length > 30) label.take(30) + "…" else label
            out.add("$clickMark${id ?: ""}${if (shortLabel.isNotEmpty()) ":\"$shortLabel\"" else ""}")
        }
        for (i in 0 until node.childCount) {
            collectConsentNodeSummary(node.getChild(i), out, depth + 1)
            if (out.size >= 12) break
        }
    }

    // 系统录屏确认框可能出现的窗口：AOSP 在 framework（包名 "android"），
    // 部分国产 ROM 走 SystemUI/权限控制器
    private val projectionDialogPkgs = setOf(
        "android", "com.android.systemui", "com.android.permissioncontroller"
    )

    // 各 ROM/语言下"同意录屏"按钮文案（精确匹配，不做包含匹配以免误点标题）
    private val positiveTexts = setOf(
        "立即开始", "开始投屏", "立即投屏", "开始共享", "屏幕录制",
        "开始", "允许", "同意", "继续", "确定",
        // HyperOS 4.0 / Android 17（小米 25097RP43C 实测）：确认框按钮改为"共享屏幕"，
        // 旧词库全部 miss，49 次扫描零点击导致无人值守链卡死在最后一步
        "共享屏幕", "立即共享",
        "start now", "start casting", "start", "allow", "continue", "ok", "got it",
        "share screen", "start sharing", "share now"
    )
    private val negativeTexts = setOf(
        "取消", "拒绝", "不要再询问", "cancel", "deny", "don't", "no thanks"
    )

    // 真正的"整个屏幕/单个应用"两步选择器，必然列出"单个应用"一侧的
    // 备选入口；而 createConfigForDefaultDisplay 生效后的简化确认框也含
    // 静态标签"应用范围：整个屏幕"（实测 Android 14/15），不能仅凭
    // "整个屏幕"就判定为选择器，否则会误杀简化框的自动确认。
    // 因此这里只放"应用范围"一侧的选项文案，命中才进入选择器处理。
    // HyperOS Android17 实测文案为"共享一个应用"（"一"不是"单"），
    // 漏匹配会让自动点击带着默认的单应用范围直接确认，授权后零帧。
    private val projectionAppChoiceTexts = setOf(
        "单个应用", "指定应用", "单个应用程序", "仅单个应用",
        "共享单个应用", "共享一个应用", "选择应用", "选择一个应用", "仅共享应用",
        "single app", "a single app", "share a single app",
        "select an app", "choose an app", "app only"
    )

    // 选择器中"整个屏幕"一侧的单选项文案（精确匹配）。命中后先点选它，
    // 再走"下一步/最终确认"，保证拿到的是整屏授权而不是单应用授权。
    private val wholeScreenChoiceTexts = setOf(
        "整个屏幕", "共享整个屏幕", "全部屏幕", "共享全部屏幕",
        "整个显示器", "共享整个显示器", "投射整个屏幕", "整个设备屏幕",
        "share entire screen", "entire screen", "full screen",
        "whole screen", "your entire screen", "this screen"
    )

    // 选择器第一页的"下一步"按钮（仅在已识别选择器流程内使用，
    // 不并入 positiveTexts，避免简化确认框上的语义误伤）
    private val nextStepTexts = setOf(
        "下一步", "next", "next step", "continue"
    )

    private val consentRescue = object : Runnable {
        override fun run() {
            consentRescueScheduled = false
            if (!isConsentActive()) {
                endConsentWait()
                return
            }
            try {
                scanAndClickProjectionDialog()
            } catch (e: Exception) {
                Log.w(logTag, "录屏弹窗自动点击异常", e)
                consentTrace("扫描异常 ${e.javaClass.simpleName}: ${e.message}")
            }
            // 多级弹窗（部分 ROM 有"继续→开始"两步）：在 TTL 内周期重试，点击次数封顶
            if (isConsentActive() && consentClicks < CONSENT_MAX_CLICKS) {
                consentRescueScheduled = true
                consentHandler.postDelayed(this, 400)
            }
        }
    }

    private fun isConsentActive(): Boolean {
        if (!consentPending) return false
        if (System.currentTimeMillis() - consentSince > CONSENT_TTL_MS) {
            consentPending = false
            traceConsentEnd("ttl_timeout")
            return false
        }
        return true
    }

    fun startConsentRescue() {
        // 每轮授权重置节流状态并记录武装起点（含 sdk，便于按系统版本对账）
        consentScanCount = 0
        consentClicks = 0
        consentRootNullTraced = false
        consentEmptyPkgTraced = false
        consentChoiceTraced = false
        consentEndTraced = false
        consentNoButtonTraceAt = 0L
        consentWholeScreenChosen = false
        consentChooserConfirmed = false
        consentDropdownExpanded = false
        consentDropdownExpandAtScan = 0
        consentPopupDismissAtScan = 0
        consentPopupBackSent = false
        consentUnknownPkgsTraced.clear()
        consentTrace(
            "闸门已武装 sdk=${Build.VERSION.SDK_INT} " +
                "ttl=${CONSENT_TTL_MS}ms maxClicks=$CONSENT_MAX_CLICKS"
        )
        if (consentRescueScheduled) return
        consentRescueScheduled = true
        consentHandler.post(consentRescue)
    }

    fun stopConsentRescue() {
        consentRescueScheduled = false
        consentHandler.removeCallbacks(consentRescue)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isConsentActive() || event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        // 窗口出现/变化即尽快扫一次（定时循环兜底，防止部分 ROM 事件稀疏）
        if (!consentRescueScheduled) {
            consentRescueScheduled = true
            consentHandler.post(consentRescue)
        }
    }

    private fun scanAndClickProjectionDialog() {
        consentScanCount++
        val root = rootInActiveWindow
        if (root == null) {
            // 静默路径 1：无障碍服务取不到当前活动窗口（ROM 限制/窗口切换瞬间）
            if (!consentRootNullTraced) {
                consentRootNullTraced = true
                consentTrace("扫描#$consentScanCount 失败：rootInActiveWindow=null（取不到当前窗口内容）")
            }
            return
        }
        val pkg = root.packageName?.toString()
        if (pkg.isNullOrEmpty()) {
            // 静默路径 2：窗口节点没有包名
            if (!consentEmptyPkgTraced) {
                consentEmptyPkgTraced = true
                consentTrace("扫描#$consentScanCount 失败：当前窗口包名为空")
            }
            return
        }
        val pkgOk = projectionDialogPkgs.contains(pkg) || pkg.endsWith(".systemui")
        if (pkgOk && !dialogEverSeen) {
            // 关键翻转：确认框窗口真实出现过。透明页拿它区分"用户取消"与"系统静默拒弹"
            dialogEverSeen = true
            consentTrace("扫描#$consentScanCount 首次见到系统确认框窗口 pkg=$pkg")
        }
        if (!pkgOk) {
            // 静默路径 3（首要嫌疑）：弹窗宿主不在 AOSP 白名单，
            // 如 HyperOS/MIUI 把确认框放进 com.miui.securitycenter 等自有组件。
            // 记录真实包名，每个包名每轮只记一次。
            if (consentUnknownPkgsTraced.add(pkg)) {
                consentTrace("扫描#$consentScanCount 弹窗包名不在白名单，跳过 pkg=$pkg")
            }
            return
        }

        // 两步选择器处理（正常情况下 Android 14+ 已由
        // createConfigForDefaultDisplay 跳过；HyperOS Android17 实测无视
        // config 仍强弹"共享一个应用/下一步"选择器，且默认选中单应用）：
        // 主动点选"整个屏幕" → "下一步" → 最终确认，全程禁止带着默认的
        // 单应用范围直接确认（单应用授权后 VirtualDisplay 零帧，等于失败）。
        // 找不到整屏选项时宁可不点、等 TTL 交回用户，也不确认单应用。
        // 注意：简化框里的静态文案"应用范围：整个屏幕"不算选择器。
        if (handleProjectionChooser(root, pkg)) return

        // 1) 优先按系统 AlertDialog 标准按钮 id 定位
        var target: AccessibilityNodeInfo? =
            root.findAccessibilityNodeInfosByViewId("android:id/button1")
                ?.firstOrNull { isPositiveButton(it) }

        // 2) 文本遍历兜底（MIUI/HyperOS/ColorOS 各种改造）
        if (target == null) {
            target = findPositiveByText(root)
        }

        if (target != null) {
            consentClicks++
            val label = target.text ?: target.contentDescription
            Log.i(logTag, "自动确认系统录屏授权：$label（第 $consentClicks 次）")
            consentTrace("扫描#$consentScanCount 命中按钮\"$label\"，执行点击（第 $consentClicks 次）pkg=$pkg")
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } else {
            // 静默路径 4：包名匹配但找不到确认按钮（ROM 改了控件 id/文案），
            // 2s 限频，避免每轮 50 条重复记录
            val now = System.currentTimeMillis()
            if (now - consentNoButtonTraceAt >= CONSENT_NO_BUTTON_TRACE_INTERVAL_MS) {
                consentNoButtonTraceAt = now
                consentTrace("扫描#$consentScanCount 未找到可点的确认按钮 pkg=$pkg")
            }
        }
    }

    /**
     * 处理"整个屏幕/单个应用"两步选择器。
     * @return true=选择器流程已接管本轮扫描（调用方跳过常规确认按钮逻辑）；
     *         false=不是选择器（或已走到最终确认页），走常规按钮匹配
     *
     * HyperOS Android17 实测形态：应用范围是折叠下拉（"共享一个应用 ⌄"），
     * 整屏项不在当前控件树里，必须先点应用范围行展开弹出菜单再选。
     * 实测弹窗关闭行为不稳定：同一台机有时点选项即关、有时不关。
     *
     * 状态机（每轮扫描最多一个动作，400ms 后的下一轮继续）：
     * 1. 粘性确认选择器后，整屏项可见 → 点选一次，之后绝不再点选项
     *    （再点会命中下拉行标签把弹窗重新打开，23:10 实测导致单应用授权零帧）
     * 2. 整屏项不可见 → 点应用范围行展开下拉（失败允许隔 3 轮重试）
     * 3. 整屏已选且"下一步"可点 → 点"下一步"
     * 4. 弹出菜单仍开（"共享一个应用"节点≥2：行标签+菜单项）→
     *    ACTION_DISMISS，无效再 GLOBAL_ACTION_BACK 一次，绝不点选项
     * 5. 菜单确认关闭且树上存在最终确认按钮 → 放行常规逻辑
     * 安全底线：弹窗状态不明/瞬时切窗时一律挡住不放行，杜绝单应用授权。
     */
    private fun handleProjectionChooser(root: AccessibilityNodeInfo, pkg: String): Boolean {
        val appChoiceNode = findNodeByTexts(root, projectionAppChoiceTexts)
        // 粘性识别：本轮闸门一旦确认过选择器，即使某轮 rootInActiveWindow
        // 瞬时切到其他窗口树（实测 HyperOS 会切到含隐藏"共享屏幕"节点的窗口），
        // 也绝不回落常规逻辑误带单应用范围确认
        if (appChoiceNode == null && !consentChooserConfirmed) return false
        if (appChoiceNode != null) {
            consentChooserConfirmed = true
            if (!consentChoiceTraced) {
                consentChoiceTraced = true
                consentTrace(
                    "扫描#$consentScanCount 检测到两步式选择器（含\"${nodeLabel(appChoiceNode)}\"），" +
                        "接管自动点选 pkg=$pkg"
                )
            }
        }

        // 阶段 1：选"整个屏幕"（只点一次；部分 ROM 选中态 isSelected 不可靠，用标志位兜底）
        if (!consentWholeScreenChosen) {
            val wholeNode = findNodeByTexts(root, wholeScreenChoiceTexts)
            val wholeClickable = wholeNode?.let { clickableSelfOrParentAny(it) }
            if (wholeClickable != null) {
                consentWholeScreenChosen = true
                consentClicks++
                val label = nodeLabel(wholeNode)
                Log.i(logTag, "录屏选择器：点选\"$label\"（第 $consentClicks 次）")
                consentTrace("扫描#$consentScanCount 选择器点选整屏项\"$label\"（第 $consentClicks 次）")
                wholeClickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return true
            }
            // 整屏项不可见：HyperOS 风格折叠在"应用范围"下拉菜单里，
            // 点应用范围行（可点击容器）展开；展开失败隔 3 轮允许重试一次
            if (appChoiceNode != null) {
                val row = clickableSelfOrParentAny(appChoiceNode)
                val canRetryExpand = !consentDropdownExpanded ||
                    consentScanCount - consentDropdownExpandAtScan >= 3
                if (row != null && canRetryExpand) {
                    consentDropdownExpanded = true
                    consentDropdownExpandAtScan = consentScanCount
                    consentClicks++
                    Log.i(logTag, "录屏选择器：展开应用范围下拉（第 $consentClicks 次）")
                    consentTrace("扫描#$consentScanCount 选择器展开应用范围下拉（第 $consentClicks 次）")
                    row.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    return true
                }
            }
            // 整屏项看不到、下拉也无法展开：禁止任何确认，TTL 交回用户
            consentTrace(
                "扫描#$consentScanCount 选择器未找到整屏选项且下拉无法展开，" +
                    "跳过本轮点击（防止单应用授权）pkg=$pkg"
            )
            return true
        }

        // 阶段 2：整屏已选 → 点"下一步"翻到最终确认页
        val nextNode = findNodeByTexts(root, nextStepTexts)
        val nextClickable = nextNode?.let { clickableSelfOrParentAny(it) }
        if (nextClickable != null) {
            consentClicks++
            val label = nodeLabel(nextNode)
            Log.i(logTag, "录屏选择器：点击\"$label\"（第 $consentClicks 次）")
            consentTrace("扫描#$consentScanCount 选择器点击\"$label\"（第 $consentClicks 次）")
            nextClickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            return true
        }

        // 阶段 3：弹出菜单是否仍开着，两个信号任一命中即判定开着：
        //  a) 合并树里"共享一个应用"节点 ≥2（下拉行标签 + 弹出菜单项各一个）；
        //  b) 当前树同时含单应用项与整屏项——菜单关闭后行标签只会显示二者之一，
        //     同时出现只可能是弹出菜单（含 rootInActiveWindow 只返回弹窗子树的情况）。
        // 菜单开着时禁止再点任何选项（二次点击行标签会重开菜单/重置选择，
        // 23:10 实测由此带单应用范围授权零帧），只允许 DISMISS/BACK 关闭。
        val popupOpen = countNodesByTexts(root, projectionAppChoiceTexts) >= 2 ||
            (findNodeByTexts(root, projectionAppChoiceTexts) != null &&
                findNodeByTexts(root, wholeScreenChoiceTexts) != null)
        if (popupOpen) {
            if (consentScanCount - consentPopupDismissAtScan >= 2) {
                consentPopupDismissAtScan = consentScanCount
                val dismissed = root.performAction(AccessibilityNodeInfo.ACTION_DISMISS)
                consentTrace("扫描#$consentScanCount 选择器弹出菜单仍开，ACTION_DISMISS 结果=$dismissed")
                if (!dismissed && !consentPopupBackSent) {
                    consentPopupBackSent = true
                    Log.i(logTag, "录屏选择器：ACTION_DISMISS 无效，发一次全局返回关闭弹出菜单")
                    consentTrace("扫描#$consentScanCount 选择器弹出菜单改走 GLOBAL_ACTION_BACK")
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
            }
            // 菜单还在期间严格挡住，不放行常规确认按钮
            return true
        }

        // 阶段 4：菜单已关闭。只有树上确实存在"对用户可见"的最终确认按钮
        // （共享屏幕/立即开始…）才放行常规逻辑；瞬时切窗/隐藏节点窗口一律挡住，
        // 实测 HyperOS 会给出含隐藏"共享屏幕"节点的窗口，点击即带默认范围误授权
        val positiveNode = findNodeByTexts(root, positiveTexts)
        val positiveVisible = positiveNode?.let { node ->
            node.isVisibleToUser ||
                (clickableSelfOrParentAny(node)?.isVisibleToUser == true)
        } == true
        if (positiveVisible) return false
        consentTrace(
            "扫描#$consentScanCount 选择器菜单已关但未取到可见的最终确认按钮，" +
                "继续阻挡等待（防止瞬时切窗/隐藏节点误授权）"
        )
        return true
    }

    /** 深度优先查找文案（text/contentDescription）与候选集合精确匹配（忽略大小写）的节点 */
    private fun findNodeByTexts(
        node: AccessibilityNodeInfo?,
        texts: Set<String>
    ): AccessibilityNodeInfo? {
        node ?: return null
        val label = nodeLabel(node).lowercase(Locale.ROOT)
        if (label.isNotEmpty() && texts.any { label == it.lowercase(Locale.ROOT) }) {
            return node
        }
        for (i in 0 until node.childCount) {
            findNodeByTexts(node.getChild(i), texts)?.let { return it }
        }
        return null
    }

    /**
     * 统计控件树中文案命中给定词库的节点数。
     * 用于区分 HyperOS 下拉"弹出菜单开/关"：菜单打开时"共享一个应用"同时出现在
     * 下拉行标签和弹出菜单项里（≥2 个节点）；菜单关闭后只剩行标签（1 个）。
     */
    private fun countNodesByTexts(node: AccessibilityNodeInfo?, texts: Set<String>): Int {
        node ?: return 0
        var count = 0
        val label = nodeLabel(node).lowercase(Locale.ROOT)
        if (label.isNotEmpty() && texts.any { label == it.lowercase(Locale.ROOT) }) count++
        for (i in 0 until node.childCount) {
            count += countNodesByTexts(node.getChild(i), texts)
        }
        return count
    }

    private fun nodeLabel(node: AccessibilityNodeInfo): String =
        (node.text?.toString() ?: node.contentDescription?.toString() ?: "").trim()

    private fun isPositiveButton(node: AccessibilityNodeInfo?): Boolean {
        node ?: return false
        val label = nodeLabel(node)
        if (label.isEmpty()) return false
        val low = label.lowercase(Locale.ROOT)
        if (negativeTexts.any { low == it.lowercase(Locale.ROOT) || low.startsWith(it.lowercase(Locale.ROOT)) }) {
            return false
        }
        return positiveTexts.any { low == it.lowercase(Locale.ROOT) }
    }

    private fun findPositiveByText(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        node ?: return null
        if (isPositiveButton(node)) {
            return clickableSelfOrParent(node)
        }
        for (i in 0 until node.childCount) {
            findPositiveByText(node.getChild(i))?.let { return it }
        }
        return null
    }

    /** 文本命中的节点自身或最近的可点击祖先（最多 3 层，且要求是按钮类）才允许点 */
    private fun clickableSelfOrParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 3) {
            val cls = n.className?.toString() ?: ""
            if (n.isClickable && (cls.contains("Button") || n == node)) {
                return n
            }
            n = n.parent
            depth++
        }
        return null
    }

    /**
     * 选择器专用：节点自身或最近的可点击祖先即可（不限控件类型）。
     * 单选行常是 TextView 嵌在可点击 LinearLayout/帧布局里，Button 限制会漏点。
     */
    private fun clickableSelfOrParentAny(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 4) {
            if (n.isClickable) return n
            n = n.parent
            depth++
        }
        return null
    }

    override fun onCreate() {
        super.onCreate()
        // 进程/服务实例创建即落盘：可区分"重开 App 后系统自动拉起的新进程"
        // 与"进程未死、服务仍在"两种情况（PID 不同即进程被杀过）
        com.starcaretech.a.adb.AdbAuthManager.trace(
            applicationContext,
            "InputService#onCreate（系统创建服务实例，pid=${android.os.Process.myPid()}）"
        )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        ctx = this
        com.starcaretech.a.adb.AdbAuthManager.trace(
            applicationContext,
            "InputService#onServiceConnected ★系统已绑定★ pid=${android.os.Process.myPid()}"
        )
        val info = AccessibilityServiceInfo()
        if (Build.VERSION.SDK_INT >= 33) {
            info.flags = FLAG_INPUT_METHOD_EDITOR or FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        } else {
            info.flags = FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        // 注意：setServiceInfo 会覆盖 xml 中的动态配置，事件类型/反馈类型必须
        // 显式声明，否则收不到窗口事件、找不到系统录屏弹窗按钮
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.notificationTimeout = 100L
        // canRetrieveWindowContent 是只能从 xml 元数据静态声明的能力
        //（accessibility_service_config.xml 已置 true，动态 setServiceInfo 不会清掉它），
        // 不能在这里赋值：API34 桩里是只读 getter，强行反射也会被框架忽略
        setServiceInfo(info)
        fakeEditTextForTextStateCalculation = EditText(this)
        // Size here doesn't matter, we won't show this view.
        fakeEditTextForTextStateCalculation?.layoutParams = LayoutParams(100, 100)
        fakeEditTextForTextStateCalculation?.onPreDraw()
        val layout = fakeEditTextForTextStateCalculation?.getLayout()
        Log.d(logTag, "fakeEditTextForTextStateCalculation layout:$layout")
        Log.d(logTag, "onServiceConnected!")

        // 进程外拉起锚点：进程被系统杀掉后，只要无障碍名单里还有本服务，
        // 系统为分发事件会重建本进程并绑定 InputService。此时若用户仍期望
        // 被控在线，立刻拉起 MainService，并每 60s 巡检一次（进程内零成本）。
        StartWatchdog.stage("InputService.onServiceConnected: 拉起看门狗前")
        startServiceWatchdog()
        StartWatchdog.stage("InputService.onServiceConnected: done")
        // 绑定事实同步给 Flutter/在线主控：夜间被 ROM 解绑后，自愈/系统
        // 重绑成功时扳手菜单的返回/主页/任务键当场恢复，无需重连
        reportInputStateChanged(true)
    }

    private val watchdogTick = object : Runnable {
        override fun run() {
            runCatching {
                WatchdogScheduler.ensureServiceRunning(applicationContext, "accessibility")
            }
            watchdogHandler.postDelayed(this, SERVICE_WATCHDOG_INTERVAL_MS)
        }
    }
    private val watchdogHandler by lazy { Handler(Looper.getMainLooper()) }

    private fun startServiceWatchdog() {
        runCatching {
            WatchdogScheduler.ensureServiceRunning(applicationContext, "accessibility_connected")
            WatchdogScheduler.scheduleJob(applicationContext)
        }
        watchdogHandler.removeCallbacks(watchdogTick)
        watchdogHandler.postDelayed(watchdogTick, SERVICE_WATCHDOG_INTERVAL_MS)
    }

    override fun onDestroy() {
        com.starcaretech.a.adb.AdbAuthManager.trace(
            applicationContext,
            "InputService#onDestroy ★服务被解绑/销毁★ pid=${android.os.Process.myPid()}"
        )
        stopConsentRescue()
        runCatching { watchdogHandler.removeCallbacks(watchdogTick) }
        ctx = null
        super.onDestroy()
        // 解绑事实同步：扳手菜单按键随真实绑定状态消失；
        // 若随后被自愈拉回，onServiceConnected 会再推 true
        reportInputStateChanged(false)
    }

    override fun onInterrupt() {}
}
