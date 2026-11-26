enum HidSessionPhase {
  unsupported,
  idle,
  bluetoothOff,
  permissionDenied,
  registering,
  discoverable,
  connecting,
  connected,
  repairRequired,
  error,
}

enum HidInputMode { awaitingHost, mouseFallback, precisionTouchpad }

class HidSessionState {
  const HidSessionState({
    required this.phase,
    this.hostName,
    this.localDeviceName,
    this.errorCode,
    this.message,
    this.discoverableUntil,
    this.inputMode = HidInputMode.awaitingHost,
    this.maxContacts = 5,
    this.supportsHaptics = false,
    this.buttonPressThreshold = 0.65,
    this.hapticIntensityLevel = 2,
  });

  const HidSessionState.initial()
    : phase = HidSessionPhase.idle,
      hostName = null,
      localDeviceName = null,
      errorCode = null,
      message = null,
      discoverableUntil = null,
      inputMode = HidInputMode.awaitingHost,
      maxContacts = 5,
      supportsHaptics = false,
      buttonPressThreshold = 0.65,
      hapticIntensityLevel = 2;

  const HidSessionState.unsupported(String reason)
    : phase = HidSessionPhase.unsupported,
      hostName = null,
      localDeviceName = null,
      errorCode = 'UNSUPPORTED_PLATFORM',
      message = reason,
      discoverableUntil = null,
      inputMode = HidInputMode.awaitingHost,
      maxContacts = 5,
      supportsHaptics = false,
      buttonPressThreshold = 0.65,
      hapticIntensityLevel = 2;

  factory HidSessionState.fromMap(Map<Object?, Object?> map) {
    final rawPhase = map['phase'] as String?;
    final phase = HidSessionPhase.values.firstWhere(
      (candidate) => candidate.name == rawPhase,
      orElse: () => HidSessionPhase.error,
    );
    final untilMs = (map['discoverableUntilEpochMs'] as num?)?.toInt();
    final rawInputMode = map['inputMode'] as String?;
    final inputMode = HidInputMode.values.firstWhere(
      (candidate) => candidate.name == rawInputMode,
      orElse: () => HidInputMode.awaitingHost,
    );

    return HidSessionState(
      phase: phase,
      hostName: map['hostName'] as String?,
      localDeviceName: map['localDeviceName'] as String?,
      errorCode: map['errorCode'] as String?,
      message: map['message'] as String?,
      discoverableUntil: untilMs == null
          ? null
          : DateTime.fromMillisecondsSinceEpoch(untilMs),
      inputMode: inputMode,
      maxContacts: (map['maxContacts'] as num?)?.toInt() ?? 5,
      supportsHaptics: map['supportsHaptics'] as bool? ?? false,
      buttonPressThreshold:
          (map['buttonPressThreshold'] as num?)?.toDouble() ?? 0.65,
      hapticIntensityLevel: (map['hapticIntensityLevel'] as num?)?.toInt() ?? 2,
    );
  }

  final HidSessionPhase phase;
  final String? hostName;
  final String? localDeviceName;
  final String? errorCode;
  final String? message;
  final DateTime? discoverableUntil;
  final HidInputMode inputMode;
  final int maxContacts;
  final bool supportsHaptics;
  final double buttonPressThreshold;
  final int hapticIntensityLevel;

  bool get isConnected => phase == HidSessionPhase.connected;

  bool get isPrecisionTouchpad =>
      isConnected && inputMode == HidInputMode.precisionTouchpad;

  bool get isAwaitingHost =>
      isConnected && inputMode == HidInputMode.awaitingHost;

  bool get isMouseFallback =>
      isConnected && inputMode == HidInputMode.mouseFallback;

  bool get isBusy =>
      phase == HidSessionPhase.registering ||
      phase == HidSessionPhase.connecting;

  bool get isSessionActive =>
      phase == HidSessionPhase.registering ||
      phase == HidSessionPhase.discoverable ||
      phase == HidSessionPhase.connecting ||
      phase == HidSessionPhase.connected ||
      phase == HidSessionPhase.repairRequired ||
      phase == HidSessionPhase.error;
}
