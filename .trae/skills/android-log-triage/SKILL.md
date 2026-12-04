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
| `hasUsableProjection: 僵尸判定` | 主动僵尸判定（含 `aggressive=true/false` 标识门控口径） |
| `mp zombie 实锤于 onStop` | 系统收回路径实锤内存恢复僵尸（同 token 第 2 次恢复仍全程零帧），内存/落盘 token 已作废，配套上报 `zombie_token_invalidated_onstop` |
| `adb recover: 解屏无效` / `adb_dismiss_ineffective` | 解散手段 rc=0 但回读 keyguard 仍 true 的软失败（只诊断不熔断，60s 节流上报） |
| `STAGE_wakeup/menu/dismiss/swipe1/swipe2_rc`、`STAGE_POST_KEYGUARD` | shell 五手段解散链路各阶段 rc 与最终 keyguard 回读段，解析 `=true` 字段判定真实疗效 |
| `闸门结束 reason=ttl_timeout` / `未找到可点的确认按钮` | 无障碍自动点击 20s 扫满未点中：紧接着的 `控件=[...]` 行含真实按钮文案，词库缺失时据此补 `InputService.positiveTexts`（HyperOS Android17 按钮为「共享屏幕」） |
| `检测到两步式选择器` / `选择器展开应用范围下拉` / `选择器点选整屏项` / `选择器弹出菜单仍开，ACTION_DISMISS 结果` / `GLOBAL_ACTION_BACK` / `选择器点击"下一步"` / `菜单已关但未取到可见的最终确认按钮` | 录屏范围选择器接管链：HyperOS 整屏项折叠在「应用范围」下拉里，需先展开→选整屏（仅点一次）→（菜单残留时 DISMISS/BACK 关闭）→下一步→可见确认按钮才放行；见 `ACTION_DISMISS 结果=false` 且 BACK 后仍残留说明结构又变，照控件树调整 |
| `mp apply ok` 后连续多代 `totalFrames=0` 且确认框含「共享一个应用/应用范围/下一步」 | 单应用范围授权实锤：VirtualDisplay 只镜像所选应用，后台即零帧；查选择器处理日志确认是否误带默认单应用范围 |
| `active_projection_finish`（含 entry=） | 透明页被门控挡回；entry=shell 时走 2s 激进宽限，其他入口走 6s 常规宽限 |
| `adb recover:` | ADB shell 自动恢复链各阶段 |
| `destroy\(\) called` | MainService.destroy() 调用（含调用栈埋点） |
| `destroy\(\) skipped` | 幂等守卫拦截的重复 destroy（serviceDestroyed 已置位） |
| `onTaskRemoved 判据快照` | 副作用判定现场：appTasks/bases、mainTaskAlive、locked、fg、sinceTransparent、gateInFlight |
| `onTaskRemoved ignored` / `onTaskRemoved confirmed` | 判定结论：ROM 副作用忽略 / 真用户划任务执行 destroy |
| `录屏透明页：onCreate referrer=` | 透明页拉起来源审计：`com.android.shell`=ADB 链，`com.starcaretech.a`=App 自身 FSI/通知 |
| `MAIN-THREAD-ANCHOR` | 主线程卡死诊断 |

**关键时间差指标**（9d18b8321 起的新参数，旧包为括号内旧值）：

- `onCaptureStarted → 首帧到达`：正常 1-2s；>6s（旧 10s）是恢复慢或僵尸
- `projection onStop lived=`：系统收回前会话存活时长；<30s 属短命失效
- `onStop → promptProjectionRecovery → adb recover am start`：shell 链总耗时约 2.5s（旧 2-5s；三段 sleep 各 0.5s）
- 看门狗升级链时间锚点：软重建 #1 ≈6s（旧 9s）、#2 ≈12s（旧 17s）、`invalidate projection` ≈18s（旧 27s）；实际以日志时间戳为准
- `restore 成功 → adb recover 竞争窗口跳过`：竞争窗口 3s（旧 5s），查跳过是否生效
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

行号随提交漂移，以符号名 grep 为准：

