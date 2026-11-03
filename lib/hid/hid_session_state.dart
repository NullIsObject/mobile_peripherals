enum HidSessionPhase {
  unsupported,
  idle,
  bluetoothOff,
  permissionDenied,
  registering,
  discoverable,
  connecting,
  connected,
  error,
}

class HidSessionState {
  const HidSessionState({
    required this.phase,
    this.hostName,
    this.localDeviceName,
    this.errorCode,
    this.message,
    this.discoverableUntil,
  });

  const HidSessionState.initial()
    : phase = HidSessionPhase.idle,
      hostName = null,
      localDeviceName = null,
      errorCode = null,
      message = null,
      discoverableUntil = null;

  const HidSessionState.unsupported(String reason)
    : phase = HidSessionPhase.unsupported,
      hostName = null,
      localDeviceName = null,
      errorCode = 'UNSUPPORTED_PLATFORM',
      message = reason,
      discoverableUntil = null;

  factory HidSessionState.fromMap(Map<Object?, Object?> map) {
    final rawPhase = map['phase'] as String?;
    final phase = HidSessionPhase.values.firstWhere(
      (candidate) => candidate.name == rawPhase,
      orElse: () => HidSessionPhase.error,
    );
    final untilMs = (map['discoverableUntilEpochMs'] as num?)?.toInt();

    return HidSessionState(
      phase: phase,
      hostName: map['hostName'] as String?,
      localDeviceName: map['localDeviceName'] as String?,
      errorCode: map['errorCode'] as String?,
      message: map['message'] as String?,
      discoverableUntil: untilMs == null
          ? null
          : DateTime.fromMillisecondsSinceEpoch(untilMs),
    );
  }

  final HidSessionPhase phase;
  final String? hostName;
  final String? localDeviceName;
  final String? errorCode;
  final String? message;
  final DateTime? discoverableUntil;

  bool get isConnected => phase == HidSessionPhase.connected;

  bool get isBusy =>
      phase == HidSessionPhase.registering ||
      phase == HidSessionPhase.connecting;

  bool get isSessionActive =>
      phase == HidSessionPhase.registering ||
      phase == HidSessionPhase.discoverable ||
      phase == HidSessionPhase.connecting ||
      phase == HidSessionPhase.connected ||
      phase == HidSessionPhase.error;
}
