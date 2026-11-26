import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_peripherals/hid/hid_session_state.dart';
import 'package:mobile_peripherals/hid/mouse_control_controller.dart';
import 'package:mobile_peripherals/hid/mouse_hid_service.dart';
import 'package:mobile_peripherals/hid/touch_frame.dart';

const _connected = HidSessionState(
  phase: HidSessionPhase.connected,
  hostName: 'Test PC',
  inputMode: HidInputMode.mouseFallback,
);

void main() {
  test('sends exactly one report per pointer sample', () async {
    final service = _FakeService();
    final controller = MouseControlController(service, sensitivity: 1);
    addTearDown(controller.dispose);

    for (var i = 0; i < 8; i++) {
      controller.moveBy(const Offset(2, 0));
    }

    // A 120 Hz touch stream must produce a 120 Hz report stream; the previous
    // timer based throttle collapsed this to ~60 Hz.
    expect(service.moves, hasLength(8));
    expect(service.moves.every((move) => move.dx == 2 && move.dy == 0), isTrue);
  });

  test('applies sensitivity and keeps sub-pixel remainder', () async {
    final service = _FakeService();
    final controller = MouseControlController(service, sensitivity: 1.5);
    addTearDown(controller.dispose);

    controller.moveBy(const Offset(1, 0)); // 1.5 -> report 1, keep 0.5
    controller.moveBy(const Offset(1, 0)); // 2.0 -> report 2

    expect(service.moves, [(dx: 1, dy: 0), (dx: 2, dy: 0)]);
  });

  test('drops movement that does not reach a whole pixel', () async {
    final service = _FakeService();
    final controller = MouseControlController(service, sensitivity: 1);
    addTearDown(controller.dispose);

    controller.moveBy(const Offset(0.4, 0));

    expect(service.moves, isEmpty);
  });

  test('splits oversized deltas instead of clamping movement away', () async {
    final service = _FakeService();
    final controller = MouseControlController(service, sensitivity: 1);
    addTearDown(controller.dispose);

    controller.moveBy(const Offset(300, -300));

    expect(service.moves, [
      (dx: 127, dy: -127),
      (dx: 127, dy: -127),
      (dx: 46, dy: -46),
    ]);
    final total = service.moves.fold<int>(0, (sum, move) => sum + move.dx);
    expect(total, 300);
  });

  test('does not send while the touchpad is disabled', () async {
    final service = _FakeService(initial: const HidSessionState.initial());
    final controller = MouseControlController(service, sensitivity: 1);
    addTearDown(controller.dispose);

    controller.moveBy(const Offset(10, 0));

    expect(service.moves, isEmpty);
  });

  test('tolerates a single failed report but surfaces a failing link', () async {
    final service = _FakeService()..sendResult = false;
    final controller = MouseControlController(service, sensitivity: 1);
    addTearDown(controller.dispose);

    controller.moveBy(const Offset(4, 0));
    controller.moveBy(const Offset(4, 0));
    await pumpEventQueue();
    expect(controller.state.phase, HidSessionPhase.connected);

    controller.moveBy(const Offset(4, 0));
    await pumpEventQueue();
    expect(controller.state.phase, HidSessionPhase.error);
    expect(controller.state.errorCode, 'REPORT_SEND_FAILED');
  });

  test('successful reports reset the failure streak', () async {
    final service = _FakeService()..sendResult = false;
    final controller = MouseControlController(service, sensitivity: 1);
    addTearDown(controller.dispose);

    controller.moveBy(const Offset(4, 0));
    controller.moveBy(const Offset(4, 0));
    service.sendResult = true;
    controller.moveBy(const Offset(4, 0));
    service.sendResult = false;
    controller.moveBy(const Offset(4, 0));
    controller.moveBy(const Offset(4, 0));
    await pumpEventQueue();

    expect(controller.state.phase, HidSessionPhase.connected);
  });
}

class _FakeService implements MouseHidService {
  _FakeService({this.initial = _connected});

  final HidSessionState initial;
  final List<({int dx, int dy})> moves = [];
  bool sendResult = true;

  @override
  HidSessionState get initialState => initial;

  @override
  Stream<HidSessionState> get states => const Stream<HidSessionState>.empty();

  @override
  Future<bool> sendMove(int dx, int dy) async {
    moves.add((dx: dx, dy: dy));
    return sendResult;
  }

  @override
  Future<bool> sendClick() async => true;

  @override
  Future<bool> sendRightClick() async => true;

  @override
  Future<bool> sendTouchFrame(TouchFrame frame) async => true;

  @override
  Future<bool> cancelTouches() async => true;

  @override
  Future<void> startSession() async {}

  @override
  Future<void> requestDiscoverable() async {}

  @override
  Future<void> retryConnection() async {}

  @override
  Future<void> resetKnownHostPairing() async {}

  @override
  Future<void> ensureSession() async {}

  @override
  Future<void> stopSession() async {}

  @override
  Future<void> openAppSettings() async {}

  @override
  Future<void> dispose() async {}
}