| 函数/符号 | 职责 |
|------|------|
| `onTaskRemoved()` / `classifyTaskRemovedSideEffect()` | 先过副作用判据（判据1 主 task 存活；判据2 锁屏中+透明页 45s 内活动），确认真用户划任务才 destroy；副作用只记 `onTaskRemoved ignored` |
| `destroy()` | 入口 `serviceDestroyed` 幂等守卫（重复进入打 `destroy() skipped`）→ FFI.stopService() 全程一次 |
| `tryRestoreMediaProjection()` | 静默恢复：内存 token → 落盘兜底；`memoryRestoreTotalCount` 按 token 计数，新鲜授权成功清零 |
| `applyProjection()` | getMediaProjection → 建立会话（gen/origin 埋点） |
| `startCapture()` / `beginAwaitingFrames()` | beginAwaitingFrames → 帧看门狗启动（追加 2s 提前巡检） |
| `onProjectionInvalid()` | 系统收回回调 → stopCapture + promptRecovery；**9d18b8321 起含 onStop 僵尸作废**：origin=mem && !healthy && totalRestore>=2 时清内存/落盘 token |
| `promptProjectionRecovery()` | 恢复引导：前台弹框 / 后台通知 / ADB shell |
| `tryAdbShellAutoRecovery()` | ADB 无人值守恢复（12s 节流、3s 竞争窗口、3 次失败熔断 10min 探活、五手段解散脚本） |
| `requestAdbDismissKeyguard()` | 透明页 onDismissError/Cancelled 时的纯 shell 解散（不 am start，焦点回调自然续框） |
| `hasUsableProjection(aggressiveGrace)` | 健康会话判定；aggressive=true 时宽限 2s（shell 入口），默认 6s |
| companion `hasActiveProjectionForShellEntry()` | shell 专用激进门控，透明页 entry=shell 时调用 |
| `shellOutputSaysKeyguardLocked()` | 解析 STAGE_POST_KEYGUARD 后回读段，任一字段 =true 判解屏软失败；字段缺失不误判 |
| companion `noteTransparentActivityCreate()` | 透明页 onCreate 打点，供 onTaskRemoved 判据2 使用 |
| 看门狗自愈链 `checkFrameStall` | 帧停滞 → 软重建 #1(~6s) → #2(~12s) → 作废 token + reauth(~18s) |
| `handleProjectionChooser()`（InputService） | 录屏范围选择器状态机：展开下拉→整屏项只点一次→弹窗残留 DISMISS/BACK→下一步→可见确认按钮才放行；返回 true 即接管本轮，常规确认逻辑被跳过 |
| `countNodesByTexts()`（InputService） | 词库命中节点计数；`>=2` 判弹出菜单开着（行标签+菜单项），与"树中同时含单应用+整屏项"构成弹窗双信号 |
| `startConsentRescue()`（InputService） | 闸门武装入口，所有 consent* 状态字段（粘性标志/下拉/BACK 一次标志）在此重置，不跨授权轮次污染 |
| 词库 `positiveTexts` / `projectionAppChoiceTexts` / `wholeScreenChoiceTexts` / `nextStepTexts` | 确认按钮 / 单应用侧（选择器识别，刻意不含整屏静态标签）/ 整屏选项 / 下一步，全部精确匹配；新 ROM 文案漂移照闸门结束行控件树补词库 |

关键常量（顶层 const，grep 常量名取当前值；9d18b8321 调整后）：

| 常量 | 值 | 含义 |
|------|----|------|
| `FRAME_WATCHDOG_INTERVAL_MS` | 2000 | 看门狗 tick（旧 3000） |
| `FRAME_STALL_GRACE_MS` / `FRAME_STALL_THRESHOLD_MS` | 5000 / 4000 | 采集重建宽限 / 无帧阈值（旧 8000/6000） |
| `STALL_REBUILD_WINDOW_MS` / `STALL_REBUILD_MAX` | 30000 / 2 | 软重建窗口与上限（旧窗口 60000） |
| `PROJECTION_UNVERIFIED_GRACE_MS` | 6000 | 常规门控未验证宽限（旧 10000） |
| `SHELL_ENTRY_UNVERIFIED_GRACE_MS` | 2000 | shell 入口激进宽限（新增） |
| `MEM_RESTORE_ZOMBIE_THRESHOLD` | 2 | onStop 僵尸作废的内存恢复次数阈值（新增） |
| `ADB_RECOVER_THROTTLE_MS` | 12000 | ADB 发起节流（旧 30000） |
| `RESTORE_RACE_WINDOW_MS` | 3000 | restore/shell 竞争窗口（旧 5000） |
| `PROJECTION_REQUEST_TIMEOUT_MS` | 30000 | 授权闸门兜底（旧 45000） |
| `SCREEN_WAKE_ON_CONNECT_MS` | 20000 | 连入亮屏持锁（旧 30000） |
| `CONSENT_TTL_MS` / `CONSENT_MAX_CLICKS`（InputService） | 20000 / 6 | 无障碍确认闸门 TTL 与点击上限（完整链：展开+整屏+下一步+确认=4，留 2 次余量；DISMISS/BACK 不计点击） |

