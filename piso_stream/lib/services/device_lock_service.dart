import 'dart:async';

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

  void start({
    required Duration interval,
    required void Function(DeviceLockSnapshot snapshot) onChanged,
  }) {
    _timer?.cancel();
    unawaited(refreshNow(onChanged: onChanged));
    _timer = Timer.periodic(interval, (_) {
      unawaited(refreshNow(onChanged: onChanged));
    });
  }

  Future<void> refreshNow({
    required void Function(DeviceLockSnapshot snapshot) onChanged,
  }) async {
    if (_isRefreshing) {
      return;
    }

    _isRefreshing = true;
    try {
      final deviceId = await DeviceIdentityService.getOrCreateDeviceId();
      final status = await ApiService.getDeviceStatus(deviceId);
      if (status == null) {
        return;
      }
      onChanged(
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
