import 'dart:async';

import 'package:flutter/widgets.dart';

import 'hid_session_state.dart';
import 'mouse_hid_service.dart';
import 'touch_frame.dart';

/// Translates touchpad gestures into relative HID mouse reports.
///
/// Movement is forwarded on every pointer sample instead of being throttled to
/// a fixed timer: the phone samples touches at the display refresh rate
/// (120 Hz on modern devices) and a timer cap at ~60 Hz made the host cursor
/// update at half of that rate, which reads as stuttering/dropped frames.
class MouseControlController extends ChangeNotifier {
  MouseControlController(
    this._service, {
    this.sensitivity = 1.5,
    this.touchFrameInterval = const Duration(milliseconds: 8),
  }) : _state = _service.initialState {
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

  static const int maximumReportedContacts = 5;

  final MouseHidService _service;
  final double sensitivity;
  final Duration touchFrameInterval;

  late final StreamSubscription<HidSessionState> _subscription;
  final Stopwatch _scanClock = Stopwatch()..start();
  final Map<int, TouchContact> _activeTouches = <int, TouchContact>{};
  final Map<int, _ReleasedTouch> _releasedTouches = <int, _ReleasedTouch>{};
  final Set<int> _ignoredPointers = <int>{};
  Set<int> _inFlightReleasedIds = <int>{};

  HidSessionState _state;
  double _pendingDx = 0;
  double _pendingDy = 0;
  int _failureStreak = 0;
  Timer? _touchTimer;
  Timer? _backgroundStopTimer;
  bool _clickInFlight = false;
  bool _touchSendInFlight = false;
  bool _touchDirty = false;
  int _releaseEpoch = 0;
  bool _disposed = false;

  HidSessionState get state => _state;

  bool get isTouchpadEnabled => _state.isConnected;

  bool get isPrecisionTouchpad => _state.isPrecisionTouchpad;

  int get activeContactCount => _activeTouches.length;

  int get maximumContacts =>
      _state.maxContacts.clamp(1, maximumReportedContacts).toInt();

  void _handleState(HidSessionState next) {
    if (_disposed) {
      return;
    }

    final precisionModeChanged =
        next.isPrecisionTouchpad != _state.isPrecisionTouchpad;
    _state = next;
    if (next.isConnected) {
      _failureStreak = 0;
    } else {
      _clearPendingMovement();
      _clearTouchTracking();
    }
    if (precisionModeChanged) {
      _clearTouchTracking();
      unawaited(_service.cancelTouches().catchError((Object _) => false));
    }
    notifyListeners();
  }

  void _handleStreamError(Object error, StackTrace stackTrace) {
    _handleState(
      HidSessionState(
        phase: HidSessionPhase.error,
        errorCode: 'EVENT_STREAM_FAILED',
        message: '蓝牙触摸板状态连接失败：$error',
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

  Future<void> resetKnownHostPairing() {
    _clearPendingMovement();
    _releaseAllTouches();
    return _run(_service.resetKnownHostPairing);
  }

  Future<void> stopSession() {
    _clearPendingMovement();
    _releaseAllTouches();
    return _run(_service.stopSession);
  }

  Future<void> openAppSettings() {
    return _run(_service.openAppSettings);
  }

  /// Called for every pointer sample of the drag gesture.
  void moveBy(Offset delta) {
    if (!_state.isMouseFallback ||
        delta.distanceSquared < 0.5625 ||
        delta == Offset.zero) {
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
    if (!_state.isMouseFallback || _clickInFlight) {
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

  void beginTouch(
    int pointer,
    Offset localPosition,
    Size surfaceSize, {
    double pressure = 1,
    double contactDiameterPixels = 14,
  }) {
    if (!isPrecisionTouchpad ||
        _ignoredPointers.contains(pointer) ||
        _activeTouches.containsKey(pointer)) {
      return;
    }
    if (_activeTouches.length >= maximumContacts) {
      _ignoredPointers.add(pointer);
      return;
    }

    if (_releasedTouches.isNotEmpty) {
      // Flush UP contacts before assigning another slot. This keeps every
      // frame at or below the five-contact PTP capability.
      unawaited(_flushTouchFrame());
    }

    if (_activeTouches.isEmpty && _releasedTouches.isEmpty) {
      // Scan Time is relative to the first report after an idle period.
      // Restarting it per gesture avoids handing Windows an arbitrary
      // app-uptime value that can trigger a PTP parser reset.
      _scanClock.reset();
    }

    final contactId = _nextContactId();
    if (contactId == null) {
      _ignoredPointers.add(pointer);
      return;
    }
    _activeTouches[pointer] = _contactAt(
      contactId,
      localPosition,
      surfaceSize,
      pressure: pressure,
      contactDiameterPixels: contactDiameterPixels,
    );
    _markTouchesDirty();
  }

  void updateTouch(
    int pointer,
    Offset localPosition,
    Size surfaceSize, {
    double pressure = 1,
    double contactDiameterPixels = 14,
  }) {
    if (!isPrecisionTouchpad || !_activeTouches.containsKey(pointer)) {
      return;
    }
    final current = _activeTouches[pointer]!;
    _activeTouches[pointer] = _contactAt(
      current.id,
      localPosition,
      surfaceSize,
      pressure: pressure,
      contactDiameterPixels: contactDiameterPixels,
    );
    _markTouchesDirty();
  }

  void endTouch(int pointer) {
    if (_ignoredPointers.remove(pointer)) {
      return;
    }
    final contact = _activeTouches.remove(pointer);
    if (contact == null) {
      return;
    }
    _releasedTouches[contact.id] = _ReleasedTouch(
      contact.copyWith(pressure: 0, width: 0, height: 0, tip: false),
      ++_releaseEpoch,
    );
    _markTouchesDirty();
  }

  void cancelTouch(int pointer) {
    endTouch(pointer);
  }

  void cancelAllTouches() {
    if (!isPrecisionTouchpad && _activeTouches.isEmpty) {
      return;
    }
    _releaseAllTouches();
    _markTouchesDirty();
  }

  void handleLifecycleState(AppLifecycleState lifecycleState) {
    if (lifecycleState == AppLifecycleState.resumed ||
        lifecycleState == AppLifecycleState.inactive) {
      _backgroundStopTimer?.cancel();
      _backgroundStopTimer = null;
      if (lifecycleState == AppLifecycleState.resumed &&
          _state.phase == HidSessionPhase.error) {
        unawaited(_run(_service.ensureSession));
      }
      return;
    }
    if ((lifecycleState == AppLifecycleState.paused ||
            lifecycleState == AppLifecycleState.detached) &&
        _state.isSessionActive) {
      _backgroundStopTimer ??= Timer(const Duration(seconds: 180), () {
        _backgroundStopTimer = null;
        if (_state.isSessionActive) {
          unawaited(stopSession());
        }
      });
    }
  }

  TouchContact _contactAt(
    int contactId,
    Offset localPosition,
    Size surfaceSize, {
    required double pressure,
    required double contactDiameterPixels,
  }) {
    final normalized = TouchpadCoordinateMapper.normalized(
      localPosition,
      surfaceSize.width,
      surfaceSize.height,
    );
    final width = TouchpadCoordinateMapper.contactWidth(
      contactDiameterPixels,
      surfaceSize.shortestSide,
    );
    return TouchContact(
      id: contactId,
      x: normalized.x,
      y: normalized.y,
      pressure: pressure <= 0 ? 1 : pressure,
      width: width,
      height: width,
    );
  }

  int? _nextContactId() {
    final used = <int>{
      ..._activeTouches.values.map((contact) => contact.id),
      ..._releasedTouches.keys.where(
        (id) => !_inFlightReleasedIds.contains(id),
      ),
    };
    for (var id = 0; id < maximumContacts; id++) {
      if (!used.contains(id)) {
        return id;
      }
    }
    return null;
  }

  void _releaseAllTouches() {
    for (final contact in _activeTouches.values) {
      _releasedTouches[contact.id] = _ReleasedTouch(
        contact.copyWith(
          pressure: 0,
          width: 0,
          height: 0,
          tip: false,
          confidence: false,
        ),
        ++_releaseEpoch,
      );
    }
    _activeTouches.clear();
    _ignoredPointers.clear();
  }

  void _markTouchesDirty() {
    if (_disposed) {
      return;
    }
    _touchDirty = true;
    _touchTimer ??= Timer(touchFrameInterval, () {
      _touchTimer = null;
      unawaited(_flushTouchFrame());
    });
  }

  Future<void> _flushTouchFrame() async {
    if (_touchSendInFlight || _disposed) {
      return;
    }
    if (!isPrecisionTouchpad) {
      _touchDirty = false;
      _clearReleasedTouches();
      return;
    }

    final contacts = <TouchContact>[
      ..._activeTouches.values,
      ..._releasedTouches.values.map((released) => released.contact),
    ]..sort((left, right) => left.id.compareTo(right.id));
    final frameContacts = contacts
        .take(maximumContacts)
        .toList(growable: false);
    final sentReleaseEpochs = <int, int>{
      for (final entry in _releasedTouches.entries)
        entry.key: entry.value.epoch,
    };

    _touchDirty = false;
    _touchSendInFlight = true;
    _inFlightReleasedIds = sentReleaseEpochs.keys.toSet();
    try {
      final sent = await _service.sendTouchFrame(
        TouchFrame(
          scanTime: (_scanClock.elapsedMicroseconds ~/ 100) & 0xffff,
          contacts: frameContacts,
          buttonMask: _buttonMaskFor(frameContacts),
        ),
      );
      if (!sent && !_disposed) {
        _handleOperationError('REPORT_SEND_FAILED', '蓝牙触摸报告发送失败，请检查连接后重试。');
        return;
      }
      for (final entry in sentReleaseEpochs.entries) {
        if (_releasedTouches[entry.key]?.epoch == entry.value) {
          _releasedTouches.remove(entry.key);
        }
      }
    } catch (error) {
      if (!_disposed) {
        _handleOperationError('REPORT_SEND_FAILED', '蓝牙触摸报告发送失败：$error');
      }
    } finally {
      _touchSendInFlight = false;
      _inFlightReleasedIds = <int>{};
      if (!_disposed &&
          (_touchDirty || _releasedTouches.isNotEmpty) &&
          isPrecisionTouchpad) {
        _touchTimer ??= Timer(touchFrameInterval, () {
          _touchTimer = null;
          unawaited(_flushTouchFrame());
        });
      }
    }
  }

  int _buttonMaskFor(List<TouchContact> contacts) {
    // Windows derives tap-to-click from Tip Switch transitions. Setting the
    // PTP Button 1 usage here would report every finger as a held mechanical
    // click and turn cursor movement into drag/selection gestures.
    return 0;
  }

  void _clearReleasedTouches() {
    _releasedTouches.clear();
  }

  void _clearTouchTracking() {
    _touchTimer?.cancel();
    _touchTimer = null;
    _activeTouches.clear();
    _releasedTouches.clear();
    _ignoredPointers.clear();
    _inFlightReleasedIds = <int>{};
    _touchDirty = false;
  }

  void _flushMovement() {
    if (!_state.isMouseFallback || _disposed) {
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
      _service.sendMove(dx, dy).then(_handleMoveResult).catchError((
        Object error,
      ) {
        if (!_disposed) {
          _handleOperationError('REPORT_SEND_FAILED', '蓝牙触摸板报告发送失败：$error');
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
      _handleOperationError('PLATFORM_ERROR', '蓝牙触摸板操作失败：$error');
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
        inputMode: _state.inputMode,
        maxContacts: _state.maxContacts,
        supportsHaptics: _state.supportsHaptics,
        buttonPressThreshold: _state.buttonPressThreshold,
        hapticIntensityLevel: _state.hapticIntensityLevel,
      ),
    );
  }

  @override
  void dispose() {
    _disposed = true;
    _backgroundStopTimer?.cancel();
    _backgroundStopTimer = null;
    _clearPendingMovement();
    _clearTouchTracking();
    unawaited(_subscription.cancel());
    unawaited(_service.cancelTouches().catchError((Object _) => false));
    unawaited(_service.stopSession().catchError((Object _) {}));
    unawaited(_service.dispose());
    super.dispose();
  }
}

class _ReleasedTouch {
  const _ReleasedTouch(this.contact, this.epoch);

  final TouchContact contact;
  final int epoch;
}
