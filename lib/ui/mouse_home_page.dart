import 'dart:async';

import 'package:flutter/material.dart';

import '../hid/hid_session_state.dart';
import '../hid/mouse_control_controller.dart';
import '../hid/mouse_hid_service.dart';
import 'mouse_control_panel.dart';

class MouseHomePage extends StatefulWidget {
  const MouseHomePage({super.key, required this.service});

  final MouseHidService service;

  @override
  State<MouseHomePage> createState() => _MouseHomePageState();
}

class _MouseHomePageState extends State<MouseHomePage>
    with WidgetsBindingObserver {
  late final MouseControlController _controller;
  Timer? _countdownTimer;
  bool _wasConnected = false;
  bool _controlPanelOpen = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _controller = MouseControlController(widget.service);
    _controller.addListener(_handleControllerChanged);
    _wasConnected = _controller.state.isConnected;
    if (_wasConnected) {
      WidgetsBinding.instance.addPostFrameCallback((_) => _openControlPanel());
    }
    _countdownTimer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (_controller.state.phase == HidSessionPhase.discoverable) {
        _refresh();
      }
    });
  }

  void _refresh() {
    if (mounted) {
      setState(() {});
    }
  }

  void _handleControllerChanged() {
    final isConnected = _controller.state.isConnected;
    final shouldOpen = isConnected && !_wasConnected;
    _wasConnected = isConnected;
    _refresh();
    if (shouldOpen) {
      WidgetsBinding.instance.addPostFrameCallback((_) => _openControlPanel());
    }
  }

  Future<void> _openControlPanel() async {
    if (!mounted || _controlPanelOpen || !_controller.state.isConnected) {
      return;
    }
    _controlPanelOpen = true;
    await Navigator.of(context).push<void>(
      MaterialPageRoute<void>(
        fullscreenDialog: true,
        builder: (_) => MouseControlPanel(controller: _controller),
      ),
    );
    _controlPanelOpen = false;
    _refresh();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _controller.handleLifecycleState(state);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _countdownTimer?.cancel();
    _controller
      ..removeListener(_handleControllerChanged)
      ..dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final state = _controller.state;

    return Scaffold(
      body: DecoratedBox(
        decoration: const BoxDecoration(
          gradient: LinearGradient(
            begin: Alignment.topLeft,
            end: Alignment.bottomRight,
            colors: [Color(0xFFE8F3EE), Color(0xFFF8FAF8)],
          ),
        ),
        child: SafeArea(
          child: ListView(
            padding: const EdgeInsets.fromLTRB(20, 16, 20, 28),
            children: [
              _Header(state: state),
              const SizedBox(height: 20),
              _StatusCard(
                key: const Key('operation-status'),
                state: state,
                remainingDiscoverableSeconds: _remainingSeconds(state),
                onStart: _controller.startSession,
                onDiscover: _controller.requestDiscoverable,
                onRetry: _controller.retryConnection,
                onResetPairing: _controller.resetKnownHostPairing,
                onOpenControls: _openControlPanel,
                onStop: _controller.stopSession,
                onOpenSettings: _controller.openAppSettings,
              ),
              const SizedBox(height: 20),
              const _UsageGuide(),
            ],
          ),
        ),
      ),
    );
  }

  int? _remainingSeconds(HidSessionState state) {
    final until = state.discoverableUntil;
    if (until == null) {
      return null;
    }
    final milliseconds = until.difference(DateTime.now()).inMilliseconds;
    return (milliseconds / 1000).ceil().clamp(0, 999);
  }
}

class _Header extends StatelessWidget {
  const _Header({required this.state});

  final HidSessionState state;

  @override
  Widget build(BuildContext context) {
    return Row(
      children: [
        Container(
          width: 48,
          height: 48,
          decoration: BoxDecoration(
            color: Theme.of(context).colorScheme.primary,
            borderRadius: BorderRadius.circular(15),
          ),
          child: const Icon(
            Icons.touch_app_rounded,
            color: Colors.white,
            size: 27,
          ),
        ),
        const SizedBox(width: 14),
        const Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '手机触摸板',
                style: TextStyle(fontSize: 25, fontWeight: FontWeight.w700),
              ),
              SizedBox(height: 2),
              Text(
                'Windows 精确式触摸板',
                style: TextStyle(color: Color(0xFF5B6964), fontSize: 13),
              ),
            ],
          ),
        ),
        if (state.isConnected)
          const _LiveBadge()
        else
          const Chip(
            label: Text('Android 9+'),
            visualDensity: VisualDensity.compact,
          ),
      ],
    );
  }
}

