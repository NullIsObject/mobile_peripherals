# 蓝牙 HID 触摸板连接故障排查与修复

## 摘要

dev1 版本曾稳定复现以下错误：

- App 显示“连接遇到问题”
- 错误信息为“连接电脑超时”
- Android HID 连接在 `CONNECTING` 后回到 `DISCONNECTED`
- Windows 始终不生成手机的 HID 触摸板接口

本次问题不是单一原因，而是代码描述符、HID 注册生命周期和 Windows/Android
双向残留绑定共同造成的。最终通过以下组合修复解决：

1. 将经典蓝牙 HID 报告描述符压缩到 Android 原生 SDP 限制内。
2. 补齐 Windows Precision Touchpad 必需的 HID 字段和集合。
3. PTP 注册使用正确的数字板 SDP 子类。
4. PTP 连接失败时自动回退到普通鼠标描述符。
5. HID App 被系统意外注销时自动恢复注册并重连。
6. 配对期间短暂离开前台不再立即结束会话。
7. 彻底清理 Windows/Android 两侧的经典蓝牙和 LE 残留绑定后重新配对。

## 复现环境

- 手机：Xiaomi 15，Android 16 / API 36
- 电脑：Windows 11，`DESKTOP-F5FJ5AI`
- 电脑蓝牙：Intel Bluetooth
- App 包名：`com.example.mobile_peripherals`
- 手机蓝牙地址：以日志中脱敏的 `48:7E:25:23:5B:5D` 为例

## 故障现象

初始版本的典型状态：

1. App 成功注册 Android `BluetoothHidDevice`。
2. 手机与电脑显示已配对。
3. App 调用 `BluetoothHidDevice.connect()`。
4. Android 状态进入 `CONNECTING`。
5. 约 12 至 17 秒后连接失败。
6. App 最终显示“连接电脑超时”。

仅在 App 内反复点击“重试连接”无效。

## 排查方法

### 1. 检查 Android 进程、权限和设备连接

```powershell
adb devices -l
adb shell pidof com.example.mobile_peripherals
adb shell dumpsys package com.example.mobile_peripherals |
  Select-String -Pattern "BLUETOOTH_CONNECT|BLUETOOTH_ADVERTISE|granted=true"
```

权限正常情况下，故障仍在底层 HID/SDP 阶段。

### 2. 检查 HID 注册和连接日志

```powershell
adb logcat -d -v time |
  rg -i "HidDeviceService|SDP_Add|HID_DevAddRecord|L2CAP connection rejected|onConnectStateChanged|PrecisionTouchpad"
```

初始版本出现：

```text
SDP_AddAttributeToRecord fail, length exceed maximum: ID 518: attr_len:0
HID_DevAddRecord: failed to complete SDP record
```

随后连接失败：

```text
L2CAP connection rejected, reason=0x2
hidd_on_l2cap_error: connection of config failed, now disconnect
```

错误含义：

- SDP 属性 ID `518` 即十六进制 `0x0206`，对应 HID Descriptor List。
- L2CAP `reason=0x2` 表示远端不支持目标 PSM。
- 也就是说，Windows 没有建立可用的 HIDP 目标端，因此拒绝手机的 HID 控制通道。

### 3. 检查报告描述符长度

初始五触点 PTP 描述符逻辑生成结果：

| 描述符版本 | 字节数 | 结果 |
| --- | ---: | --- |
| 五触点 + 振动 | 1020 | 超过 Android 经典蓝牙 SDP 限制 |
| 五触点、无振动 | 833 | 仍超过限制 |
| 中间精简版 | 398 至 400 | 长度合格，但 PTP 字段和主机绑定仍需进一步处理 |
| 最终可发布精简版 | 330 | 三触点并保留 PTP 强制集合 |

Android Java API 的 `BluetoothHidDeviceAppSdpSettings` 参数上限是 2048 字节，
但底层经典蓝牙 SDP 单个属性限制约为 400 字节。单测只检查 2048 无法发现真实问题。

### 4. 检查 Windows HID 设备

```powershell
Get-PnpDevice -PresentOnly |
  Where-Object {
    $_.InstanceId -match "487E25235B5D|00001124" -or
    $_.FriendlyName -match "Xiaomi 15"
  } |
  Select-Object Status, Class, FriendlyName, InstanceId, Problem
```

故障时只有普通蓝牙设备和音频/PAN 服务，没有经典蓝牙 HID 接口。

修复成功后可看到：

```text
Bluetooth HID Device
HID-compliant touch pad
Microsoft Input Configuration Device
HID-compliant mouse
```

HID 实例包含：