路径：`flutter/android/app/src/main/kotlin/com/starcaretech/a/PermissionRequestTransparentActivity.kt`

- `onCreate` 最早处调 `MainService.noteTransparentActivityCreate()`——必须在门控提前 finish 之前，秒退路径才采得到打点
- `onCreate` 门控分支按 entry 分流：`entry=shell` 走 `hasActiveProjectionForShellEntry()`（2s 激进宽限），其余走 `hasActiveProjection()`（6s）；挡回日志带 entry 字段
- 无密码锁屏（`!isDeviceSecureLocked` 且 isKeyguardLocked）先走官方 `requestDismissKeyguard`，onDismissError/Cancelled 转 `requestAdbDismissKeyguardExternal()` shell 兜底；有安全锁屏绝不进此分支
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
[看门狗] 18s 自愈链（9d18b8321 前为 26s：宽限 5s + 阈值 4s + 软重建 ×2 + 作废）
    ↓
[两道门控兜底]
  ① shell 入口透明页 2s 激进宽限：restore 僵尸超 2s 即放行重授权（健康会话仍保护）
  ② onStop 僵尸作废：origin=mem 且 totalRestore>=2 且全程零帧 → 立即清内存/落盘 token，
     下轮不再复用必然僵尸的对象（日志 `mp zombie 实锤于 onStop`）
    ↓
[竞争窗口] onProjectionInvalid 提交 ADB shell（~2.5s 跑完），restore 先完成时
  3s 窗口内跳过 shell；看门狗判僵尸后再发起，不再被门控长期挡死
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

### 模式 C：无密码锁屏 shell 解散无效 + 门控挡死透明页（HyperOS Android17 小米平板 25097RP43C，2026-12-04）

```
[锁屏收回] 无密码（滑动）锁屏，MediaProjection 锁屏即 onStop，内存 restore 出僵尸代次
    ↓
[shell 解散无效] wm dismiss-keyguard 与单上滑 rc=0，但 STAGE_POST_KEYGUARD 回读
  mDreamingLockscreen 仍 true——rc 不代表疗效，必须回读定性
    ↓
[旧门控挡死] shell am start 的透明页到达时 restore 会话才 3s 龄，落在旧 10s 宽限内
  → active_projection_finish，官方 requestDismissKeyguard 分支从未执行
  （注意：vivo 拒绝过该 API ≠ HyperOS 也拒绝，没跑过就不能下结论）
    ↓
[结局] 主控 ~42s 无画面后断开；解锁后靠用户手动重授权恢复
```

修复（8caa7c223/9d18b8321，已落地）：
1. shell 入口 2s 激进宽限，透明页能跑到无密码解散分支（官方 API 优先）；
2. shell 解散五手段按序兜底：KEYCODE_MENU → wm dismiss-keyguard → 常规上滑 →
   屏底 95% 起 500ms 长上滑（locked() 回读为真才滑，防误触）→ am start 带
   SHOW_WHEN_LOCKED|TURN_SCREEN_ON|DISMISS_KEYGUARD（flags 0x10E00000）；
3. 全程 STAGE 标记 + STAGE_POST_KEYGUARD 回读，软失败刷 `adb recover: 解屏无效 #N`。
未启用的最后手段：`locksettings set-disabled true` 持久关闭滑动锁屏（改设备状态，
需用户明确批准才可加入自动链）。

### 模式 D：系统确认框文案漂移，无障碍零点击（HyperOS Android17，2026-12-04 实测，d507c3be8 修复）

```
[全链成功] shell 解散锁屏成功（回读 true->false）→ 透明页 entry=shell gate_acquired
  → 系统录屏确认框真实弹出（dialogEverSeen=true，宿主 com.android.systemui）
    ↓
[词库 miss] 按钮文案是「共享屏幕」，InputService.positiveTexts 只有「立即开始/开始…」
  → 49 次扫描、20s TTL、点击=0，闸门 ttl_timeout，透明页销毁，授权失败 resultCode=0
    ↓
[表征] 日志里"授权失败"但 dialogEverSeen=true 且 silentReject=false——不是系统拒弹，
  是弹了没人点；主控反复重连（实测 9 分钟 7 次）全程无画面
```