class _LiveBadge extends StatelessWidget {
  const _LiveBadge();

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
      decoration: BoxDecoration(
        color: const Color(0xFFD8F3E6),
        borderRadius: BorderRadius.circular(20),
      ),
      child: const Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          SizedBox(
            width: 7,
            height: 7,
            child: DecoratedBox(
              decoration: BoxDecoration(
                color: Color(0xFF149665),
                shape: BoxShape.circle,
              ),
            ),
          ),
          SizedBox(width: 6),
          Text(
            '已连接',
            style: TextStyle(
              color: Color(0xFF126B5B),
              fontWeight: FontWeight.w600,
              fontSize: 12,
            ),
          ),
        ],
      ),
    );
  }
}

class _StatusCard extends StatelessWidget {
  const _StatusCard({
    super.key,
    required this.state,
    required this.remainingDiscoverableSeconds,
    required this.onStart,
    required this.onDiscover,
    required this.onRetry,
    required this.onResetPairing,
    required this.onOpenControls,
    required this.onStop,
    required this.onOpenSettings,
  });

  final HidSessionState state;
  final int? remainingDiscoverableSeconds;
  final VoidCallback onStart;
  final VoidCallback onDiscover;
  final VoidCallback onRetry;
  final VoidCallback onResetPairing;
  final VoidCallback onOpenControls;
  final VoidCallback onStop;
  final VoidCallback onOpenSettings;

