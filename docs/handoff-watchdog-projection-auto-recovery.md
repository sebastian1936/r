# 交接文档：看门狗冷启动后自动恢复录屏授权（无密码锁屏设备）

> 状态：待开发
> 分支：`1.4.4.1`
> 涉及模块：Android 被控端（Kotlin），不涉及 Rust/Flutter/ADB 配对模块
> 编写日期：2026-12-10
> 基线提交：`4684f6f01`（行号随提交漂移，一律以符号名 grep 为准）
> 证据来源：红米 K30S 手动诊断日志包 `rustdesk_manual_logs_1898349694_..._091224_manual_0829b686`（2026-12-10 09:12 采集）

---

## 1. 问题现象

设备夜间被 ROM 杀掉进程后，早上主控可以**连上设备（信令在线、TCP 连接正常建立），但永远黑屏**，必须人工在物理设备上打开一次 App、完成系统录屏授权后才有画面。

实测时间线（2026-12-09 ~ 12-10）：

1. `23:18:17` 旧进程被 MIUI 静默杀死（无 panic/crash，前台服务也没保住，日志在保活中途戛然而止）；
2. `23:23:19` JobScheduler 看门狗在 5 分钟内拉起新进程（pid 24159），信令重新注册、设备恢复在线；
3. 次日 `07:56 / 07:56:42 / 08:19` 主控三次连入，Java 侧全部 `startCapture fail, mediaProjection is null`，Rust 侧 `video_service wait for start` 空转，分别 40s Peer close / 38s Timeout / 13s Peer close；
4. `08:46` 用户物理亮屏并手动打开 App，无障碍服务三次自动点击「立即开始」，录屏才恢复；
5. `09:05` 主控再连，采集成功有帧（锁屏静态画面 13 帧），3.4s 后主控主动挂断。

## 2. 设备与版本

| 项 | 值 |
|---|---|
| 机型 | 红米 Redmi K30S（M2007J3SC / apollo），MIUI |
| 系统 | **Android 10（SDK 29）** |
| 故障包 | commit `4321657`（2026-11-25 构建，已含无人值守特性 6c4e01107） |
| 当前 HEAD | `4684f6f01`，之后 15 个提交（ADB 链/僵尸作废/HyperOS 选择器）经逐条核对**均不能覆盖本故障**，本文行号对当前 HEAD 有效 |

## 3. 根因分析

### 3.1 关键认知：「能连上」和「能出画面」是两层解耦的能力

- **信令层（在线/可连）**：MainService 拉起 → FFI 初始化 → rendezvous mediator 向 hbbs 注册，全程不碰 MediaProjection。看门狗保证的是这一层。
- **媒体层（出画面）**：`startCapture()` 需要一个有效的 MediaProjection 会话。进程死亡后授权 token 无法跨进程存活，这一层无人兜底。

### 3.2 三条录屏恢复腿在该设备上全部结构性失效

无人值守恢复架构共三条腿：

1. **进程内内存 token 复用**（`MainService.inMemoryProjectionIntent` → `tryRestoreMediaProjection()`）：只在进程内有效，MIUI 杀进程即丢失。
2. **落盘 token 缓存**（`MediaProjectionTokenStore`）：小米系 ROM 的授权结果 Intent 含 Binder 无法 marshall，save 时永久置 `KEY_UNSUPPORTED`，之后 save/load 全部静默返回。源码注释已点名「小米9/部分 ROM 实锤」。表象是每次恢复只打一条 `缓存授权已失效`，没有任何 MPTokenStore 错误日志。
3. **ADB shell 重授权**（`AdbAuthManager`）：无线调试是 **Android 11（API 30）才引入的系统特性**，`AdbAuthManager.isSupported()` 门控为 `Build.VERSION.SDK_INT >= R`。Android 10 没有该系统入口，`paired=false` 是结构性不可用，不是配置问题，无法通过配对操作改变。

### 3.3 实现缺口：看门狗路径刻意不恢复录屏

`MainService.onStartCommand()` 的 `ACT_WATCHDOG_RESTART` 分支当前只建前台通知、不碰录屏，原始注释写的是「锁屏冷进程弹框会叠出多个确认页导致崩溃」。

