import 'dart:math' as math;
import 'dart:ui';

class TouchContact {
  const TouchContact({
    required this.id,
    required this.x,
    required this.y,
    this.pressure = 0,
    this.width = 0.01,
    this.height = 0.01,
    this.tip = true,
    this.confidence = true,
  });

  final int id;
  final double x;
  final double y;
  final double pressure;
  final double width;
  final double height;
  final bool tip;
  final bool confidence;

  TouchContact copyWith({
    double? x,
    double? y,
    double? pressure,
    double? width,
    double? height,
    bool? tip,
    bool? confidence,
  }) {
    return TouchContact(
      id: id,
      x: _normalized(x ?? this.x),
      y: _normalized(y ?? this.y),
      pressure: _normalized(pressure ?? this.pressure),
      width: _normalized(width ?? this.width),
      height: _normalized(height ?? this.height),
      tip: tip ?? this.tip,
      confidence: confidence ?? this.confidence,
    );
  }

  Map<String, Object> toMap() {
    return <String, Object>{
      'id': id,
      'x': _normalized(x),
      'y': _normalized(y),
      'pressure': _normalized(pressure),
      'width': _normalized(width),
      'height': _normalized(height),
      'tip': tip,
      'confidence': confidence,
    };
  }

  static double _normalized(double value) =>
      value.isFinite ? value.clamp(0.0, 1.0).toDouble() : 0.0;
}

class TouchFrame {
  const TouchFrame({
    required this.scanTime,
    required this.contacts,
    this.buttonMask = 0,
  });

  final int scanTime;
  final List<TouchContact> contacts;
  final int buttonMask;

  Map<String, Object> toMap() {
    return <String, Object>{
      'scanTime': scanTime & 0xffff,
      'buttonMask': buttonMask,
      'contacts': contacts.map((contact) => contact.toMap()).toList(),
    };
  }
}

class TouchpadCoordinateMapper {
  const TouchpadCoordinateMapper._();

  static ({double x, double y}) normalized(
    Offset position,
    double width,
    double height,
  ) {
    if (width <= 0 || height <= 0) {
      return (x: 0, y: 0);
    }

    // PTP X/Y follow the displayed panel axes. Keeping portrait coordinates
    // untransposed makes cursor and system gestures follow the finger
    // direction instead of rotating them by 90 degrees.
    return (
      x: (position.dx / width).clamp(0.0, 1.0).toDouble(),
      y: (position.dy / height).clamp(0.0, 1.0).toDouble(),
    );
  }

  static double contactWidth(double widthPixels, double heightPixels) {
    final shortest = math.min(widthPixels, heightPixels);
    if (shortest <= 0) {
      return 0;
    }
    return (14 / shortest).clamp(0.0, 0.2).toDouble();
  }
}
