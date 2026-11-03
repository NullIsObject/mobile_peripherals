import 'dart:async';

import 'package:flutter/widgets.dart';

import 'hid_session_state.dart';
import 'mouse_hid_service.dart';

class MouseControlController extends ChangeNotifier {
  MouseControlController(
    this._service, {
    this.sensitivity = 1.5,
    this.moveInterval = const Duration(milliseconds: 16),
  }) : _state = _service.initialState {
    _subscription = _service.states.listen(
      _handleState,
      onError: _handleStreamError,
    );
  }

  final MouseHidService _service;
  final double sensitivity;
  final Duration moveInterval;

  late final StreamSubscription<HidSessionState> _subscription;
  HidSessionState _state;
  double _pendingDx = 0;
  double _pendingDy = 0;
  DateTime _lastMoveSent = DateTime.fromMillisecondsSinceEpoch(0);
  Timer? _moveTimer;
  bool _clickInFlight = false;
  bool _disposed = false;

  HidSessionState get state => _state;

  bool get isTouchpadEnabled => _state.isConnected;

  void _handleState(HidSessionState next) {
    if (_disposed) {
      return;
    }

    _state = next;
    if (!next.isConnected) {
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

  void moveBy(Offset delta) {
    if (!isTouchpadEnabled || delta == Offset.zero) {
      return;
    }

    _pendingDx += delta.dx * sensitivity;
    _pendingDy += delta.dy * sensitivity;

    final elapsed = DateTime.now().difference(_lastMoveSent);
    if (elapsed >= moveInterval) {
      _flushMovement();
    } else {
      _moveTimer ??= Timer(moveInterval - elapsed, _flushMovement);
    }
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

  void _flushMovement() {
    _moveTimer?.cancel();
    _moveTimer = null;
    if (!isTouchpadEnabled || _disposed) {
      _clearPendingMovement();
      return;
    }

    var dx = _pendingDx.truncate();
    var dy = _pendingDy.truncate();
    _pendingDx -= dx;
    _pendingDy -= dy;

    if (dx == 0 && dy == 0) {
      _scheduleRemainingMovement();
      return;
    }

    final sentDx = dx.clamp(-127, 127);
    final sentDy = dy.clamp(-127, 127);
    dx -= sentDx;
    dy -= sentDy;
    _pendingDx += dx;
    _pendingDy += dy;
    _lastMoveSent = DateTime.now();

    unawaited(
      _service
          .sendMove(sentDx, sentDy)
          .then((sent) {
            if (!sent && !_disposed) {
              _handleOperationError(
                'REPORT_SEND_FAILED',
                '蓝牙鼠标报告发送失败，请检查连接后重试。',
              );
            }
          })
          .catchError((Object error) {
            if (!_disposed) {
              _handleOperationError('REPORT_SEND_FAILED', '蓝牙鼠标报告发送失败：$error');
            }
          }),
    );
    _scheduleRemainingMovement();
  }

  void _scheduleRemainingMovement() {
    if (_moveTimer != null || (_pendingDx.abs() < 1 && _pendingDy.abs() < 1)) {
      return;
    }
    _moveTimer = Timer(moveInterval, _flushMovement);
  }

  void _clearPendingMovement() {
    _moveTimer?.cancel();
    _moveTimer = null;
    _pendingDx = 0;
    _pendingDy = 0;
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