该注释是防护体系建成前的结论。当前代码已经具备完整的开机自动授权链（见第 4 节），且六层防护全部在位，把同一套武装复用到看门狗路径即可闭环。本次改造就是补上这一环。

### 3.4 为什么开机路径能成功、看门狗路径不能

两条路径的运行处境本质相同：冷进程、持有前台服务通知、由系统组件（广播/Job）赋予启动身份。区别仅在于：

- 开机路径（`BootReceiver` → `ACT_INIT_MEDIA_PROJECTION_AND_SERVICE` + `EXT_INIT_FROM_BOOT=true`）会调 `armBootAutoPromptIfUnsecured()` 武装 150s 自动授权窗口；
- 看门狗路径（`WatchdogScheduler.ensureServiceRunning()` → `ACT_WATCHDOG_RESTART`）不武装，于是 `promptProjectionRecovery()` 的前台/解锁门控恒不满足，永远只发通知。

## 4. 现有代码地图（改之前必读）

| 文件 | 关键点 |
|---|---|
| `flutter/android/app/src/main/kotlin/com/starcaretech/a/MainService.kt` | `onStartCommand()` 各 action 分支；`ACT_WATCHDOG_RESTART` 分支（grep 符号名，约 1507 行）；`armBootAutoPromptIfUnsecured()`（约 2082 行，**当前返回 Unit**）；`disarmBootAutoPrompt()`（约 2102 行）；`bootAutoPromptRetryRunnable`（约 710 行，45s/90s 补弹）；`promptProjectionRecovery()`（约 1980 行，含 `bootBypass` 门控约 2034 行）；`tryRestoreMediaProjection()`（约 1705 行，内存 token → 落盘兜底）；`requestMediaProjectionWithNotice()`（约 2183 行，= `promptProjectionRecovery(fused=false)`）；companion 静态 `isDeviceSecureLocked(ctx)`（约 581 行） |
| `flutter/android/app/src/main/kotlin/com/starcaretech/a/WatchdogScheduler.kt` | `ensureServiceRunning()`（约 95 行）：先查 `isServiceWanted()`（SharedPreferences 持久标志，仅用户主动关服才清），再以 `ACT_WATCHDOG_RESTART` 拉起；`setServiceWanted(false)` 会连带 `cancelJob()` 注销看门狗；`MIN_START_INTERVAL_MS=30000` 节流；job 周期 15min（`PERIOD_MS`），`setPersisted(true)` |
| `flutter/android/app/src/main/kotlin/com/starcaretech/a/WatchdogJobService.kt` | Job 回调，调 `WatchdogScheduler.onPeriodicAnchor(..., "job")`；服务存活只补心跳，不存活才走 `ensureServiceRunning` |
| `flutter/android/app/src/main/kotlin/com/starcaretech/a/InputService.kt` | 另有两个 `ensureServiceRunning` 调用点（约 1370/1379 行，来源 `accessibility` / `accessibility_connected`），同样投递 `ACT_WATCHDOG_RESTART`，本方案自动覆盖，无需改 InputService |
| `flutter/android/app/src/main/kotlin/com/starcaretech/a/PermissionRequestTransparentActivity.kt` | 透明授权页：`onCreate` 全局 CAS 闸门 `beginProjectionRequest()`（抢不到直接 finish）；`setShowWhenLocked/setTurnScreenOn`；**无密码锁屏的 `requestDismissKeyguard` 解散分支已对所有入口开放**（不再依赖 bootAutoConsent）；`EXT_BOOT_AUTO_CONSENT=true` 仅控制 30s 无结果自毁（`BOOT_CONSENT_AUTO_FINISH_MS=30000`）；Manifest 中 `singleTask` + `taskAffinity=""` + `excludeFromRecents` |
| `flutter/android/app/src/main/kotlin/com/starcaretech/a/common.kt` | action/extra 常量：`ACT_WATCHDOG_RESTART`、`ACT_INIT_MEDIA_PROJECTION_AND_SERVICE`、`EXT_INIT_FROM_BOOT`、`EXT_BOOT_AUTO_CONSENT`、`EXT_RECOVERY_ENTRY` |
| `flutter/android/app/src/main/kotlin/com/starcaretech/a/BootReceiver.kt` | 开机路径：校验 `KEY_SERVICE_WANTED`/权限 → `scheduleJob` → 带 `EXT_INIT_FROM_BOOT=true` 启动服务 |
| 诊断埋点 | 统一 `com.starcaretech.a.adb.AdbAuthManager.trace(context, msg)` 与 `MainService.captureDiag(msg)`，写入环形缓冲，随手动诊断包上传为 `remote_diag_*.log` |

