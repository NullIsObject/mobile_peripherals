import 'dart:async';

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_peripherals/hid/hid_session_state.dart';
import 'package:mobile_peripherals/hid/mouse_hid_service.dart';
import 'package:mobile_peripherals/main.dart';

void main() {
  testWidgets('unsupported platforms show a capability explanation', (
    tester,
  ) async {
    final service = FakeMouseHidService(
      const HidSessionState.unsupported('iOS 不支持系统级蓝牙 HID 鼠标。'),
    );

    await _pumpApp(tester, service);

    expect(find.text('当前平台不支持'), findsOneWidget);
    expect(find.text('iOS 不支持系统级蓝牙 HID 鼠标。'), findsOneWidget);
    expect(find.byKey(const Key('start-button')), findsNothing);
    await _disposeApp(tester);
  });

  testWidgets('start button requests a HID session', (tester) async {
    final service = FakeMouseHidService(const HidSessionState.initial());

    await _pumpApp(tester, service);
    await tester.tap(find.byKey(const Key('start-button')));
    await tester.pump();

    expect(service.startCalls, 1);
    await _disposeApp(tester);
  });

  testWidgets('permission denial exposes retry and app settings actions', (
    tester,
  ) async {
    final service = FakeMouseHidService(
      const HidSessionState(
        phase: HidSessionPhase.permissionDenied,
        errorCode: 'PERMISSION_DENIED',
        message: '需要附近设备权限。',
      ),
    );

    await _pumpApp(tester, service);
    expect(find.text('需要蓝牙权限'), findsOneWidget);
    expect(find.text('重新授权'), findsOneWidget);

    await tester.tap(find.text('应用设置'));
    await tester.pump();
    expect(service.openSettingsCalls, 1);
    await _disposeApp(tester);
  });

  testWidgets('discoverable state identifies the phone Bluetooth name', (
    tester,
  ) async {
    final service = FakeMouseHidService(
      HidSessionState(
        phase: HidSessionPhase.discoverable,
        localDeviceName: 'Pixel 9 Pro',
        discoverableUntil: DateTime.now().add(const Duration(seconds: 120)),
      ),
    );

    await _pumpApp(tester, service);
    expect(find.text('在电脑上选择这个蓝牙设备'), findsOneWidget);
    expect(find.text('Pixel 9 Pro'), findsOneWidget);
    await _disposeApp(tester);
  });

  testWidgets('connection opens controls and supports exit and re-entry', (
    tester,
  ) async {
    final service = FakeMouseHidService(_connectedState);

    await _pumpApp(tester, service);
    await tester.pumpAndSettle();
    final touchSurface = find.byKey(const Key('touch-surface'));
    final viewportSize =
        tester.view.physicalSize / tester.view.devicePixelRatio;

    expect(touchSurface, findsOneWidget);
    expect(tester.getSize(touchSurface), viewportSize);
    expect(find.byIcon(Icons.close_rounded), findsOneWidget);
    expect(find.byTooltip('退出鼠标操作'), findsOneWidget);
    expect(find.text('正在控制'), findsNothing);
    expect(find.text('拖动移动光标'), findsNothing);
    expect(find.text('轻触发送左键单击'), findsNothing);
    expect(find.text('退出操作不会断开蓝牙，可从主界面重新进入'), findsNothing);

    await tester.tap(find.byKey(const Key('exit-control-panel')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('enter-control-panel')), findsOneWidget);
    expect(find.text('鼠标已连接'), findsOneWidget);

    await tester.tap(find.byKey(const Key('enter-control-panel')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('touch-surface')), findsOneWidget);
    expect(find.text('鼠标已连接'), findsNothing);
    await _disposeApp(tester);
  });

  testWidgets('drag sends relative movement and does not click', (
    tester,
  ) async {
    final service = FakeMouseHidService(_connectedState);

    await _pumpApp(tester, service);
    await tester.pumpAndSettle();
    final trackpad = find.byKey(const Key('touch-surface'));
    await tester.timedDrag(
      trackpad,
      const Offset(80, 0),
      const Duration(milliseconds: 200),
    );
    await tester.pump(const Duration(milliseconds: 30));

    expect(service.moves, isNotEmpty);
    expect(service.moves.first.dx, greaterThan(0));
    expect(service.moves.first.dy, 0);
    expect(service.clickCalls, 0);
    await _disposeApp(tester);
  });

  testWidgets('tap on the trackpad sends a left click', (tester) async {
    final service = FakeMouseHidService(_connectedState);

    await _pumpApp(tester, service);
    await tester.pumpAndSettle();
    final trackpad = find.byKey(const Key('touch-surface'));
    await tester.tap(trackpad);
    await tester.pump();

    expect(service.clickCalls, 1);
    await _disposeApp(tester);
  });

  testWidgets('two-finger tap sends one right click and no left click', (
    tester,
  ) async {
    final service = FakeMouseHidService(_connectedState);

    await _pumpApp(tester, service);
    await tester.pumpAndSettle();
    final trackpad = find.byKey(const Key('touch-surface'));
    final center = tester.getCenter(trackpad);
    final firstTouch = await tester.createGesture(pointer: 1);
    final secondTouch = await tester.createGesture(pointer: 2);

    await firstTouch.down(center - const Offset(30, 0));
    await secondTouch.down(center + const Offset(30, 0));
    await firstTouch.up();
    await secondTouch.up();
    await tester.pump();

    expect(service.rightClickCalls, 1);
    expect(service.clickCalls, 0);
    await _disposeApp(tester);
  });

  testWidgets('two-finger movement cancels right click and cursor movement', (
    tester,
  ) async {
    final service = FakeMouseHidService(_connectedState);

    await _pumpApp(tester, service);
    await tester.pumpAndSettle();
    final trackpad = find.byKey(const Key('touch-surface'));
    final center = tester.getCenter(trackpad);
    final firstTouch = await tester.createGesture(pointer: 1);
    final secondTouch = await tester.createGesture(pointer: 2);

    await firstTouch.down(center - const Offset(30, 0));
    await secondTouch.down(center + const Offset(30, 0));
    await firstTouch.moveBy(const Offset(80, 0));
    await tester.pump();
    await firstTouch.up();
    await secondTouch.up();
    await tester.pump();

    expect(service.rightClickCalls, 0);
    expect(service.moves, isEmpty);
    await _disposeApp(tester);
  });

  testWidgets('more than two touches do not send a right click', (
    tester,
  ) async {
    final service = FakeMouseHidService(_connectedState);

    await _pumpApp(tester, service);
    await tester.pumpAndSettle();
    final trackpad = find.byKey(const Key('touch-surface'));
    final center = tester.getCenter(trackpad);
    final firstTouch = await tester.createGesture(pointer: 1);
    final secondTouch = await tester.createGesture(pointer: 2);
    final thirdTouch = await tester.createGesture(pointer: 3);

    await firstTouch.down(center - const Offset(30, 0));
    await secondTouch.down(center);
    await thirdTouch.down(center + const Offset(30, 0));
    await firstTouch.up();
    await secondTouch.up();
    await thirdTouch.up();
    await tester.pump();

    expect(service.rightClickCalls, 0);
    expect(service.clickCalls, 0);
    await _disposeApp(tester);
  });

  testWidgets('cancelled two-finger touch does not send a right click', (
    tester,
  ) async {
    final service = FakeMouseHidService(_connectedState);

    await _pumpApp(tester, service);
    await tester.pumpAndSettle();
    final trackpad = find.byKey(const Key('touch-surface'));
    final center = tester.getCenter(trackpad);
    final firstTouch = await tester.createGesture(pointer: 1);
    final secondTouch = await tester.createGesture(pointer: 2);

    await firstTouch.down(center - const Offset(30, 0));
    await secondTouch.down(center + const Offset(30, 0));
    await firstTouch.cancel();
    await secondTouch.cancel();
    await tester.pump();

    expect(service.rightClickCalls, 0);
    expect(service.clickCalls, 0);
    await _disposeApp(tester);
  });

  testWidgets('holding two fingers does not send a right click', (
    tester,
  ) async {
    final service = FakeMouseHidService(_connectedState);

    await _pumpApp(tester, service);
    await tester.pumpAndSettle();
    final trackpad = find.byKey(const Key('touch-surface'));
    final center = tester.getCenter(trackpad);
    final firstTouch = await tester.createGesture(pointer: 1);
    final secondTouch = await tester.createGesture(pointer: 2);
    final holdDuration = kLongPressTimeout + const Duration(milliseconds: 1);

    await firstTouch.down(center - const Offset(30, 0));
    await secondTouch.down(center + const Offset(30, 0));
    await tester.pump(holdDuration);
    await firstTouch.up(timeStamp: holdDuration);
    await secondTouch.up(timeStamp: holdDuration);
    await tester.pump();

    expect(service.rightClickCalls, 0);
    await _disposeApp(tester);
  });

  testWidgets('Android service sends a right click over the method channel', (
    tester,
  ) async {
    const channel = MethodChannel('mobile_peripherals/hid');
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    MethodCall? capturedCall;
    messenger.setMockMethodCallHandler(channel, (call) async {
      capturedCall = call;
      return true;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

    final sent = await AndroidMouseHidService().sendRightClick();

    expect(sent, isTrue);
    expect(capturedCall?.method, 'sendRightClick');
  });

  testWidgets('error state can retry the host connection', (tester) async {
    final service = FakeMouseHidService(
      const HidSessionState(
        phase: HidSessionPhase.error,
        hostName: 'Office PC',
        errorCode: 'HOST_DISCONNECTED',
        message: '电脑已断开连接，可以重试。',
      ),
    );

    await _pumpApp(tester, service);
    await tester.tap(find.byKey(const Key('retry-button')));
    await tester.pump();

    expect(service.retryCalls, 1);
    await _disposeApp(tester);
  });

  testWidgets('leaving the foreground stops an active session', (tester) async {
    final service = FakeMouseHidService(_connectedState);

    await _pumpApp(tester, service);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    await tester.pump();

    expect(service.stopCalls, 1);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await _disposeApp(tester);
  });
}

const _connectedState = HidSessionState(
  phase: HidSessionPhase.connected,
  hostName: 'Office PC',
);

Future<void> _pumpApp(WidgetTester tester, FakeMouseHidService service) async {
  await tester.pumpWidget(MobileMouseApp(hidService: service));
  await tester.pump();
}

Future<void> _disposeApp(WidgetTester tester) async {
  await tester.pumpWidget(const SizedBox.shrink());
  await tester.pump();
}

class FakeMouseHidService implements MouseHidService {
  FakeMouseHidService(this.initial);

  final HidSessionState initial;
  final StreamController<HidSessionState> _states =
      StreamController<HidSessionState>.broadcast(sync: true);
  final List<({int dx, int dy})> moves = [];

  int startCalls = 0;
  int retryCalls = 0;
  int clickCalls = 0;
  int rightClickCalls = 0;
  int stopCalls = 0;
  int openSettingsCalls = 0;
  int discoverCalls = 0;

  @override
  HidSessionState get initialState => initial;

  @override
  Stream<HidSessionState> get states => _states.stream;

  @override
  Future<void> startSession() async {
    startCalls++;
  }

  @override
  Future<void> requestDiscoverable() async {
    discoverCalls++;
  }

  @override
  Future<void> retryConnection() async {
    retryCalls++;
  }

  @override
  Future<bool> sendMove(int dx, int dy) async {
    moves.add((dx: dx, dy: dy));
    return true;
  }

  @override
  Future<bool> sendClick() async {
    clickCalls++;
    return true;
  }

  @override
  Future<bool> sendRightClick() async {
    rightClickCalls++;
    return true;
  }

  @override
  Future<void> stopSession() async {
    stopCalls++;
  }

  @override
  Future<void> openAppSettings() async {
    openSettingsCalls++;
  }

  @override
  Future<void> dispose() async {
    await _states.close();
  }
}