排查要点：见 `闸门结束 reason=ttl_timeout` 行尾部 `控件=[:"标题" | *:"取消" | *:"共享屏幕"]`，
`*` 标记可点击节点；修复只需向 positiveTexts 加精确文案（勿加静态标签如"共享整个屏幕"）。
前置链路（僵尸作废/激进门控/解屏五手段）在本次日志中全部验证生效，问题仅在最后一环。

### 模式 E：录屏范围选择器默认单应用，自动确认后零帧（HyperOS Android17，2026-12-04 实测）

```
[ROM 无视 config] createConfigForDefaultDisplay() 未跳过选择器，HyperOS 随机弹两种框：
  简化确认框（直接"共享屏幕"）/ 两步选择器（"应用范围：共享一个应用"默认选中 + 取消/下一步）
    ↓
[词库漏字] 选择器文案是"共享一个应用"，旧 projectionAppChoiceTexts 只有"共享单个应用"
  → hasProjectionChoice 漏判 → 常规逻辑直接点"共享屏幕"，带着默认单应用范围授权
    ↓
[零帧] mp apply 成功 origin=consent，但 VirtualDisplay 只镜像单应用，App 退后台后
  totalFrames 永久为 0 → 看门狗 6s 软重建耗尽作废 → 主控重连多次全黑（Rust 侧
  video_service "wait for start" 空转）
```

修复（handleProjectionChooser 取代旧的"检测到就放弃"策略；**以下为初版，现行逻辑以本模式末尾"四次实测/最终方案"为准**）：
1. 词库补"共享一个应用/选择一个应用"，新增 wholeScreenChoiceTexts（整个屏幕/全部屏幕…）
   与 nextStepTexts（下一步/next）；
2. 扫描顺序：点整屏单选（clickableSelfOrParentAny 放宽容器类型，只点一次）→ 下一步
   → 翻页后常规逻辑点最终确认；maxClicks=6 容纳完整链；
3. 安全底线：选择器确凿但找不到整屏项时不点任何按钮，TTL 交回用户，杜绝单应用授权。

二次实测（783d08b 包，19:58 日志）暴露两个新事实，已再修：
- **HyperOS 整屏项折叠在"应用范围"下拉里**（截图"共享一个应用 ⌄"），首屏控件树只有
  单应用文案，找不到整屏节点。新状态机：先点应用范围行 `选择器展开应用范围下拉`，
  弹出菜单出现后再点整屏项；展开失败隔 3 轮扫描重试。
- **rootInActiveWindow 会瞬时切窗**：scan#2 的树里没有单应用入口却有隐藏的"共享屏幕"
  节点，旧逻辑回落常规点击 → 带单应用范围授权成功但零帧（gen=3 totalFrames 不增长，
  6s 看门狗作废实锤）。新增 consentChooserConfirmed 粘性标志：闸门内一旦确认选择器，
  后续扫描全程不回落常规逻辑，直到选择器痕迹消失（最终确认页）才放行。
排查时若见 `选择器未找到整屏选项且下拉无法展开`，把闸门结束行控件树发回来补文案/改展开目标。

三次实测（26784cf 包，21:50 日志）再补一刀：**点完整屏项后 HyperOS 弹出菜单不自动关闭**，
rootInActiveWindow 持续是菜单窗口（控件树只剩「共享整个屏幕/共享一个应用/应用不支持」），
"下一步"在底层对话框取不到，状态机卡死到 20s TTL（50 次扫描 2 次点击）。

四次实测（66d11c7 包，23:10 日志）推翻了"二次点击"方案并定型最终状态机：同一台 HyperOS
弹窗关闭行为不稳定——21:50 点选项不关，23:10 首点即关。二次点击整屏项在"首点即关"时
命中的是**下拉行标签**，把菜单重新打开（用户截图实证），随后瞬时切窗命中隐藏"共享屏幕"
节点 → 带默认单应用范围授权成功但零帧（gen=3 totalFrames=212 不增，6s 看门狗作废）。
最终方案（已实现）：
- 整屏项**全程只点一次**，之后绝不再点任何选项；
- 弹窗开判定两信号任一：`countNodesByTexts(单应用词)>=2`（行标签+菜单项）或
  当前树同时含单应用项与整屏项（兼容 rootInActiveWindow 只返回弹窗子树）；
- 弹窗开着只做 ACTION_DISMISS（间隔 2 轮）→ GLOBAL_ACTION_BACK 一次；
- 弹窗关后必须找到**可见的**（isVisibleToUser）最终确认按钮才放行常规逻辑，
  隐藏节点窗口继续阻挡，防瞬时切窗误授权。
排查口诀：闸门 4 次点击 1.3s 关闭但该 gen 零帧 → 必是单应用范围误授权，查选择器埋点顺序。