```text
HID\{00001124-0000-1000-8000-00805F9B34FB}_VID&0001038F_PID&1200&COL01
HID\{00001124-0000-1000-8000-00805F9B34FB}_VID&0001038F_PID&1200&COL02
HID\{00001124-0000-1000-8000-00805F9B34FB}_VID&0001038F_PID&1200&COL03
```

### 5. 检查蓝牙缓存和事件日志

```powershell
adb shell dumpsys bluetooth_manager |
  Select-String -Pattern "Bonded devices:|DESKTOP-F5FJ5AI|487E25235B5D" -Context 0,3

Get-WinEvent -LogName "System" -MaxEvents 1000 |
  Where-Object {
    $_.ProviderName -match "Bluetooth|BTH|HID" -or
    $_.Message -match "Xiaomi|HID"
  } |
  Select-Object TimeCreated, Id, LevelDisplayName, ProviderName, Message
```

检查重点：

- Windows 是否缓存了 `00001124` HID 服务 UUID。
- 是否同时存在经典蓝牙 `BTHENUM` 和 LE `BTHLE` 设备实例。
- 是否出现反复配对、配对移除或 HID 子设备移除失败。

## 根因分析

### 根因一：PTP 报告描述符超过底层 SDP 限制

五触点加振动描述符达到 1020 字节。Android 蓝牙栈在写入 HID Descriptor List
时失败，导致 HID SDP 服务记录不完整。

虽然 Android API 返回 HID App 已注册，但 Windows 无法获得完整 HID 服务，
最终拒绝 HID L2CAP 通道。

### 根因二：精简描述符缺少 PTP 必需结构

中间精简版虽然把长度降到 400 字节以内，但仍存在以下问题：

- 缺少 Pad Type。
- Configuration 集合未完整使用 Finger 逻辑/物理集合。
- PTP 被声明为普通鼠标子类。

Windows Precision Touchpad 要求严格的 HID 集合结构，仅压缩长度不足以完成识别。

### 根因三：Windows/Android 残留了错误的双传输绑定

手机会同时暴露 BR/EDR 和 LE 设备。Windows 可能保留：

- 经典蓝牙父实例 `BTHENUM\DEV_...`
- LE 父实例 `BTHLE\DEV_...`
- 旧的 HID、A2DP、PAN、HFP 等子设备
- 没有 `00001124` 的旧 SDP 服务缓存

只在 App 内重试或只删除 Windows 的一个父设备无法清除完整状态。

注意：`pnputil /remove-device` 不能可靠替代 Windows 设置中的“移除设备”，
因为它主要删除 PnP 实例，不一定清除蓝牙配对数据库。

### 根因四：配对过程中 HID App 被注销

用户前往系统蓝牙页面确认配对时，App 可能短暂离开前台。部分场景中 Android
蓝牙栈会注销 HID App。旧实现随后直接进入错误页，Windows 在 SDP 发现完成前
失去 HID 服务。

### 根因五：12 秒连接超时过早

底层实际失败时间约为 16 至 17 秒。12 秒定时器会先显示超时，增加误判和过早重试。

### 根因六：紧凑描述符覆盖了坐标逻辑范围

紧凑触点集合在声明 `Contact Identifier` 时把 HID 全局 `Logical Maximum`
改成了 2，但随后的 X/Y 坐标没有恢复 PTP 要求的 4095。Windows 能识别触摸板并
持续收到输入报告，却会丢弃超出 0 至 2 的坐标，因此光标不移动。

### 根因七：扫描时间和物理尺寸不符合空闲后报告语义

扫描时间此前直接使用 App 启动后的运行时间，而不是从每次空闲后的首帧重新计时。
紧凑描述符还将 X/Y 共用一个平均物理尺寸，矩形触控面会被 Windows 当成正方形。
部分 PTP 驱动会接受最初的报告，随后在重新建立触点生命周期或校准时停止移动。

### 根因八：连接后 1.5 秒发生无必要的模式切换

`awaitingHost` 本身已经按鼠标兼容模式工作，但旧的 1.5 秒定时器会强制切换到
`mouseFallback` 并刷新整个控制面。用户在连接后立即开始滑动时，这次定时状态切换会
中断当前手势，表现为“先用一两秒，随后突然不能操作”。主机未选择模式时无需进行
这次切换。

### 根因九：系统配对页面导致 HID App 注销或 Activity 重建

进入 Android 蓝牙设置、Windows 配对窗口或系统权限页时，Android 可能注销 HID App，
甚至重建 Flutter Activity。旧实现只在后台尝试一次恢复，且 Activity 重建时会清空会话，
因此返回 App 后显示“电脑已断开连接，可以重试”，但 HID 服务实际上已经不存在。

### 根因十：可发现授权页关闭后重复触发恢复

系统可发现授权页关闭会触发 Flutter 的 `resumed` 生命周期。旧逻辑会再次调用
`ensureSession`；若尚无绑定主机，原生层立即再次请求可发现权限，形成“允许后马上弹回”
的循环。

