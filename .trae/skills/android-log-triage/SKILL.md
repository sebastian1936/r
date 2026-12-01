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

先读 `collect_info.txt` 确认设备型号和 Android 版本——vivo/OPPO/小米等国产 ROM 在 MediaProjection 上行为差异极大。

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
| `destroy\(\) called` | MainService.destroy() 调用（新增调用栈埋点） |
| `MAIN-THREAD-ANCHOR` | 主线程卡死诊断 |

**关键时间差指标**：

- `onCaptureStarted → 首帧到达`：正常 1-2s；>10s 是恢复慢或僵尸
- `projection onStop lived=`：系统收回前会话存活时长；<30s 属短命失效
- `onStop → promptProjectionRecovery → adb recover am start`：shell 链总耗时（通常 2-5s）
- `restore 成功 → adb recover 竞争窗口跳过`：竞争窗口是否生效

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

**关键验证点**：`stopService from jvm` 次数——应为 1 次，出现 2 次说明 onTaskRemoved + destroy 双重调用。

## 4. Kotlin 源码关键函数

路径：`flutter/android/app/src/main/kotlin/com/starcaretech/a/MainService.kt`

| 函数 | 行号（约） | 职责 |
|------|-----------|------|
| `onTaskRemoved()` | 1478 | 最近任务划掉 → destroy（已去冗余 stopService） |
| `destroy()` | 2486 | 服务销毁 → FFI.stopService() |
| `tryRestoreMediaProjection()` | 1561 | 静默恢复：内存 token → 落盘缓存 |
| `applyProjection()` | ~1620 | getMediaProjection → 建立会话 |
| `startCapture()` | ~1850 | beginAwaitingFrames → 帧看门狗启动 |
| `onProjectionInvalid()` | 1718 | 系统收回回调 → stopCapture + promptRecovery |
| `promptProjectionRecovery()` | ~1900 | 恢复引导：前台弹框 / 后台通知 / ADB shell |
| `tryAdbShellAutoRecovery()` | 2002 | ADB shell 无人值守自动恢复（含竞争窗口门控） |
| `hasUsableProjection()` | 1963 | 健康会话判定（含 startCapture 零帧僵尸检测） |
| 看门狗自愈链 | ~980 | 帧停滞 → 软重建 #1 → 软重建 #2 → 作废 token |

路径：`flutter/android/app/src/main/kotlin/com/starcaretech/a/PermissionRequestTransparentActivity.kt`

- `onCreate` → `active_projection_finish` 分支：`hasActiveProjection()` 挡掉已有的 MediaProjection——但 `hasActiveProjection` 内部已调 `hasUsableProjection`，宽限外零帧的会话不再挡

## 5. 根因链条分析框架

常见多环连锁故障模式：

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
    ↓
[致命故障] onTaskRemoved + destroy 双重 FFI.stopService
    → 4ms 内两次 stopService → Rust 信令引擎挂死 → App 18 小时无响应
```

## 6. 修复 + 埋点建议清单

每次排查必须回答的 5 个问题：

1. **谁杀了 App？** 查 `destroy() called from_stack=` 调用栈，确认是 onTaskRemoved / onDestroy / 还是其他路径
2. **restore 后是不是僵尸？** 查 `startCapture` 后有没有首帧（`capture: frames=1`）
3. **竞争窗口有没有生效？** 查 `adb recover: 竞争窗口跳过` 关键词
4. **vivo ROM 硬上限？** 查 `mp restore:.*totalRestore=N` 计数——N>=3 后是否必僵尸
5. **看门狗有没有救回来？** 查 `soft rebuild` 和 `STALL_REBUILD` 日志

## 7. 国产 ROM 已知特性

| ROM | MediaProjection 行为 |
|-----|---------------------|
| vivo Android 16 | 锁屏 0.4s 内 onStop 收回；内存 token 恢复 2 次后硬上限（gen=3 必僵尸）；透明页 requestDismissKeyguard 被拒绝 |
| OPPO ColorOS | mDNS `_adb-tls-connect` 不广播 |
| 小米 MIUI | 锁屏后短时间收回 |
| 通用 | PermissionRequestTransparentActivity 独立 task（taskAffinity=""），finish 可能触发 ROM task 清理 side effect |
