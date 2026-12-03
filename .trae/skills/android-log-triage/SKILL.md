---
name: android-log-triage
description: 排查 RustDesk 安卓端权限失效 录屏卡死 恢复链中断等问题. Use when user provides a manual_logs zip and asks to debug projection 录屏权限 adb 恢复 或 RustDesk 安卓端被控失效. Do not use for general Android app debugging or non-projection issues.
---

# RustDesk 安卓端日志排查

## 1. 文件结构识别

解压用户提供的 zip，识别以下关键文件：

```
android/remote_diag_*.log     ← 安卓端 MainService.kt 的 captureDiag() 日志（主分析对象）
core/01_rs_rCURRENT.log       ← Rust 端当前日志（交叉验证 startService/stopService/连接断开）
core/02_rs_r*.log             ← 历史 Rust 日志
misc/endpoint_diag.log        ← 端点诊断信息
collect_info.txt              ← 设备信息（model, android version, build）
```

先读 `collect_info.txt` 确认设备型号和 Android 版本——vivo/OPPO/小米等国产 ROM 在 MediaProjection 上行为差异极大。同时记下 `git_commit`：不同提交的代码行为差异极大（如双 stopService、onTaskRemoved 判据是否存在），定位时必须对照该版本的源码而非当前工作区。

remote_diag 文件内含两种格式，都要看：
- **LOGCAT 段**：带 `12-03 20:52:17.835 pid tid D LOG_SERVICE:` 前缀的全量 logcat，事件按时间排列；
- **DIAG 快照段**：`===== 时间 pid= up= =====` 之间是 captureDiag/AdbAuthManager.trace 的环形缓冲，会被反复 dump——取**最后一个快照**获得采集时刻最完整的缓冲；早期已滚出缓冲的事件只能靠 LOGCAT 段。

判断是否复发：grep 全部 `core/0*_rs_r*.log`，同一异常模式（如双 stopService）在多个日期日志重复出现即属复发故障而非偶发。

## 2. 时间线重建（remote_diag）

按以下关键词 grep，建立完整事件时间线：

| 关键词 | 含义 |
|--------|------|
| `pair.*ok` / `pair start` | ADB 配对成功 |
| `mp restore:` | 静默恢复 MediaProjection 尝试（内存/落盘） |
| `mp restore OK` / `mp restore:.*成功` | 静默恢复成功 |
| `mp applyProjection gen=` | applyProjection 成功（授权建立） |
| `mp launch.*silentReject` | 系统静默拒绝（dialogEverSeen=false） |
| `mp TRY_RESTORE` | 外部触发的恢复尝试 |
| `startCapture` | 开始录屏采集 |
| `capture: frames=` | 帧到达事件 |
| `MediaProjection.*onStop` / `projection invalid` | 系统收回 MediaProjection |
| `soft rebuild` / `STALL_REBUILD` | 看门狗软重建 |
| `hasUsableProjection: 僵尸判定` | 主动僵尸判定（新增埋点） |
| `adb recover:` | ADB shell 自动恢复链各阶段 |
| `destroy\(\) called` | MainService.destroy() 调用（含调用栈埋点） |
| `destroy\(\) skipped` | 幂等守卫拦截的重复 destroy（serviceDestroyed 已置位） |
| `onTaskRemoved 判据快照` | 副作用判定现场：appTasks/bases、mainTaskAlive、locked、fg、sinceTransparent、gateInFlight |
| `onTaskRemoved ignored` / `onTaskRemoved confirmed` | 判定结论：ROM 副作用忽略 / 真用户划任务执行 destroy |
| `录屏透明页：onCreate referrer=` | 透明页拉起来源审计：`com.android.shell`=ADB 链，`com.starcaretech.a`=App 自身 FSI/通知 |
| `MAIN-THREAD-ANCHOR` | 主线程卡死诊断 |

**关键时间差指标**：

- `onCaptureStarted → 首帧到达`：正常 1-2s；>10s 是恢复慢或僵尸
- `projection onStop lived=`：系统收回前会话存活时长；<30s 属短命失效
- `onStop → promptProjectionRecovery → adb recover am start`：shell 链总耗时（通常 2-5s）
- `restore 成功 → adb recover 竞争窗口跳过`：竞争窗口是否生效
- `透明页 onCreate → onTaskRemoved`：百毫秒级 = ROM 清理独立 task 的副作用（实测 vivo 128ms）；用户真划任务不会有透明页紧邻前置事件
- 两次 `stopService from jvm` 间隔：<10ms = 同一路径双重调用致命故障

