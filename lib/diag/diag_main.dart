// Temporary diagnostic entrypoint used to measure the touchpad -> HID report
// pipeline on a real device. Not part of the shipped app.
//
// Run with:
//   flutter run -d <device> -t lib/diag/diag_main.dart
//
// It feeds the real MouseControlController with synthetic pointer deltas at the
// display refresh rate (120 Hz on the test phone), records when reports are
// actually handed to the HID service, and prints a statistical summary.

import 'dart:async';
import 'dart:io';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';

import '../hid/hid_session_state.dart';
import '../hid/mouse_control_controller.dart';
import '../hid/mouse_hid_service.dart';
import '../hid/touch_frame.dart';

const int _runSeconds = 6;

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const SizedBox.shrink());

  final service = _DiagService();
  final controller = MouseControlController(service);
  final recorder = _Recorder(controller, service);

  SchedulerBinding.instance.addTimingsCallback(recorder.onTimings);
  WidgetsBinding.instance.addPostFrameCallback((_) => recorder.start());
}

class _Recorder {
  _Recorder(this.controller, this.service);

  final MouseControlController controller;
  final _DiagService service;
  final Stopwatch clock = Stopwatch()..start();
  final List<int> tickMicros = <int>[];
  final List<double> buildMicros = <double>[];
  final List<double> rasterMicros = <double>[];
  Ticker? _ticker;

  void start() {
    debugPrint('DIAG ticker start');
    _ticker = Ticker(_onTick, debugLabel: 'diag-driver')..start();
    Timer(const Duration(seconds: _runSeconds), _finish);
  }

  void _onTick(Duration _) {
    tickMicros.add(clock.elapsedMicroseconds);
    // ~2 logical px per sample at 120 Hz: a normal, slow finger drag.
    controller.moveBy(const Offset(2, 0));
  }

  void onTimings(List<FrameTiming> timings) {
    for (final timing in timings) {
      buildMicros.add(
        timing.buildDuration.inMicroseconds / 1000.0,
      );
      rasterMicros.add(
        timing.rasterDuration.inMicroseconds / 1000.0,
      );
    }
  }

  Future<void> _finish() async {
    _ticker?.stop();
    await Future<void>.delayed(const Duration(milliseconds: 200));

    final reports = service.moves;
    final intervalsMs = <double>[
      for (var i = 1; i < reports.length; i++)
        (reports[i].micros - reports[i - 1].micros) / 1000.0,
    ]..sort();
    final tickIntervalsMs = <double>[
      for (var i = 1; i < tickMicros.length; i++)
        (tickMicros[i] - tickMicros[i - 1]) / 1000.0,
    ]..sort();
    final totalDx = reports.fold<int>(0, (sum, report) => sum + report.dx);
    final clamped = reports.where((r) => r.dx.abs() >= 127).length;

    debugPrint('DIAG ticks=${tickMicros.length} reports=${reports.length} '
        'runMs=${clock.elapsedMilliseconds}');
    debugPrint('DIAG totalDx=$totalDx expectedDx~${tickMicros.length * 3} '
        '(sensitivity 1.5) clampedReports=$clamped');
    debugPrint('DIAG tick interval ms: ${_summary(tickIntervalsMs)}');
    debugPrint('DIAG report interval ms: ${_summary(intervalsMs)}');
    debugPrint('DIAG gaps>25ms=${_countAbove(intervalsMs, 25)} '
        'gaps>33ms=${_countAbove(intervalsMs, 33)} '
        'gaps>50ms=${_countAbove(intervalsMs, 50)}');
    final build = List<double>.from(buildMicros)..sort();
    final raster = List<double>.from(rasterMicros)..sort();
    debugPrint('DIAG frame build ms: ${_summary(build)}');
    debugPrint('DIAG frame raster ms: ${_summary(raster)}');
    debugPrint('DIAG done');

    controller.dispose();
    await Future<void>.delayed(const Duration(milliseconds: 100));
    exit(0);
  }

  static int _countAbove(List<double> values, double threshold) =>
      values.where((value) => value > threshold).length;

  static String _summary(List<double> sorted) {
    if (sorted.isEmpty) {
      return 'n/a';
    }
    double pick(double q) => sorted[math.min(
          sorted.length - 1,
          (sorted.length * q).floor(),
        )];
    final mean =
        sorted.reduce((a, b) => a + b) / sorted.length;
    return 'n=${sorted.length} '
        'min=${sorted.first.toStringAsFixed(2)} '
        'p50=${pick(0.5).toStringAsFixed(2)} '
        'p90=${pick(0.9).toStringAsFixed(2)} '
        'p99=${pick(0.99).toStringAsFixed(2)} '
        'max=${sorted.last.toStringAsFixed(2)} '
        'mean=${mean.toStringAsFixed(2)}';
  }
}

class _DiagService implements MouseHidService {
  final List<({int micros, int dx, int dy})> moves = [];
  final Stopwatch _clock = Stopwatch()..start();

  static const _connected = HidSessionState(
    phase: HidSessionPhase.connected,
    hostName: 'DIAG-HOST',
    inputMode: HidInputMode.mouseFallback,
  );

  @override
  HidSessionState get initialState => _connected;

  @override
  Stream<HidSessionState> get states => const Stream.empty();

  @override
  Future<bool> sendMove(int dx, int dy) async {
    moves.add((micros: _clock.elapsedMicroseconds, dx: dx, dy: dy));
    return true;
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
