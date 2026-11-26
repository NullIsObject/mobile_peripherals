import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_peripherals/hid/hid_session_state.dart';
import 'package:mobile_peripherals/hid/touch_frame.dart';

void main() {
  test('landscape coordinates map directly to the fixed long/short axes', () {
    final result = TouchpadCoordinateMapper.normalized(
      const Offset(75, 25),
      100,
      50,
    );

    expect(result.x, 0.75);
    expect(result.y, 0.5);
  });

  test('portrait coordinates keep the displayed axis direction', () {
    final result = TouchpadCoordinateMapper.normalized(
      const Offset(25, 75),
      50,
      100,
    );

    expect(result.x, 0.5);
    expect(result.y, 0.75);
  });

  test('touch contacts clamp values and expose the PTP wire shape', () {
    const contact = TouchContact(
      id: 3,
      x: 1.2,
      y: -1,
      pressure: 0.8,
      width: 0.02,
      height: 0.03,
      tip: false,
    );
    final frame = TouchFrame(
      scanTime: 0x12345,
      buttonMask: 1,
      contacts: const <TouchContact>[contact],
    ).toMap();

    expect(frame['scanTime'], 0x2345);
    expect((frame['contacts'] as List).single['x'], 1.0);
    expect((frame['contacts'] as List).single['y'], 0.0);
    expect((frame['contacts'] as List).single['tip'], false);
  });

  test('session state parses PTP capabilities and defaults safely', () {
    final state = HidSessionState.fromMap(<Object?, Object?>{
      'phase': 'connected',
      'inputMode': 'precisionTouchpad',
      'maxContacts': 5,
      'supportsHaptics': true,
      'buttonPressThreshold': 0.8,
      'hapticIntensityLevel': 4,
    });

    expect(state.isPrecisionTouchpad, isTrue);
    expect(state.maxContacts, 5);
    expect(state.supportsHaptics, isTrue);
    expect(state.buttonPressThreshold, 0.8);
    expect(state.hapticIntensityLevel, 4);
  });
}