关键常量（grep 常量名取当前值）：

| 常量 | 当前值 | 含义 |
|---|---|---|
| `BOOT_AUTO_PROMPT_WINDOW_MS` | 150000 | 自动授权武装窗口 |
| `BOOT_AUTO_PROMPT_RETRY1_MS / RETRY2_MS` | 45000 / 90000 | 窗口内补弹间隔 |
| `BOOT_CONSENT_AUTO_FINISH_MS`（透明页） | 30000 | 自动流程透明页无结果自毁 |
| `PROJECTION_FUSE_MAX_FAILURES / WINDOW_MS` | 2 / 60000 | 短命失效熔断 |
| `PROJECTION_STABLE_LIFETIME_MS` | 20000 | 短于该寿命的会话计入熔断 |

## 5. 改造任务（按顺序做，每完成一个自查后再进下一个）

### 任务 1：`armBootAutoPromptIfUnsecured()` 改返回 Boolean 并支持多来源、防重复武装

**文件**：`MainService.kt`

现状：无参、返回 Unit，开机路径独占；内部先判 `isDeviceSecureLocked()`，有密码直接 return。

改为（保留原函数名与全部现有常量/Handler 机制，开机调用点同步加参数）：

```kotlin
/**
 * 武装锁屏自动授权窗口。开机广播与看门狗冷启动两条路径共用。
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
    bootAutoPromptDeadlineElapsed =
        SystemClock.elapsedRealtime() + BOOT_AUTO_PROMPT_WINDOW_MS
    bootAutoPromptHandler.removeCallbacks(bootAutoPromptRetryRunnable)
    bootAutoPromptHandler.postDelayed(bootAutoPromptRetryRunnable, BOOT_AUTO_PROMPT_RETRY1_MS)
    bootAutoPromptHandler.postDelayed(bootAutoPromptRetryRunnable, BOOT_AUTO_PROMPT_RETRY2_MS)
    Log.i(
        logTag,
        "$source 恢复：设备无安全锁屏，已武装锁屏自动授权窗口 ${BOOT_AUTO_PROMPT_WINDOW_MS}ms"
    )
    return true
}
```

同步修改开机调用点（`ACT_INIT_MEDIA_PROJECTION_AND_SERVICE` 分支内 `if (EXT_INIT_FROM_BOOT)` 处）：

```kotlin
armBootAutoPromptIfUnsecured("boot")
```

要求：
- 不要新建第二个武装函数，不要新增第二套 Handler/窗口字段。
- `bootAutoPromptRetryRunnable` 内部已有完整拦截（`serviceDestroyed / !armed / 窗口过期 / _isReady / mediaProjection != null / projectionRequestInFlight / isProjectionFused()`），**不要改它**。
- `disarmBootAutoPrompt()` 现有四个调用时机（内存恢复成功/缓存恢复成功/窗口过期/服务销毁）保持不变。

### 任务 2（核心）：`ACT_WATCHDOG_RESTART` 分支接入「静默恢复 → 武装首弹」

**文件**：`MainService.kt`，替换当前 `ACT_WATCHDOG_RESTART -> { ... }` 整个分支。

```kotlin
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
```

