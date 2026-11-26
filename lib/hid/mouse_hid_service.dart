import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'hid_session_state.dart';
import 'touch_frame.dart';

abstract interface class MouseHidService {
  HidSessionState get initialState;

  Stream<HidSessionState> get states;

  Future<void> startSession();

  Future<void> requestDiscoverable();

  Future<void> retryConnection();

  Future<void> ensureSession();

  Future<void> resetKnownHostPairing();

  Future<bool> sendMove(int dx, int dy);

  Future<bool> sendClick();

  Future<bool> sendRightClick();

  Future<bool> sendTouchFrame(TouchFrame frame);

  Future<bool> cancelTouches();

  Future<void> stopSession();

  Future<void> openAppSettings();

  Future<void> dispose();
}

MouseHidService createDefaultMouseHidService() {
  if (!kIsWeb && defaultTargetPlatform == TargetPlatform.android) {
    return AndroidMouseHidService();
  }

  if (!kIsWeb && defaultTargetPlatform == TargetPlatform.iOS) {
    return const UnsupportedMouseHidService(
      'iOS 未向普通第三方应用开放系统级蓝牙 HID 设备角色，因此无法把 iPhone 作为系统鼠标使用。',
    );
  }

  return const UnsupportedMouseHidService(
    '当前平台不支持蓝牙 HID 设备模式，请使用 Android 9 或更高版本的手机。',
  );
}

class AndroidMouseHidService implements MouseHidService {
  static const _methodChannel = MethodChannel('mobile_peripherals/hid');
  static const _stateChannel = EventChannel('mobile_peripherals/hid_state');

  @override
  HidSessionState get initialState => const HidSessionState.initial();

  @override
  Stream<HidSessionState> get states async* {
    try {
      await for (final event in _stateChannel.receiveBroadcastStream()) {
        if (event is Map) {
          yield HidSessionState.fromMap(event);
        }
      }
    } catch (error) {
      yield HidSessionState(
        phase: HidSessionPhase.error,
        errorCode: 'EVENT_STREAM_FAILED',
        message: '无法读取蓝牙触摸板状态：$error',
      );
    }
  }

  @override
  Future<void> startSession() async {
    await _methodChannel.invokeMethod<void>('startSession');
  }

  @override
  Future<void> requestDiscoverable() async {
    await _methodChannel.invokeMethod<void>('requestDiscoverable');
  }

  @override
  Future<void> retryConnection() async {
    await _methodChannel.invokeMethod<void>('retryConnection');
  }

  @override
  Future<void> ensureSession() async {
    await _methodChannel.invokeMethod<void>('ensureSession');
  }

  @override
  Future<void> resetKnownHostPairing() async {
    await _methodChannel.invokeMethod<void>('resetPairing');
  }

  @override
  Future<bool> sendMove(int dx, int dy) async {
    return await _methodChannel.invokeMethod<bool>('sendMove', <String, int>{
          'dx': dx,
          'dy': dy,
        }) ??
        false;
  }

  @override
  Future<bool> sendClick() async {
    return await _methodChannel.invokeMethod<bool>('sendClick') ?? false;
  }

  @override
  Future<bool> sendRightClick() async {
    return await _methodChannel.invokeMethod<bool>('sendRightClick') ?? false;
  }

  @override
  Future<bool> sendTouchFrame(TouchFrame frame) async {
    return await _methodChannel.invokeMethod<bool>(
          'sendTouchFrame',
          frame.toMap(),
        ) ??
        false;
  }

  @override
  Future<bool> cancelTouches() async {
    return await _methodChannel.invokeMethod<bool>('cancelTouches') ?? false;
  }

  @override
  Future<void> stopSession() async {
    await _methodChannel.invokeMethod<void>('stopSession');
  }

  @override
  Future<void> openAppSettings() async {
    await _methodChannel.invokeMethod<void>('openAppSettings');
  }

  @override
  Future<void> dispose() async {}
}

class UnsupportedMouseHidService implements MouseHidService {
  const UnsupportedMouseHidService(this.reason);

  final String reason;

  @override
  HidSessionState get initialState => HidSessionState.unsupported(reason);

  @override
  Stream<HidSessionState> get states => const Stream.empty();

  @override
  Future<void> startSession() async {}

  @override
  Future<void> requestDiscoverable() async {}

  @override
  Future<void> retryConnection() async {}

  @override
  Future<void> ensureSession() async {}

  @override
  Future<void> resetKnownHostPairing() async {}

  @override
  Future<bool> sendMove(int dx, int dy) async => false;

  @override
  Future<bool> sendClick() async => false;

  @override
  Future<bool> sendRightClick() async => false;

  @override
  Future<bool> sendTouchFrame(TouchFrame frame) async => false;

  @override
  Future<bool> cancelTouches() async => false;

  @override
  Future<void> stopSession() async {}

  @override
  Future<void> openAppSettings() async {}

  @override
  Future<void> dispose() async {}
}
