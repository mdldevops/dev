import 'dart:async';

import 'package:shared_preferences/shared_preferences.dart';

import '../app_settings.dart';
import 'api_service.dart';
import 'battery_monitor_service.dart';
import 'device_identity_service.dart';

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
  bool _isSyncing = false;

  void start({Duration interval = const Duration(seconds: 30)}) {
    if (_timer?.isActive == true) {
      return;
    }
    unawaited(syncNow());
    _timer = Timer.periodic(interval, (_) {
      unawaited(syncNow());
    });
  }

  Future<void> syncNow() async {
    if (_isSyncing) {
      return;
    }

    _isSyncing = true;
    try {
      final snapshot = await _buildSnapshot();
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
  }

  Future<DeviceStateSnapshot?> _buildSnapshot() async {
    final prefs = await SharedPreferences.getInstance();
    final backgroundEnabled =
        prefs.getBool(AppSettings.backgroundServicesEnabledKey) ?? true;
    final setupMode =
        prefs.getString(AppSettings.setupModeKey) ?? AppSettings.setupModeServer;
    if (!backgroundEnabled || AppSettings.isStandaloneModeValue(setupMode)) {
      return null;
    }

    final deviceId = await DeviceIdentityService.getOrCreateDeviceId();
    final username = prefs.getString(AppSettings.currentCustomerKey)?.trim();
    final role = prefs.getString(AppSettings.currentCustomerRoleKey)?.trim();
    final normalizedRole = role?.toLowerCase();
    final expiresAtMillis = prefs.getInt(AppSettings.sessionExpiresAtKey);
    final expiresAt = expiresAtMillis == null
        ? null
        : DateTime.fromMillisecondsSinceEpoch(expiresAtMillis);
    final hasSessionExpiry =
        expiresAt != null && expiresAt.isAfter(DateTime.now());
    final isAdminSession = normalizedRole == 'admin';
    final isActiveSession =
        username != null &&
        username.isNotEmpty &&
        (isAdminSession || hasSessionExpiry);
    final remainingSeconds = hasSessionExpiry
        ? expiresAt!.difference(DateTime.now()).inSeconds.clamp(0, 864000)
        : 0;

    return DeviceStateSnapshot(
      deviceId: deviceId,
      remainingSeconds: remainingSeconds,
      isSessionActive: isActiveSession,
      username: username == null || username.isEmpty ? null : username,
      role: role == null || role.isEmpty ? null : role,
      chargerRelayPin: int.tryParse(
        prefs.getString(AppSettings.chargerRelayPinKey) ?? '26',
      ),
    );
  }
}
