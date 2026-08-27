import 'dart:async';

import 'api_service.dart';
import 'battery_monitor_service.dart';

class DeviceStateSnapshot {
  const DeviceStateSnapshot({
    required this.deviceId,
    required this.remainingSeconds,
    required this.isSessionActive,
    this.username,
    this.role,
    this.chargerRelayPin,
  });

  final String deviceId;
  final int remainingSeconds;
  final bool isSessionActive;
  final String? username;
  final String? role;
  final int? chargerRelayPin;
}

class DeviceStateSyncService {
  DeviceStateSyncService._();

  static final DeviceStateSyncService instance = DeviceStateSyncService._();

  Timer? _timer;
  Future<DeviceStateSnapshot?> Function()? _snapshotProvider;
  bool _isSyncing = false;

  void start({
    required Duration interval,
    required Future<DeviceStateSnapshot?> Function() snapshotProvider,
  }) {
    _snapshotProvider = snapshotProvider;
    _timer?.cancel();
    unawaited(syncNow());
    _timer = Timer.periodic(interval, (_) {
      unawaited(syncNow());
    });
  }

  Future<void> syncNow() async {
    if (_isSyncing) {
      return;
    }

    final provider = _snapshotProvider;
    if (provider == null) {
      return;
    }

    _isSyncing = true;
    try {
      final snapshot = await provider();
      if (snapshot == null || snapshot.deviceId.isEmpty) {
        return;
      }

      await BatteryMonitorService.instance.checkNow();
      final batteryLevel = BatteryMonitorService.instance.currentBatteryLevel;
      await ApiService.updateDeviceState(
        deviceId: snapshot.deviceId,
        status: 'online',
        remainingSeconds: snapshot.remainingSeconds,
        isSessionActive: snapshot.isSessionActive,
        username: snapshot.username,
        role: snapshot.role,
        batteryLevel: batteryLevel,
        chargerRelayPin: snapshot.chargerRelayPin,
      );
    } finally {
      _isSyncing = false;
    }
  }

  Future<void> stop() async {
    _timer?.cancel();
    _timer = null;
    _snapshotProvider = null;
  }
}