  @override
  Widget build(BuildContext context) {
    final presentation = _presentation(state);
    return Container(
      padding: const EdgeInsets.all(20),
      decoration: BoxDecoration(
        color: Colors.white.withValues(alpha: 0.9),
        borderRadius: BorderRadius.circular(24),
        border: Border.all(color: const Color(0xFFDCE7E1)),
        boxShadow: const [
          BoxShadow(
            color: Color(0x0D19382E),
            blurRadius: 22,
            offset: Offset(0, 8),
          ),
        ],
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Container(
                width: 44,
                height: 44,
                decoration: BoxDecoration(
                  color: presentation.color.withValues(alpha: 0.12),
                  borderRadius: BorderRadius.circular(14),
                ),
                child: Icon(presentation.icon, color: presentation.color),
              ),
              const SizedBox(width: 13),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      presentation.title,
                      style: const TextStyle(
                        fontSize: 18,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                    const SizedBox(height: 5),
                    Text(
                      presentation.description,
                      style: const TextStyle(
                        color: Color(0xFF60706A),
                        height: 1.45,
                        fontSize: 13,
                      ),
                    ),
                  ],
                ),
              ),
            ],
          ),
          if (state.hostName != null && state.hostName!.trim().isNotEmpty) ...[
            const SizedBox(height: 16),
            _HostPill(name: state.hostName!),
          ],
          if (state.phase == HidSessionPhase.registering ||
              state.phase == HidSessionPhase.discoverable) ...[
            const SizedBox(height: 16),
            _ConnectionTargetBanner(deviceName: state.localDeviceName),
          ],
          if (state.phase == HidSessionPhase.discoverable) ...[
            const SizedBox(height: 16),
            _DiscoverableCountdown(seconds: remainingDiscoverableSeconds ?? 0),
          ],
          if (state.isBusy) ...[
            const SizedBox(height: 18),
            const LinearProgressIndicator(minHeight: 3),
          ],
          const SizedBox(height: 18),
          ..._actions(),
        ],
      ),
    );
  }

  List<Widget> _actions() {
    switch (state.phase) {
      case HidSessionPhase.unsupported:
        return const [];
      case HidSessionPhase.idle:
        return [
          FilledButton.icon(
            key: const Key('start-button'),
            onPressed: onStart,
            icon: const Icon(Icons.bluetooth_searching_rounded),
            label: const Text('启动触摸板模式'),
          ),
        ];
      case HidSessionPhase.bluetoothOff:
        return [
          FilledButton.icon(
            key: const Key('start-button'),
            onPressed: onStart,
            icon: const Icon(Icons.bluetooth_rounded),
            label: const Text('开启蓝牙并重试'),
          ),
        ];
      case HidSessionPhase.permissionDenied:
        return [
          Row(
            children: [
              Expanded(
                child: FilledButton(
                  key: const Key('start-button'),
                  onPressed: onStart,
                  child: const Text('重新授权'),
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: OutlinedButton(
                  onPressed: onOpenSettings,
                  child: const Text('应用设置'),
                ),
              ),
            ],
          ),
        ];
      case HidSessionPhase.registering:
        return [OutlinedButton(onPressed: onStop, child: const Text('取消'))];
      case HidSessionPhase.discoverable:
        return [
          OutlinedButton.icon(
            key: const Key('discover-button'),
            onPressed: onDiscover,
            icon: const Icon(Icons.radar_rounded),
            label: const Text('重新开启可发现'),
          ),
          const SizedBox(height: 4),
          TextButton(onPressed: onRetry, child: const Text('连接上次使用的电脑')),
        ];
      case HidSessionPhase.connecting:
        return [OutlinedButton(onPressed: onStop, child: const Text('断开'))];
      case HidSessionPhase.connected:
        return [
          FilledButton.icon(
            key: const Key('enter-control-panel'),
            onPressed: onOpenControls,
            icon: const Icon(Icons.touch_app_rounded),
            label: Text(state.isPrecisionTouchpad ? '进入触摸板操作' : '进入鼠标操作'),
          ),
          const SizedBox(height: 8),
          OutlinedButton.icon(
            onPressed: onStop,
            icon: const Icon(Icons.link_off_rounded),
            label: const Text('断开连接'),
          ),
        ];
      case HidSessionPhase.repairRequired:
        return [
          FilledButton.icon(
            key: const Key('reset-pairing-button'),
            onPressed: onResetPairing,
            icon: const Icon(Icons.bluetooth_connected_rounded),
            label: const Text('解除旧配对并重新配对'),
          ),
          const SizedBox(height: 8),
          TextButton(onPressed: onStop, child: const Text('停止触摸板模式')),
        ];
      case HidSessionPhase.error:
        return [
          FilledButton.icon(
            key: const Key('retry-button'),
            onPressed: onRetry,
            icon: const Icon(Icons.refresh_rounded),
            label: const Text('重试连接'),
          ),
          const SizedBox(height: 8),
          TextButton(onPressed: onStop, child: const Text('停止触摸板模式')),
        ];
    }
  }

  _StatusPresentation _presentation(HidSessionState state) {
    switch (state.phase) {
      case HidSessionPhase.unsupported:
        return _StatusPresentation(
          title: '当前平台不支持',
          description: state.message ?? 'Android 9 或更高版本才支持系统级蓝牙 HID 触摸板。',
          icon: Icons.phonelink_erase_rounded,
          color: const Color(0xFF6B7280),
        );
      case HidSessionPhase.idle:
        return const _StatusPresentation(
          title: '准备就绪',
          description: '启动后，手机会广播为 Windows 精确式触摸板。',
          icon: Icons.bluetooth_rounded,
          color: Color(0xFF126B5B),
        );
      case HidSessionPhase.bluetoothOff:
        return const _StatusPresentation(
          title: '蓝牙未开启',
          description: '请在系统提示中允许开启蓝牙，然后继续连接。',
          icon: Icons.bluetooth_disabled_rounded,
          color: Color(0xFFB15C16),
        );
      case HidSessionPhase.permissionDenied:
        return const _StatusPresentation(
          title: '需要蓝牙权限',
          description: '连接电脑和发送 HID 触摸报告需要“附近设备”权限。',
          icon: Icons.admin_panel_settings_outlined,
          color: Color(0xFFB15C16),
        );
      case HidSessionPhase.registering:
        return const _StatusPresentation(
          title: '正在启动触摸板模式',
          description: '正在注册蓝牙 HID 服务，请稍候。',
          icon: Icons.settings_bluetooth_rounded,
          color: Color(0xFF126B5B),
        );
      case HidSessionPhase.discoverable:
        return const _StatusPresentation(
          title: '等待电脑连接',
          description: '请在电脑的蓝牙设置中搜索手机，并完成配对。',
          icon: Icons.radar_rounded,
          color: Color(0xFF126B5B),
        );
      case HidSessionPhase.connecting:
        return const _StatusPresentation(
          title: '正在连接电脑',
          description: '手机已经配对，正在建立 HID 触摸板连接。',
          icon: Icons.sync_rounded,
          color: Color(0xFF126B5B),
        );
      case HidSessionPhase.connected:
        if (state.isPrecisionTouchpad) {
          return _StatusPresentation(
            title: 'Windows 精确式触摸板已连接',
            description:
                'Windows 原生点击、拖拽、滚动、缩放和三指手势已启用。'
                '可在“蓝牙和设备 > 触摸板”中调整灵敏度和方向。',
            icon: Icons.touch_app_rounded,
            color: const Color(0xFF149665),
          );
        }
        if (state.inputMode == HidInputMode.awaitingHost) {
          return const _StatusPresentation(
            title: '正在等待电脑启用触摸板',
            description: 'Windows 尚未发送精确式触摸板配置请求，请稍候或重新配对。',
            icon: Icons.sync_rounded,
            color: Color(0xFF126B5B),
          );
        }
        return const _StatusPresentation(
          title: '鼠标兼容模式',
          description:
              '电脑未启用 Windows 精确式触摸板，当前使用兼容鼠标报告。'
              'Windows 后续仍可切换，无需重新连接。',
          icon: Icons.mouse_rounded,
          color: Color(0xFFB15C16),
        );
      case HidSessionPhase.repairRequired:
        return _StatusPresentation(
          title: '需要重新配对',
          description: state.message ?? '电脑缓存了旧版 HID 描述符，请解除旧配对后重新添加设备。',
          icon: Icons.bluetooth_connected_rounded,
          color: const Color(0xFFB15C16),
        );
      case HidSessionPhase.error:
        return _StatusPresentation(
          title: '连接遇到问题',
          description: state.message ?? '请检查蓝牙状态后重试。',
          icon: Icons.warning_amber_rounded,
          color: const Color(0xFFB15C16),
        );
    }
  }
}