## 3. Rust 端交叉验证

查 `core/*.log`：

| 关键词 | 含义 |
|--------|------|
| `startService from jvm` | MainService.onCreate |
| `stopService from jvm` | FFI.stopService() 调用次数——连续两次（<10ms 间隔）= 致命故障 |
| `server restart` | stopService 触发的 mediator 重启 |
| `Connection closed: stop service` | 被控连接断开原因 |
| `Enter video service` / `stop video service` | 视频服务启停 |
| `initial quality` | 视频质量协商（startCapture 同步点） |

**关键验证点**：`stopService from jvm` 次数——正常停服全程只应 1 次。出现 2 次且间隔 <10ms 的版本含义：
- 旧包（≤ commit aab284e）：`onTaskRemoved` 内显式调一次 + `destroy()` 内再调一次，属已知致命故障，后续 `Connection closed: stop service` + 永久离线即此链；
- 含 onTaskRemoved 判据 + destroy 幂等守卫的新包：理论上不可能再现。若再现，说明有未纳入守卫的新调用入口，需结合 `destroy() called from_stack=` 调用栈定位。
- 对照安卓端：Rust 出现 stopService 的时刻，remote_diag 里应能找到 `onTaskRemoved confirmed`（真停服）或 `destroy() called`；若只找到 `onTaskRemoved ignored` 却仍有 stopService，即为判据漏判的新场景。

## 4. Kotlin 源码关键函数

路径：`flutter/android/app/src/main/kotlin/com/starcaretech/a/MainService.kt`

| 函数 | 行号（约） | 职责 |
|------|-----------|------|
| `onTaskRemoved()` | 1507 | 先过副作用判据，确认真用户划任务才 destroy；副作用只记日志 |
| `classifyTaskRemovedSideEffect()` | 1537 | 判据1 getAppTasks 主 task 存活；判据2 锁屏中+透明页 45s 内活动；输出判据快照埋点 |
| `destroy()` | 2586 | 入口 `serviceDestroyed` 幂等守卫（重复调用直接早退）→ FFI.stopService() 全程一次 |
| `tryRestoreMediaProjection()` | 1561 | 静默恢复：内存 token → 落盘缓存 |
| `applyProjection()` | ~1620 | getMediaProjection → 建立会话 |
| `startCapture()` | ~1850 | beginAwaitingFrames → 帧看门狗启动 |
| `onProjectionInvalid()` | 1718 | 系统收回回调 → stopCapture + promptRecovery |
| `promptProjectionRecovery()` | ~1900 | 恢复引导：前台弹框 / 后台通知 / ADB shell |
| `tryAdbShellAutoRecovery()` | 2002 | ADB shell 无人值守自动恢复（含竞争窗口门控） |
| `hasUsableProjection()` | 1963 | 健康会话判定（含 startCapture 零帧僵尸检测） |
| companion `noteTransparentActivityCreate()` | ~528 | 透明页 onCreate 打点 `lastTransparentActivityElapsedMs`，供判据2 使用 |
| 看门狗自愈链 | ~980 | 帧停滞 → 软重建 #1 → 软重建 #2 → 作废 token |

路径：`flutter/android/app/src/main/kotlin/com/starcaretech/a/PermissionRequestTransparentActivity.kt`

- `onCreate` 最早处调 `MainService.noteTransparentActivityCreate()`——必须在 `hasActiveProjection` 提前 finish 之前，秒退路径才采得到打点
- `onCreate` → `active_projection_finish` 分支：`hasActiveProjection()` 挡掉已有的 MediaProjection——但 `hasActiveProjection` 内部已调 `hasUsableProjection`，宽限外零帧的会话不再挡
- Manifest 中该页 `taskAffinity=""` + `excludeFromRecents` + `singleTask`：独立 task 是 onTaskRemoved 副作用的结构根因，改任务亲和性前必须重读其注释

## 5. 根因链条分析框架

常见多环连锁故障模式：

### 模式 A：锁屏恢复链 / 僵尸 / 看门狗