说明与硬性要求：
- `requestMediaProjectionWithNotice()` 当前返回 Unit（`private fun requestMediaProjectionWithNotice() = promptProjectionRecovery(fused = false)`）。若要拿到结局字符串做埋点，**把它改成显式函数并返回 `promptProjectionRecovery(fused = false)` 的 String 结果**；不想改签名就删掉 `outcome` 那行，仅保留武装埋点。二选一，优先改返回值（便于真机验证）。
- `promptProjectionRecovery()` 内 `bootBypass` 判定（约 2034 行）依赖 `bootAutoPromptArmed` + 窗口未过期 + `!isDeviceSecureLocked()`，武装后首弹与两次补弹都会自动带上 `EXT_BOOT_AUTO_CONSENT=true`（约 2056 行 `putExtra`），**无需在本分支手动构造透明页 Intent**。
- 本分支可能在同一进程实例内重入（Job 与无障碍两个触发源），任务 1 的幂等守卫 + `ensureServiceRunning` 的 30s 节流 + 透明页在途闸门三重保证只弹一轮，禁止自行再加锁。
- 不要在本分支直接 `startActivity`，一切弹窗必须经过 `promptProjectionRecovery()`。

### 任务 3（可选但建议）：补充诊断埋点，区分看门狗武装与开机武装

**文件**：`MainService.kt`、`common.kt`、`PermissionRequestTransparentActivity.kt`

现状 `EXT_RECOVERY_ENTRY` 只有 ADB shell 路径显式赋值，其余入口在透明页显示为 `unknown`，真机验证时无法从日志区分「开机武装弹的框」和「看门狗武装弹的框」。

最小做法：
1. `MainService` 新增一个 `@Volatile private var bootAutoPromptSource = "boot"` 字段，`armBootAutoPromptIfUnsecured(source)` 武装时写入，`disarmBootAutoPrompt()` 时复位为 `"boot"`。
2. `promptProjectionRecovery()` 构造透明页 Intent 处（约 1994 行），在现有 `putExtra(EXT_BOOT_AUTO_CONSENT, bootBypass)` 附近追加：

```kotlin
if (bootBypass) {
    intent.putExtra(EXT_RECOVERY_ENTRY, "${bootAutoPromptSource}_auto")
}
```

3. 透明页 `traceEntrySnapshot()` 已会打印 `entry=`，无需改透明页逻辑。
4. 期望日志新增值：`entry=boot_auto`（开机）/ `entry=watchdog_auto`（看门狗）。

若评审认为改动面需要再收缩，可跳过本任务，仅靠任务 1/2 的 `captureDiag` 文本也能判定。

## 6. 为什么不会复发「弹窗风暴/native 崩溃」

当年注释担忧的冷进程叠框问题，当前代码已有六层防护，开机路径正在生产使用，本方案全部复用、不新增旁路：

| 防护 | 位置 | 作用 |
|---|---|---|
| 安全锁屏门控 | `armBootAutoPromptIfUnsecured()` 内 `isDeviceSecureLocked()` | 有 PIN/图案/密码设备**一律不武装，行为与旧版完全一致** |
| 全局 CAS 闸门 + singleTask | 透明页 `onCreate` → `beginProjectionRequest()` | 同时只存在一个授权页，抢闸门者直接 finish |
| 3s 去抖 + 在途拦截 | `promptProjectionRecovery()` 内 `lastAutoPromptMs` / `projectionRequestInFlight` | 多触发源并发只弹一次 |
| 短命失效熔断 | `isProjectionFused()`（60s 窗口 >2 次） | 授权后秒死即停弹，只留通知 |
| 透明页 30s 自毁 | `EXT_BOOT_AUTO_CONSENT` → `BOOT_CONSENT_AUTO_FINISH_MS` | 不卡死闸门，服务侧 45s/90s 补弹 |
| startActivity 异常兜底 | `promptProjectionRecovery()` try-catch | 被 ROM 拦截回退 FSI 全屏通知，不崩溃 |

频率边界：`ACT_WATCHDOG_RESTART` 只在**服务已死**被拉起时到达（服务存活的 job 周期只补心跳，不进该分支），因此每次进程被杀重建最多产生一轮武装（首弹 + 2 次补弹，150s 内结束），不会每 15 分钟闹一次。

## 7. 不许动的部分（硬约束）

