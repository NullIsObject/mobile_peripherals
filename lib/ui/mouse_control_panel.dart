import 'dart:async';

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../hid/mouse_control_controller.dart';

class MouseControlPanel extends StatefulWidget {
  const MouseControlPanel({super.key, required this.controller});

  final MouseControlController controller;

  @override
  State<MouseControlPanel> createState() => _MouseControlPanelState();
}

class _MouseControlPanelState extends State<MouseControlPanel>
    with WidgetsBindingObserver {
  bool _closeScheduled = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    widget.controller.addListener(_handleControllerChange);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      unawaited(
        SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky),
      );
    });
  }

  void _handleControllerChange() {
    if (!mounted) {
      return;
    }
    setState(() {});
    if (!widget.controller.state.isConnected &&
        !_closeScheduled &&
        Navigator.of(context).canPop()) {
      _closeScheduled = true;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) {
          Navigator.of(context).maybePop();
        }
      });
    }
  }

  @override
  void didChangeMetrics() {
    super.didChangeMetrics();
    widget.controller.cancelAllTouches();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    widget.controller.removeListener(_handleControllerChange);
    widget.controller.cancelAllTouches();
    unawaited(SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge));
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final precisionTouchpad = widget.controller.isPrecisionTouchpad;
    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: SystemUiOverlayStyle.light,
      child: Scaffold(
        backgroundColor: const Color(0xFF0C221D),
        body: Stack(
          fit: StackFit.expand,
          children: [
            Positioned.fill(
              child: MouseTouchSurface(
                enabled: widget.controller.isTouchpadEnabled,
                precisionTouchpad: precisionTouchpad,
                controller: widget.controller,
              ),
            ),
            Positioned(
              top: 0,
              left: 0,
              child: SafeArea(
                right: false,
                bottom: false,
                minimum: const EdgeInsets.only(top: 12, left: 12),
                child: _InputModeBadge(
                  precisionTouchpad: precisionTouchpad,
                  supportsHaptics: widget.controller.state.supportsHaptics,
                ),
              ),
            ),
            Positioned(
              top: 0,
              right: 0,
              child: SafeArea(
                left: false,
                bottom: false,
                minimum: const EdgeInsets.only(top: 12, right: 12),
                child: Semantics(
                  label: '退出触摸板操作',
                  button: true,
                  child: IconButton(
                    key: const Key('exit-control-panel'),
                    tooltip: '退出触摸板操作',
                    onPressed: () => Navigator.of(context).maybePop(),
                    style: IconButton.styleFrom(
                      foregroundColor: Colors.white,
                      backgroundColor: Colors.black.withValues(alpha: 0.24),
                      fixedSize: const Size.square(48),
                      shape: const CircleBorder(),
                    ),
                    icon: const Icon(Icons.close_rounded),
                  ),
                ),
              ),
            ),
            if (precisionTouchpad)
              const Positioned(
                left: 20,
                right: 20,
                bottom: 20,
                child: SafeArea(top: false, child: _PrecisionTouchpadHint()),
              ),
          ],
        ),
      ),
    );
  }
}

class _InputModeBadge extends StatelessWidget {
  const _InputModeBadge({
    required this.precisionTouchpad,
    required this.supportsHaptics,
  });

  final bool precisionTouchpad;
  final bool supportsHaptics;

  @override
  Widget build(BuildContext context) {
    return Container(
      key: const Key('input-mode-badge'),
      padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 7),
      decoration: BoxDecoration(
        color: Colors.black.withValues(alpha: 0.3),
        borderRadius: BorderRadius.circular(20),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(
            precisionTouchpad ? Icons.touch_app_rounded : Icons.mouse_rounded,
            color: Colors.white,
            size: 16,
          ),
          const SizedBox(width: 6),
          Text(
            precisionTouchpad ? 'Windows 精确式触摸板' : '鼠标兼容模式',
            style: const TextStyle(
              color: Colors.white,
              fontSize: 12,
              fontWeight: FontWeight.w600,
            ),
          ),
          if (precisionTouchpad && supportsHaptics) ...[
            const SizedBox(width: 5),
            const Icon(
              Icons.vibration_rounded,
              color: Colors.white70,
              size: 14,
            ),
          ],
        ],
      ),
    );
  }
}