```
[ROM 限制] 系统锁屏即收回 MediaProjection
    ↓
[恢复链] 亮屏广播 → tryRestoreMediaProjection → gen=N 恢复成功
    ↓
[僵尸判定] getMediaProjection 返回非 null 对象但不供帧（ROM 硬上限）
    ↓
[看门狗] 26s 自愈链（宽限 8s + 阈值 6s + 软重建 × 2 + 作废）
    ↓
[竞争窗口] onProjectionInvalid 提交 ADB shell（~3s 跑完），但 restore 先完成
    → shell 链被 PermissionRequestTransparentActivity 的 active_projection 挡掉
    （但现在 hasUsableProjection 僵尸判定已修复此漏洞）
```

### 模式 B：FSI 独立 task 清理 → onTaskRemoved 误杀（vivo Android16 实测，2026-12-03）

```
[锁屏] MediaProjection onStop，后台分支贴 FSI 全屏通知（ADB shell 被 30s 节流跳过）
    ↓
[FSI 自动展开] 锁屏中系统自动展开全屏 PendingIntent → 透明页以独立 task 启动
    （referrer=com.starcaretech.a，证明是 App 自身通知而非 shell 链）
    ↓
[内存恢复成功] 亮屏广播 → 内存 token restore OK → 透明页因 hasActiveProjection 百毫秒级 finish
    ↓
[ROM task 清理] 系统解散锁屏时清掉透明页独立 task，连带向 MainService 投 onTaskRemoved
    （全程 keyguardLocked=true，用户没碰最近任务；实测透明页 onCreate→onTaskRemoved 仅 128ms）
    ↓
[旧包误判] onTaskRemoved 无条件 destroy → 显式 FFI.stopService + destroy 内再一次
    → 3.6ms 双 stopService、双 server restart → Connection closed: stop service
    → wanted=false 看门狗不再拉起 → 永久离线，等用户手动开 App
```

模式 B 的修复（已落地，判据日志存在即含修复）：
1. `classifyTaskRemovedSideEffect()` 双判据过滤副作用（主 task 存活 / 锁屏+透明页 45s 窗口），命中只打 `onTaskRemoved ignored` 不 destroy；
2. `destroy()` 入口幂等守卫，重复进入打 `destroy() skipped`，FFI.stopService 保证全程一次。
验证新包时若仍掉线，先查 `onTaskRemoved 判据快照` 的实际字段——大概率是新 ROM 行为使两条判据都未命中，按快照字段调窗口/加判据，而不是回退保护逻辑。

## 6. 修复 + 埋点建议清单

每次排查必须回答的 6 个问题：

1. **谁杀了 App？** 查 `destroy() called from_stack=` 调用栈，确认是 onTaskRemoved / MainActivity stop_service / onDestroy / 其他路径；若有 `onTaskRemoved 判据快照`，逐条核对 mainTaskAlive、locked、sinceTransparent，确认判据结论是否正确——误判方向有两种：副作用被当用户操作（漏判，会掉线）、用户真划任务被忽略（错判，停不了服）
2. **restore 后是不是僵尸？** 查 `startCapture` 后有没有首帧（`capture: frames=1`）
3. **竞争窗口有没有生效？** 查 `adb recover: 竞争窗口跳过` 关键词
4. **vivo ROM 硬上限？** 查 `mp restore:.*totalRestore=N` 计数——N>=3 后是否必僵尸
5. **看门狗有没有救回来？** 查 `soft rebuild` 和 `STALL_REBUILD` 日志
6. **FSI/透明页是不是帮倒忙？** 查透明页 referrer 与生命周期时长：referrer 是本包且百毫秒级 onDestroy，随后紧跟 onTaskRemoved，即模式 B；同时确认 ADB 节流（30s）是否造成 shell 链空档

## 7. 国产 ROM 已知特性

| ROM | MediaProjection 行为 |
|-----|---------------------|
| vivo Android 16 | 锁屏 0.4s 内 onStop 收回；内存 token 恢复 2 次后硬上限（gen=3 必僵尸）；透明页 requestDismissKeyguard 被拒绝；FSI 锁屏上自动展开的透明页独立 task 百毫秒级被清，连带误投 onTaskRemoved（已被双判据兜住，PA2573 实测） |
| OPPO ColorOS | mDNS `_adb-tls-connect` 不广播 |
| 小米 MIUI | 锁屏后短时间收回 |
| 通用 | PermissionRequestTransparentActivity 独立 task（taskAffinity=""），finish 可能触发 ROM task 清理 side effect；排查任何"服务莫名销毁"都先核对 onTaskRemoved 判据快照，再考虑其他销毁路径 |