1. **有密码锁屏设备的任何现有行为保持不变**：不武装、不弹框、不调 requestDismissKeyguard，仍只走通知引导。
2. 用户主动划任务的语义不变：`onTaskRemoved` 双判据 → 真划仍走 `destroy()` → `setServiceWanted(false)` 连带 `cancelJob()`，看门狗被注销、不会复活。本方案只作用于「系统杀进程后看门狗重建」场景。
3. `InputService` 点击闸门（TTL 20s / maxClicks 6 / 词库）、帧停滞看门狗、熔断器参数、`bootAutoPromptRetryRunnable` 拦截条件一律不改。
4. 不动 ADB 配对/ shell 恢复链（Android 10 结构性不可用，但 Android 11+ 机型仍依赖它）、不动 `WatchdogScheduler` 的调度参数与 wanted 语义、不动 `ACT_KEEPALIVE_TICK`（alarm）路径。
5. 不准用反射/隐藏 API/ROOT；解散锁屏只允许透明页现有的官方 `requestDismissKeyguard` 路径。
6. Rust 侧、Flutter 侧、Manifest、`WakeScreenActivity` 不改动。
7. 提交前通读 git diff，并 grep 新增顶层符号查重（本仓库有并行会话混入重复函数导致 CI 失败的先例）；不本地编译，编译走 GitHub CI；不自行部署。

## 8. 验证方案（CI 出包后真机验证）

验证机：红米 K30S Android 10（主修复机，无密码滑动锁屏）+ 任意一台 Android 11+ 机型做回归。埋点到位后用手动诊断上传取日志对账。

### 用例 A：系统杀进程后看门狗重建，全自动恢复（主路径）

模拟 ROM 杀进程（`adb shell am kill <pkg>` 或 `adb shell kill <pid>`；**不要用 `am force-stop`**，force-stop 会使应用进入 stopped 状态、persisted job 暂停，不代表 LMK/MIUI 自然回收）。

期望日志顺序：
1. `Watchdog 拉起 MainService（来源=job）`（或 accessibility）
2. `watchdog restart：信令已恢复，尝试录屏自动恢复`
3. `watchdog 恢复：设备无安全锁屏，已武装锁屏自动授权窗口 150000ms`
4. `watchdog restart：静默恢复失败，自动授权武装=true`
5. `watchdog restart：自动授权首弹结局=auto_prompt_started`（被拦截时为 `auto_prompt_blocked:*`，转用例 E 排错）
6. 透明页 `入口快照 entry=watchdog_auto gate=acquired`（做了任务 3 才有该 entry 值）
7. 无密码锁屏 `requestDismissKeyguard` 解散 → `launchCaptureIntent 发起系统确认框`
8. 无障碍闸门命中「立即开始」→ `录屏确认框结果: resultCode=-1`
9. `录屏 ACT_INIT：授权就绪` → 主控连入出画面，全程无人工操作。

### 用例 B：有密码锁屏回归

设置 PIN/图案/密码后重复用例 A。期望：出现 `watchdog 恢复：设备有安全锁屏…不自动弹授权页`，`武装=false`；无透明页创建、无 requestDismissKeyguard 痕迹；行为与改造前完全一致（等主控连接或用户点通知）。

### 用例 C：落盘 token 可用机型的静默恢复

在一台 `MediaProjectionTokenStore` 可正常 marshall 的机型（或同机开机周期内 token 未废时）重复用例 A。期望：`watchdog restart：静默恢复成功，无需弹窗`，不武装、不亮屏、不弹框。

### 用例 D：开机自动授权回归

重启手机，验证原开机路径：日志为 `boot 恢复：…已武装…`、`entry=boot_auto`，150s 窗口、45s/90s 补弹、30s 透明页自毁均正常；证明任务 1 的签名改造没有破坏原调用点。

### 用例 E：MIUI 后台弹窗拦截（重点风险项）

若用例 A 首弹结局为 `auto_prompt_blocked:*` 或透明页连 `onCreate` 都没有：
1. 查 FSI 通知是否发出（`postProjectionRecoveryNotification` 埋点），锁屏上是否自动展开；
2. 引导用户到 MIUI「权限管理 → 后台弹出界面/锁屏显示」放开本应用；
3. 放开后重测。该机型 Android 10 无需 Android 14 的 `USE_FULL_SCREEN_INTENT` 运行时授权，但 MIUI 自有管控层必须实测确认。