## 6. 修复 + 埋点建议清单

每次排查必须回答的 7 个问题：

1. **谁杀了 App？** 查 `destroy() called from_stack=` 调用栈，确认是 onTaskRemoved / MainActivity stop_service / onDestroy / 其他路径；若有 `onTaskRemoved 判据快照`，逐条核对 mainTaskAlive、locked、sinceTransparent，确认判据结论是否正确——误判方向有两种：副作用被当用户操作（漏判，会掉线）、用户真划任务被忽略（错判，停不了服）
2. **restore 后是不是僵尸？** 查 `startCapture` 后有没有首帧（`capture: frames=1`）；onStop 时若出现 `mp zombie 实锤于 onStop` 说明 token 已作废，后续不应再出现同 token 的内存 restore
3. **竞争窗口有没有生效？** 查 `adb recover: 竞争窗口跳过` 关键词（窗口 3s）
4. **ROM 恢复代次硬上限？** 查 `mp restore:.*totalRestore=N`——vivo Android16 与 HyperOS Android17 均实测 N>=2 后的代次必僵尸；新包到阈值且零帧会在 onStop 直接作废
5. **看门狗有没有救回来？** 查 `soft rebuild`/`STALL_REBUILD` 时间戳是否落在 ~6s/~12s、`invalidate projection` 是否在 ~18s；主控断开（isStart=false）会让看门狗提前退出，升级动作可能差几秒没走到
6. **FSI/透明页是不是帮倒忙？** 查透明页 referrer 与生命周期时长：referrer 是本包且百毫秒级 onDestroy，随后紧跟 onTaskRemoved，即模式 B；shell 入口被挡时核对 entry=shell 与 aggressive 口径（2s 宽限）
7. **无密码锁屏解散到底有没有效？** 按 STAGE 顺序核对各 rc，并以 `STAGE_POST_KEYGUARD` 回读段为准（rc=0 仍可能 locked）；全灭时 `解屏无效 #N` 增长，考虑 locksettings 方案前必须先取得用户批准。**若确认框弹出却授权失败**（dialogEverSeen=true + ttl_timeout 点击=0），查闸门结束行控件树真实按钮文案，按模式 D 补 positiveTexts

## 7. 国产 ROM 已知特性

| ROM | MediaProjection 行为 |
|-----|---------------------|
| vivo Android 16 | 锁屏 0.4s 内 onStop 收回；内存 token 恢复 2 次后硬上限（gen=3 必僵尸）；透明页 requestDismissKeyguard 20ms 级 onDismissError 被拒；FSI 锁屏上自动展开的透明页独立 task 百毫秒级被清，连带误投 onTaskRemoved（已被双判据兜住，PA2573 实测） |
| 小米 HyperOS 4.0 / Android 17（25097RP43C yupei 平板） | 无密码滑动锁屏；锁屏即 onStop 且内存恢复同代次硬上限（totalRestore>=2 后必僵尸，与 vivo 同构，onStop 作废已验证生效）；wm dismiss-keyguard/MENU 无效但双上滑（300ms+屏底 500ms）可解散，回读 true→false 已验证；录屏确认框宿主 com.android.systemui，**按钮文案「共享屏幕」**（d507c3be8 已补）；**无视 createConfigForDefaultDisplay 随机弹简化框/两步选择器**，选择器默认选中「共享一个应用」（一字之差漏判致单应用授权零帧，模式 E）；整屏项折叠在「应用范围」下拉弹窗中，**点选项后弹窗关闭行为不稳定**（同机有时即关有时不关，二次点击选项会重开弹窗重置选择，已禁用，只准 DISMISS/BACK 关）；rootInActiveWindow 会瞬时切到含隐藏「共享屏幕」节点的窗口，放行最终确认前必须校验 isVisibleToUser；上滑清理最近任务时系统补发 onTaskRemoved（SwipeUpClean，双判据不命中→confirmed 属正确） |
| OPPO ColorOS | mDNS `_adb-tls-connect` 不广播 |
| 小米 MIUI（旧版参考） | 锁屏后短时间收回；手势解散常要求屏底边缘起、长时长上滑 |
| 通用 | PermissionRequestTransparentActivity 独立 task（taskAffinity=""），finish 可能触发 ROM task 清理 side effect；排查任何"服务莫名销毁"都先核对 onTaskRemoved 判据快照，再考虑其他销毁路径；shell 命令 rc=0 不等于生效，解散类操作必须回读 keyguard 字段定性 |
