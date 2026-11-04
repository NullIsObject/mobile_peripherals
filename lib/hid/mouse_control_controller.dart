import 'dart:async';

import 'package:flutter/widgets.dart';

import 'hid_session_state.dart';
import 'mouse_hid_service.dart';

/// Translates touchpad gestures into relative HID mouse reports.
///
/// Movement is forwarded on every pointer sample instead of being throttled to
/// a fixed timer: the phone samples touches at the display refresh rate
/// (120 Hz on modern devices) and a timer cap at ~60 Hz made the host cursor
/// update at half of that rate, which reads as stuttering/dropped frames.
class MouseControlController extends ChangeNotifier {
  MouseControlController(this._service, {this.sensitivity = 1.5})
    : _state = _service.initialState {
    _subscription = _service.states.listen(
      _handleState,
      onError: _handleStreamError,
    );
  }

  /// A HID relative axis is a signed 8-bit field.
  static const int _maxReportDelta = 127;

  /// A single dropped report is not worth tearing the session down; a run of
  /// failures means the link is gone.
  static const int _failureStreakLimit = 3;

  final MouseHidService _service;
  final double sensitivity;

  late final StreamSubscription<HidSessionState> _subscription;
  HidSessionState _state;
  double _pendingDx = 0;
  double _pendingDy = 0;
  int _failureStreak = 0;
  bool _clickInFlight = false;
  bool _disposed = false;

  HidSessionState get state => _state;

  bool get isTouchpadEnabled => _state.isConnected;

  void _handleState(HidSessionState next) {
    if (_disposed) {
      return;
    }

    _state = next;
    if (next.isConnected) {
      _failureStreak = 0;
    } else {
      _clearPendingMovement();
    }
    notifyListeners();
  }

  void _handleStreamError(Object error, StackTrace stackTrace) {
    _handleState(
      HidSessionState(
        phase: HidSessionPhase.error,
        errorCode: 'EVENT_STREAM_FAILED',
        message: '蓝牙鼠标状态连接失败：$error',
      ),
    );
  }

  Future<void> startSession() {
    return _run(_service.startSession);
  }

  Future<void> requestDiscoverable() {
    return _run(_service.requestDiscoverable);
  }

  Future<void> retryConnection() {
    return _run(_service.retryConnection);
  }

  Future<void> stopSession() {
    _clearPendingMovement();
    return _run(_service.stopSession);
  }

  Future<void> openAppSettings() {
    return _run(_service.openAppSettings);
  }

  /// Called for every pointer sample of the drag gesture.
  void moveBy(Offset delta) {
    if (!isTouchpadEnabled || delta == Offset.zero) {
      return;
    }

    _pendingDx += delta.dx * sensitivity;
    _pendingDy += delta.dy * sensitivity;
    _flushMovement();
  }

  Future<void> click() {
    return _sendButtonClick(_service.sendClick, 'CLICK_FAILED', '发送单击失败');
  }

  Future<void> rightClick() {
    return _sendButtonClick(
      _service.sendRightClick,
      'RIGHT_CLICK_FAILED',
      '发送右键单击失败',
    );
  }

  Future<void> _sendButtonClick(
    Future<bool> Function() send,
    String errorCode,
    String errorMessage,
  ) async {
    if (!isTouchpadEnabled || _clickInFlight) {
      return;
    }

    _clickInFlight = true;
    try {
      await send();
    } catch (error) {
      _handleOperationError(errorCode, '$errorMessage：$error');
    } finally {
      _clickInFlight = false;
    }
  }

  void handleLifecycleState(AppLifecycleState lifecycleState) {
    if ((lifecycleState == AppLifecycleState.paused ||
            lifecycleState == AppLifecycleState.detached) &&
        _state.isSessionActive) {
      unawaited(stopSession());
    }
  }

  /// Sends everything accumulated so far, splitting oversized deltas into
  /// several reports so no movement is silently clamped away.
  void _flushMovement() {
    if (_disposed) {
      return;
    }
    if (!isTouchpadEnabled) {
      _clearPendingMovement();
      return;
    }

    var dx = _pendingDx.truncate();
    var dy = _pendingDy.truncate();
    _pendingDx -= dx;
    _pendingDy -= dy;

    while (dx != 0 || dy != 0) {
      final stepX = dx.clamp(-_maxReportDelta, _maxReportDelta).toInt();
      final stepY = dy.clamp(-_maxReportDelta, _maxReportDelta).toInt();
      if (stepX == 0 && stepY == 0) {
        break;
      }
      dx -= stepX;
      dy -= stepY;
      _dispatchMove(stepX, stepY);
    }
  }

  void _dispatchMove(int dx, int dy) {
    unawaited(
      _service
          .sendMove(dx, dy)
          .then(_handleMoveResult)
          .catchError((Object error) {
            if (!_disposed) {
              _handleOperationError('REPORT_SEND_FAILED', '蓝牙鼠标报告发送失败：$error');
            }
          }),
    );
  }

  void _handleMoveResult(bool sent) {
    if (_disposed) {
      return;
    }
    if (sent) {
      _failureStreak = 0;
      return;
    }
    _failureStreak++;
    if (_failureStreak >= _failureStreakLimit) {
      _failureStreak = 0;
      _handleOperationError('REPORT_SEND_FAILED', '蓝牙鼠标报告发送失败，请检查连接后重试。');
    }
  }

  void _clearPendingMovement() {
    _pendingDx = 0;
    _pendingDy = 0;
    _failureStreak = 0;
  }

  Future<void> _run(Future<void> Function() operation) async {
    try {
      await operation();
    } catch (error) {
      _handleOperationError('PLATFORM_ERROR', '蓝牙鼠标操作失败：$error');
    }
  }

  void _handleOperationError(String code, String message) {
    _handleState(
      HidSessionState(
        phase: HidSessionPhase.error,
        hostName: _state.hostName,
        localDeviceName: _state.localDeviceName,
        errorCode: code,
        message: message,
        discoverableUntil: _state.discoverableUntil,
      ),
    );
  }

  @override
  void dispose() {
    _disposed = true;
    _clearPendingMovement();
    unawaited(_subscription.cancel());
    unawaited(_service.stopSession().catchError((Object _) {}));
    unawaited(_service.dispose());
    super.dispose();
  }
}