class _StatusPresentation {
  const _StatusPresentation({
    required this.title,
    required this.description,
    required this.icon,
    required this.color,
  });

  final String title;
  final String description;
  final IconData icon;
  final Color color;
}

class _ConnectionTargetBanner extends StatelessWidget {
  const _ConnectionTargetBanner({required this.deviceName});

  final String? deviceName;

  @override
  Widget build(BuildContext context) {
    final targetName = deviceName?.trim().isNotEmpty == true
        ? deviceName!
        : '手机的蓝牙名称';
    return Container(
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: const Color(0xFFEAF5F0),
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: const Color(0xFFCBE5DA)),
      ),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Icon(
            Icons.bluetooth_connected_rounded,
            color: Color(0xFF126B5B),
            size: 22,
          ),
          const SizedBox(width: 10),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const Text(
                  '在电脑上选择这个蓝牙设备',
                  style: TextStyle(
                    color: Color(0xFF126B5B),
                    fontWeight: FontWeight.w700,
                    fontSize: 13,
                  ),
                ),
                const SizedBox(height: 4),
                Text(
                  targetName,
                  style: const TextStyle(
                    color: Color(0xFF173A32),
                    fontWeight: FontWeight.w700,
                    fontSize: 17,
                  ),
                ),
                const SizedBox(height: 4),
                const Text(
                  '在 Windows“添加设备”列表中选择它，并根据系统提示完成配对。',
                  style: TextStyle(
                    color: Color(0xFF5B6964),
                    height: 1.4,
                    fontSize: 12,
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class _HostPill extends StatelessWidget {
  const _HostPill({required this.name});

  final String name;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      decoration: BoxDecoration(
        color: const Color(0xFFF1F5F3),
        borderRadius: BorderRadius.circular(12),
      ),
      child: Row(
        children: [
          const Icon(Icons.computer_rounded, size: 18),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              name,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(fontWeight: FontWeight.w600),
            ),
          ),
        ],
      ),
    );
  }
}

class _DiscoverableCountdown extends StatelessWidget {
  const _DiscoverableCountdown({required this.seconds});

  final int seconds;

  @override
  Widget build(BuildContext context) {
    final expired = seconds <= 0;
    return Text(
      expired ? '可发现时间已结束，请重新开启。' : '电脑可在 $seconds 秒内发现此手机。',
      style: TextStyle(
        color: expired ? const Color(0xFFB15C16) : const Color(0xFF126B5B),
        fontWeight: FontWeight.w600,
        fontSize: 13,
      ),
    );
  }
}

class _UsageGuide extends StatelessWidget {
  const _UsageGuide();

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(18),
      decoration: BoxDecoration(
        color: const Color(0xFFF8FAF9),
        borderRadius: BorderRadius.circular(20),
        border: Border.all(color: const Color(0xFFDCE7E1)),
      ),
      child: const Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            '连接步骤',
            style: TextStyle(fontWeight: FontWeight.w700, fontSize: 15),
          ),
          SizedBox(height: 12),
          _GuideStep(number: '1', text: '启动触摸板模式，并允许手机在 120 秒内可被发现。'),
          SizedBox(height: 10),
          _GuideStep(number: '2', text: '在 Windows 10/11 的“蓝牙和其他设备”中添加设备。'),
          SizedBox(height: 10),
          _GuideStep(number: '3', text: '选择你的手机并配对，Windows 会自动切换到精确式触摸板模式。'),
          SizedBox(height: 10),
          _GuideStep(number: '!', text: '控制期间请保持 App 在前台；配对时可短暂离开，超过 180 秒会自动断开。'),
        ],
      ),
    );
  }
}

class _GuideStep extends StatelessWidget {
  const _GuideStep({required this.number, required this.text});

  final String number;
  final String text;

  @override
  Widget build(BuildContext context) {
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Container(
          width: 22,
          height: 22,
          alignment: Alignment.center,
          decoration: const BoxDecoration(
            color: Color(0xFFDDEBE5),
            shape: BoxShape.circle,
          ),
          child: Text(
            number,
            style: const TextStyle(
              color: Color(0xFF126B5B),
              fontWeight: FontWeight.w700,
              fontSize: 11,
            ),
          ),
        ),
        const SizedBox(width: 10),
        Expanded(
          child: Text(
            text,
            style: const TextStyle(
              color: Color(0xFF5B6964),
              height: 1.4,
              fontSize: 13,
            ),
          ),
        ),
      ],
    );
  }
}