### 根因十一：自动鼠标回退覆盖了配对中的 PTP 服务记录

当 PTP HID 连接偶发失败时，旧逻辑会注销当前 App，并重新注册一个只有 52 字节
普通鼠标描述符的 HID App。Windows 会把这次重新注册后的 SDP 记录写入配对缓存，
后续即使重新注册 PTP，主机仍只看到鼠标集合，因此长期停留在鼠标兼容模式。

## 代码修复

### 1. 使用 400 字节经典蓝牙预算

`PrecisionTouchpadProtocol.kt` 中：

- `CLASSIC_HID_DESCRIPTOR_BUDGET = 400`
- 优先尝试完整描述符。
- 超限时选择规范精简描述符。
- 仍不满足时使用普通鼠标描述符。

### 2. 三触点规范 PTP 描述符

最终精简描述符为 330 字节，包含：

- Windows Precision Touchpad 顶层集合。
- 三个触点集合。
- Scan Time、Contact Count 和按键。
- Contact Count Maximum 与 Pad Type。
- Configuration 集合。
- Input Mode、Surface Switch 和 Button Switch。
- PTPHQA 特征报告。
- 紧凑描述符暂时省略普通鼠标集合和认证占位报告，以留出 SDP 记录空间。

三触点是经典蓝牙 SDP 限制下的明确取舍。

### 3. 正确的 SDP 子类

- `FULL` 和 `COMPACT` PTP 使用 `SUBCLASS2_DIGITIZER_TABLET`。
- `MOUSE_FALLBACK` 使用 `SUBCLASS1_MOUSE`。

### 4. PTP 连接失败自动回退

当 PTP HID 连接失败时：

1. 断开当前连接。
2. 注销当前 HID App。
3. 将描述符计划切换为普通鼠标。
4. 重新注册 HID App。
5. 自动连接已绑定电脑。

这样即使电脑不支持当前 PTP 组合，也不会永久卡在错误页。

### 5. HID App 意外注销恢复

HID App 被意外注销时最多自动恢复三次：

- 查找已绑定主机。
- 重新注册 HID App。
- 注册成功后自动重连。

### 6. 生命周期宽限

App 进入 `paused` 或 `detached` 后不立即断开，统一保留 180 秒宽限。
真正停止模式或 Activity 销毁时，原生层仍会主动注销 HID App。

### 7. 连接超时

连接超时由 12 秒调整为 20 秒，覆盖 Android 蓝牙协议栈的实际失败时间。

### 8. 恢复触点坐标逻辑范围

每个紧凑触点集合在声明 `Contact Identifier` 后重新设置：

- `LOGICAL_MINIMUM = 0`
- `LOGICAL_MAXIMUM = 4095`
- X/Y 使用 16 位绝对坐标
- X/Y 分别报告真实的长边和短边物理尺寸

协议测试会检查全部触点集合均包含这组全局状态，防止后续压缩描述符时再次回归。

### 9. 按空闲周期重置扫描时间

控制器在空闲后的第一次触点按下时重置扫描时钟。同一手势中的后续帧继续使用相对时间，
避免把 App 已运行数十秒的绝对时间直接写入 PTP `Scan Time`。

### 10. 移除连接后的定时模式切换

`awaitingHost` 用于等待 Windows 实际发送 Input Mode 特性报告。
控制器只在实际跨越鼠标兼容模式和精确式触摸板模式时清理触点。

### 11. 前台恢复与 Activity 重建自动恢复

- App 请求过启动会话时持久化该意图。
- Activity 重建时只释放旧插件实例，不清除启动意图。
- 新实例自动重新注册 HID App，并优先连接已绑定主机。
- Flutter 回到前台且尚未连接时调用 `ensureSession`，补齐 Profile、注册和连接。

### 12. 防止可发现权限循环

- 前台自动恢复只处理 `error` 状态，不再对 `discoverable` 状态重复执行。
- 可发现截止时间持久化到本地设置。
- 在有效期内忽略重复的可发现请求。
- HID 注册成功后优先自动连接已绑定主机，没有主机时才请求可发现。

### 13. 移除破坏配对缓存的自动描述符降级

阶段切换失败时保留当前复合 PTP 描述符，不再自动注销并改为纯鼠标 SDP。复合描述符
紧凑描述符不再包含 Mouse 集合，避免整条 HID SDP 记录因包含冗余集合而无法发布。

## 彻底清理并重新配对

如果代码已修复但 Windows 仍不生成 HID 接口，应按以下顺序执行一次完整清理。

### 1. 停止 App 会话

在手机 App 中点击“停止触摸板模式”。

### 2. Windows 设置中移除设备

