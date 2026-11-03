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

class _MouseControlPanelState extends State<MouseControlPanel> {
  bool _closeScheduled = false;

  @override
  void initState() {
    super.initState();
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
  void dispose() {
    widget.controller.removeListener(_handleControllerChange);
    unawaited(SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge));
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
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
                onMove: widget.controller.moveBy,
                onTap: widget.controller.click,
                onRightClick: widget.controller.rightClick,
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
                  label: '退出鼠标操作',
                  button: true,
                  child: IconButton(
                    key: const Key('exit-control-panel'),
                    tooltip: '退出鼠标操作',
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
          ],
        ),
      ),
    );
  }
}

class MouseTouchSurface extends StatefulWidget {
  const MouseTouchSurface({
    super.key,
    required this.enabled,
    required this.onMove,
    required this.onTap,
    required this.onRightClick,
  });

  final bool enabled;
  final ValueChanged<Offset> onMove;
  final VoidCallback onTap;
  final VoidCallback onRightClick;

  @override
  State<MouseTouchSurface> createState() => _MouseTouchSurfaceState();
}

class _MouseTouchSurfaceState extends State<MouseTouchSurface> {
  final Map<int, _TouchContact> _touches = <int, _TouchContact>{};

  Duration? _firstTouchTime;
  bool _multiTouchSequence = false;
  bool _rightClickCandidate = false;
  bool _pointerLiftedDuringSequence = false;

  void _handlePointerDown(PointerDownEvent event) {
    if (!widget.enabled || event.kind != PointerDeviceKind.touch) {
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
      widget.onRightClick();
    }
  }

  void _handlePointerCancel(PointerCancelEvent event) {
    if (_touches.remove(event.pointer) == null) {
      return;
    }
    _rightClickCandidate = false;
    if (_touches.isEmpty) {
      _resetTouchSequence();
    }
  }

  void _handlePanUpdate(DragUpdateDetails details) {
    if (!widget.enabled || _multiTouchSequence) {
      return;
    }
    widget.onMove(details.delta);
  }

  void _handleTap() {
    if (!widget.enabled || _multiTouchSequence) {
      return;
    }
    widget.onTap();
  }

  void _resetTouchSequence() {
    _touches.clear();
    _firstTouchTime = null;
    _multiTouchSequence = false;
    _rightClickCandidate = false;
    _pointerLiftedDuringSequence = false;
  }

  @override
  Widget build(BuildContext context) {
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