class _PrecisionTouchpadHint extends StatelessWidget {
  const _PrecisionTouchpadHint();

  @override
  Widget build(BuildContext context) {
    return IgnorePointer(
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
        decoration: BoxDecoration(
          color: const Color(0xCC0C221D),
          borderRadius: BorderRadius.circular(14),
          border: Border.all(color: const Color(0x3375D6B5)),
        ),
        child: const Text(
          '单指移动、双指滚动缩放和三指手势均由 Windows 原生识别。',
          textAlign: TextAlign.center,
          style: TextStyle(
            color: Color(0xFFD8F3E6),
            fontSize: 12,
            height: 1.35,
          ),
        ),
      ),
    );
  }
}

class MouseTouchSurface extends StatefulWidget {
  const MouseTouchSurface({
    super.key,
    required this.enabled,
    required this.precisionTouchpad,
    required this.controller,
  });

  final bool enabled;
  final bool precisionTouchpad;
  final MouseControlController controller;

  @override
  State<MouseTouchSurface> createState() => _MouseTouchSurfaceState();
}

class _MouseTouchSurfaceState extends State<MouseTouchSurface> {
  final Map<int, _TouchContact> _touches = <int, _TouchContact>{};

  Duration? _firstTouchTime;
  bool _multiTouchSequence = false;
  bool _rightClickCandidate = false;
  bool _pointerLiftedDuringSequence = false;

  Size get _surfaceSize => context.size ?? Size.zero;

  void _handlePointerDown(PointerDownEvent event) {
    if (!widget.enabled || event.kind != PointerDeviceKind.touch) {
      return;
    }
    if (widget.precisionTouchpad) {
      widget.controller.beginTouch(
        event.pointer,
        event.localPosition,
        _surfaceSize,
        pressure: _normalizedPressure(event),
        contactDiameterPixels: _contactDiameter(event),
      );
      return;
    }

    if (_touches.isEmpty) {
      _resetTouchSequence();
      _firstTouchTime = event.timeStamp;
    } else if (_pointerLiftedDuringSequence) {
      _rightClickCandidate = false;
    }

    _touches[event.pointer] = _TouchContact(event.localPosition);
    if (_touches.length == 2) {
      _multiTouchSequence = true;
      _rightClickCandidate = !_touches.values.any(
        (contact) => contact.movedBeyondSlop,
      );
    } else if (_touches.length > 2) {
      _multiTouchSequence = true;
      _rightClickCandidate = false;
    }
  }

  void _handlePointerMove(PointerMoveEvent event) {
    if (widget.precisionTouchpad) {
      widget.controller.updateTouch(
        event.pointer,
        event.localPosition,
        _surfaceSize,
        pressure: _normalizedPressure(event),
        contactDiameterPixels: _contactDiameter(event),
      );
      return;
    }

    final contact = _touches[event.pointer];
    if (contact == null) {
      return;
    }
    if ((event.localPosition - contact.start).distance > kTouchSlop) {
      contact.movedBeyondSlop = true;
      if (_multiTouchSequence) {
        _rightClickCandidate = false;
      }
    }
  }

  void _handlePointerUp(PointerUpEvent event) {
    if (widget.precisionTouchpad) {
      widget.controller.endTouch(event.pointer);
      return;
    }
    if (!_touches.containsKey(event.pointer)) {
      return;
    }
    _touches.remove(event.pointer);
    if (_touches.isNotEmpty) {
      _pointerLiftedDuringSequence = true;
      return;
    }

    final firstTouchTime = _firstTouchTime;
    final shouldRightClick =
        widget.enabled &&
        _rightClickCandidate &&
        firstTouchTime != null &&
        event.timeStamp - firstTouchTime <= kLongPressTimeout;
    _resetTouchSequence();
    if (shouldRightClick) {
      widget.controller.rightClick();
    }
  }

