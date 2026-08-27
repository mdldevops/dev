import 'dart:async';

import 'package:shared_preferences/shared_preferences.dart';

import '../app_settings.dart';
import 'api_service.dart';
import 'device_identity_service.dart';

class DeviceLockSnapshot {
  const DeviceLockSnapshot({
    required this.isLocked,
    required this.message,
  });

  final bool isLocked;
  final String message;
}

class DeviceLockService {
  DeviceLockService._();

  static final DeviceLockService instance = DeviceLockService._();

  Timer? _timer;
  bool _isRefreshing = false;
  final StreamController<DeviceLockSnapshot> _snapshotsController =
      StreamController<DeviceLockSnapshot>.broadcast();

  Stream<DeviceLockSnapshot> get snapshots => _snapshotsController.stream;

  void start({Duration interval = const Duration(seconds: 5)}) {
    if (_timer?.isActive == true) {
      return;
    }
    unawaited(refreshNow());
    _timer = Timer.periodic(interval, (_) {
      unawaited(refreshNow());
    });
  }

  Future<void> refreshNow() async {
    if (_isRefreshing) {
      return;
    }

    _isRefreshing = true;
    try {
      final prefs = await SharedPreferences.getInstance();
      final backgroundEnabled =
          prefs.getBool(AppSettings.backgroundServicesEnabledKey) ?? true;
      final setupMode =
          prefs.getString(AppSettings.setupModeKey) ??
          AppSettings.setupModeServer;
      if (!backgroundEnabled || AppSettings.isStandaloneModeValue(setupMode)) {
        _snapshotsController.add(
          const DeviceLockSnapshot(
            isLocked: false,
            message: 'Device is ready.',
          ),
        );
        return;
      }

      final deviceId = await DeviceIdentityService.getOrCreateDeviceId();
      final status = await ApiService.getDeviceStatus(deviceId);
      if (status == null) {
        return;
      }
      _snapshotsController.add(
        DeviceLockSnapshot(
          isLocked: status.isLocked,
          message: status.message.isEmpty ? 'Device is locked.' : status.message,
        ),
      );
    } finally {
      _isRefreshing = false;
    }
  }

  Future<void> stop() async {
    _timer?.cancel();
    _timer = null;
  }
}
