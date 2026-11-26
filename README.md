# 手机触摸板

将 Android 手机作为 Windows Precision Touchpad 使用。Windows 负责原生点击、拖拽、滚动、缩放、灵敏度、滚动方向和按压力度，因此手机端不再重复识别手势。

## 系统要求

- 手机：Android 9（API 28）或更高版本，并支持 Bluetooth HID Device profile。
- 电脑：Windows 11 主测，Windows 10 兼容核心 PTP 输入。
- iOS 不向普通第三方应用开放系统级蓝牙 HID 设备角色，因此 App 在 iOS 上只显示能力说明。

## 使用

1. 打开手机蓝牙，启动 App 并点击“启动触摸板模式”。
2. 允许“附近设备”权限和手机可被发现 120 秒。
3. 根据 App 显示的手机蓝牙名称，在电脑的蓝牙设置中搜索并完成配对。
4. 手机自动建立 HID 连接后进入全屏触控区域。Windows 会切换到“精确式触摸板”模式；可在“蓝牙和设备 > 触摸板”中调整原生设置。
5. 点击右上角退出图标可收起全屏控制面板但保持连接，之后可从主界面重新进入，或主动断开连接。
6. 如果该电脑曾用旧版“手机鼠标”连接过，请先在 Windows 蓝牙设置中删除该设备并重新配对。Windows 会缓存旧的 HID 报告描述符，重新配对后才能识别新的触摸板集合。

注册前会按经典蓝牙 HID 的 SDP 记录预算选择描述符：完整 PTP 最多上报 5 个接触点；当前紧凑 PTP 为 330 字节，最多上报 3 个接触点，并保留微软 PTP 强制字段、PTPHQA 认证报告和完整配置集合，优先保证 HID 服务能被 Windows 完整发现。紧凑描述符暂不包含可选的普通鼠标集合。触摸帧按 8 ms 窗口合并，且每次从空闲状态开始触摸时重新计算 PTP 扫描时间。进入系统蓝牙设置配对时，HID 服务会保留 180 秒，便于完成系统配对；离开前台超过该宽限期或停止会话时，App 会先释放全部接触和按钮。手机振动马达不冒充 PTP 机械触觉执行器，以免 Windows 将触摸面误判为可按压的触觉触控板。

## 开发

```powershell
flutter analyze
flutter test
flutter build apk --debug
```

Android Kotlin 协议与报告编码测试：

```powershell
cd android
.\gradlew.bat testDebugUnitTest
```

端到端蓝牙连接需要 Android 真机和一台蓝牙主机进行手工验收。