  void _handlePointerCancel(PointerCancelEvent event) {
    if (widget.precisionTouchpad) {
      widget.controller.cancelTouch(event.pointer);
      return;
    }
    if (_touches.remove(event.pointer) == null) {
      return;
    }
    _rightClickCandidate = false;
    if (_touches.isEmpty) {
      _resetTouchSequence();
    }
  }

  void _handlePanUpdate(DragUpdateDetails details) {
    if (!widget.enabled || widget.precisionTouchpad || _multiTouchSequence) {
      return;
    }
    widget.controller.moveBy(details.delta);
  }

  void _handleTap() {
    if (!widget.enabled || widget.precisionTouchpad || _multiTouchSequence) {
      return;
    }
    widget.controller.click();
  }

  void _resetTouchSequence() {
    _touches.clear();
    _firstTouchTime = null;
    _multiTouchSequence = false;
    _rightClickCandidate = false;
    _pointerLiftedDuringSequence = false;
  }

  double _normalizedPressure(PointerEvent event) {
    final range = event.pressureMax - event.pressureMin;
    if (range > 0) {
      return ((event.pressure - event.pressureMin) / range)
          .clamp(0.0, 1.0)
          .toDouble();
    }
    return event.pressure > 0 ? event.pressure : 1;
  }

  double _contactDiameter(PointerEvent event) {
    final diameter = event.radiusMajor + event.radiusMinor;
    return diameter > 2 ? diameter : 14;
  }

  @override
  Widget build(BuildContext context) {
    if (widget.precisionTouchpad) {
      return Semantics(
        label: 'Windows 精确式触摸板',
        hint: '多指接触由 Windows 原生处理',
        child: Listener(
          behavior: HitTestBehavior.opaque,
          onPointerDown: _handlePointerDown,
          onPointerMove: _handlePointerMove,
          onPointerUp: _handlePointerUp,
          onPointerCancel: _handlePointerCancel,
          child: const ColoredBox(
            key: Key('touch-surface'),
            color: Color(0xFF173A32),
            child: CustomPaint(painter: _DotGridPainter()),
          ),
        ),
      );
    }

    return Semantics(
      label: '蓝牙鼠标触控板',
      hint: '单指拖动移动光标，单指轻触单击，双指轻触右键',
      child: Listener(
        behavior: HitTestBehavior.opaque,
        onPointerDown: _handlePointerDown,
        onPointerMove: _handlePointerMove,
        onPointerUp: _handlePointerUp,
        onPointerCancel: _handlePointerCancel,
        child: GestureDetector(
          key: const Key('touch-surface'),
          behavior: HitTestBehavior.opaque,
          onPanUpdate: widget.enabled ? _handlePanUpdate : null,
          onTap: widget.enabled ? _handleTap : null,
          child: const ColoredBox(
            color: Color(0xFF173A32),
            child: CustomPaint(painter: _DotGridPainter()),
          ),
        ),
      ),
    );
  }
}

class _TouchContact {
  _TouchContact(this.start);

  final Offset start;
  bool movedBeyondSlop = false;
}

class _DotGridPainter extends CustomPainter {
  const _DotGridPainter();

  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint()..color = Colors.white.withValues(alpha: 0.06);
    const spacing = 28.0;
    for (var x = spacing / 2; x < size.width; x += spacing) {
      for (var y = spacing / 2; y < size.height; y += spacing) {
        canvas.drawCircle(Offset(x, y), 1.2, paint);
      }
    }
  }

  @override
  bool shouldRepaint(covariant CustomPainter oldDelegate) => false;
}