进入：

```text
设置 > 蓝牙和其他设备 > 设备 > NULL的Xiaomi 15 > 移除设备
```

不要只点击“断开连接”，必须选择“移除设备”。

### 3. 手机设置中取消配对

进入：

```text
设置 > 蓝牙 > DESKTOP-F5FJ5AI > 取消配对
```

两端都必须解除绑定。

### 4. 关闭手机蓝牙

```powershell
adb shell svc bluetooth disable
adb shell settings get global bluetooth_on
```

第二项应返回 `0`。

关闭蓝牙会断开仍在活动的 A2DP、HFP 或 HID 连接，避免 Windows 立即重新枚举旧实例。

### 5. 检查 Windows 残留实例

```powershell
Get-PnpDevice -PresentOnly |
  Where-Object {
    $_.InstanceId -match "487E25235B5D|6077E054412B" -or
    $_.FriendlyName -match "Xiaomi 15"
  } |
  Select-Object Status, Class, FriendlyName, InstanceId
```

本次机器上的关键实例为：

```text
BTHENUM\DEV_487E25235B5D\7&240B1743&0&BLUETOOTHDEVICE_487E25235B5D
BTHLE\DEV_6077E054412B\7&3AC060AB&0&6077E054412B
```

这些 ID 只适用于本机当前设备，其他机器必须先查询实际 ID。

如仍存在且无法通过设置页清除，可在确认目标后使用：

```powershell
pnputil /remove-device "BTHENUM\DEV_487E25235B5D\7&240B1743&0&BLUETOOTHDEVICE_487E25235B5D"
pnputil /remove-device "BTHLE\DEV_6077E054412B\7&3AC060AB&0&6077E054412B"
```

### 6. 重新开启手机蓝牙

```powershell
adb shell svc bluetooth enable
adb shell settings get global bluetooth_on
```

第二项应返回 `1`。

### 7. 启动 App 并开放可发现

1. 打开 App。
2. 点击“启动触摸板模式”。
3. 允许 120 秒可发现。
4. 保持 App 在前台。

### 8. Windows 重新添加设备

1. 打开 Windows 蓝牙设置。
2. 点击“添加设备”。
3. 选择 `NULL的Xiaomi 15`。
4. 在手机和电脑两端确认配对。

如果之前的问题较重，建议在清理配对后重启一次 Windows，再执行添加。

## 最终验收

### Android 状态

```text
HID app registered; kind=COMPACT; bytes=330; contacts=3
GET_REPORT type=3 id=4
GET_REPORT type=3 id=5
SET_REPORT type=3 id=2 data=03
Input mode awaitingHost -> precisionTouchpad
```

`data=03` 表示 Windows 选择 Precision Touchpad 输入模式。

### Windows 设备

```text
Bluetooth HID Device
HID-compliant touch pad
Microsoft Input Configuration Device
HID-compliant mouse
```

所有设备均为 `CM_PROB_NONE`。

### App UI

成功进入：

```text
Windows 精确式触摸板
多指接触由 Windows 原生处理
```

## 测试与构建

在 dev1 worktree 中执行：

```powershell
cd C:\Users\87066\Desktop\flutter-project\mobile_peripherals.worktrees\dev1\android
$env:JAVA_HOME = "E:\software\JAVA\JDK\jdk-17.0.12"
.\gradlew.bat testDebugUnitTest --no-daemon
.\gradlew.bat assembleDebug --no-daemon

cd ..
E:\software\flutter\bin\flutter.bat test
```

本次结果：

- Android Kotlin 单测通过。
- Flutter 全部 25 项测试通过。
- Debug APK 构建成功。
- APK 已安装到 Xiaomi 15 真机。

## 已知限制

- 经典蓝牙精简 PTP 描述符最多支持三个同时触点。
- 当前不声明振动/触觉反馈。手机振动马达不等同于 Windows PTP 点击执行器，
  加入后会显著增加描述符长度且容易造成 PTP 兼容问题。
- 五触点完整描述符仍保留在代码中，但当前 Android 经典蓝牙 SDP 限制下不会选用。
- 端到端蓝牙连接无法由 JVM/Dart 单测自动覆盖，仍需真机与 Windows 主机验收。
- Windows 配对数据库和 PnP 实例是两套状态，排障时不能只清理其中一套。

## 相关代码

- `android/app/src/main/kotlin/com/example/mobile_peripherals/PrecisionTouchpadProtocol.kt`
- `android/app/src/main/kotlin/com/example/mobile_peripherals/BluetoothMousePlugin.kt`
- `android/app/src/test/kotlin/com/example/mobile_peripherals/PrecisionTouchpadProtocolTest.kt`
- `lib/hid/mouse_control_controller.dart`
- `test/widget_test.dart`