### 用例 F：防风暴与语义不变

1. 连续 kill 进程 3 次（间隔 >30s）：每次重建至多一轮武装，日志中透明页 `gate_busy_finish` 正常拦截重入，无叠框、无 native 崩溃；
2. 最近任务手动划掉 App：出现 `onTaskRemoved confirmed` → `service wanted=false` → job 注销，后续无任何自动拉起（用 `adb shell dumpsys jobscheduler <pkg>` 确认任务已取消）；
3. 主控在武装窗口内连入：连接触发的 `startCapture` 失败引导与武装补弹相遇时，由在途闸门去重，不出现两个确认框。

## 9. 排错备忘

- **首弹没反应且无透明页日志**：MIUI 拦了后台 Activity 启动（BAL）。Android 10 上 FGS + 前台通知本应允许，MIUI 另有「后台弹出界面」权限；按用例 E 处理。不要试图绕过，FSI 通知是设计内降级。
- **透明页创建但确认框没弹**：查 `requestDismissKeyguard` 回调（onDismissSucceeded/Error/Cancelled）与 `STAGE_POST` 类焦点日志；无密码设备该分支已对所有入口开放，若没进说明 `isDeviceSecureLocked()` 误判为 true，查 KeyguardManager 状态。
- **弹了但无障碍没点**：查闸门结束行的控件树真实文案（MIUI Android10 实测为「立即开始」，已在词库内）；文案漂移时照 `InputService.positiveTexts` 精确补词，不要加静态标签。
- **武装了但 150s 内没成功**：窗口到期自动 `disarmBootAutoPrompt`，之后永久回退通知引导直到下次进程重建/开机，属设计内行为；在日志中确认解除原因文本。
- **新进程熔断器为何不拦首弹**：`shortLivedProjectionFailures` 是内存计数，进程死亡即归零，新进程首次授权不熔断是预期行为；同一进程内授权后秒死仍会正常熔断。
- **不要因为一次真机失败回退整个分支**，按用例 A 的 9 个关键字定位断在哪一环，只改断环。

## 10. 关键日志证据摘录（原始包不在手边时用）

```
# 进程被系统杀死后看门狗重建（信令层复活）
2026-12-09 23:23:19  FFI 重新初始化（新进程 pid=24159）
STAGE Watchdog 拉起 MainService（来源=job）

# 媒体层无人兜底，三次连接全部空转
07:56:00 Connection opened from 49.90.97.142
07:56:00 video_service: wait for start, 0
（wait for start 持续到 07:56:40）
07:56:40 Connection closed: Peer close

# 恢复链三条腿全断的直接证据
缓存授权已失效，刷新录屏恢复通知等待确认（前台时自动弹一次）
非可交互前台（亮屏=true 解锁=false 前台=false），仅通知引导，不自动弹录屏框
（AdbAuth 快照）paired=false   ← Android 10 无无线调试入口，结构性不可用

# 人工开 App 后成功路径（本方案要在冷进程自动复现的后半段）
08:46:18 录屏自动点击：闸门已武装
08:46:18 扫描命中按钮"立即开始"，执行点击
08:46:18 录屏确认框结果: resultCode=-1
08:46:18 录屏 ACT_INIT：授权就绪 checkMediaPermission 完成

# 反证：锁屏本身不收回授权，杀手是进程死亡
09:06~09:12 多次 locked=true/false 翻转，hasProjection 持续 true，全程无 onStop
```

附：当前 `ACT_WATCHDOG_RESTART` 分支原文（改造前）：

```kotlin
ACT_WATCHDOG_RESTART -> {
    // 进程外看门狗（JobScheduler/无障碍 onServiceConnected）拉起：
    // onCreate 已完成信令初始化、前台通知与保活锁，服务活着即达成目的。
    // 锁屏被杀恢复场景绝不在此主动弹录屏框——多触发源叠加会形成弹窗风暴；
    // 录屏恢复只走两条路：主控连接触发 startCapture 引导，或用户点恢复通知。
    Log.i(logTag, "watchdog restart：信令已恢复，录屏等待连接或用户确认")
    runCatching { createForegroundNotification() }
}
```
