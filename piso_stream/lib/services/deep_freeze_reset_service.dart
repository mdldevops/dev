import 'dart:async';

import 'package:flutter/services.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../app_settings.dart';
import 'customer_account_service.dart';

class DeepFreezeResetService {
  DeepFreezeResetService._();

  static final DeepFreezeResetService instance = DeepFreezeResetService._();

  static const MethodChannel _platformChannel = MethodChannel(
    'com.example.piso_stream/installed_apps',
  );

  Timer? _timer;
  bool _isRunningReset = false;

  void start({
    required bool enabled,
    required bool backgroundServicesEnabled,
    required Duration? pendingResetRemaining,
    required void Function(Duration? remaining) onRemainingChanged,
  }) {
    _timer?.cancel();

    if (!backgroundServicesEnabled || !enabled || pendingResetRemaining == null) {
      return;
    }

    if (pendingResetRemaining == Duration.zero) {
      unawaited(_runPendingReset(onRemainingChanged));
      return;
    }

    _timer = Timer.periodic(const Duration(seconds: 1), (timer) async {
      final prefs = await SharedPreferences.getInstance();
      final resetAtMillis = prefs.getInt(AppSettings.pendingResetAtKey);

      if (resetAtMillis == null) {
        timer.cancel();
        onRemainingChanged(null);
        return;
      }

      final remaining = DateTime.fromMillisecondsSinceEpoch(
        resetAtMillis,
      ).difference(DateTime.now());

      if (remaining <= Duration.zero) {
        timer.cancel();
        onRemainingChanged(Duration.zero);
        await _runPendingReset(onRemainingChanged);
        return;
      }

      onRemainingChanged(remaining);
    });
  }

  Future<void> stop() async {
    _timer?.cancel();
    _timer = null;
  }

  Future<void> _runPendingReset(
    void Function(Duration? remaining) onRemainingChanged,
  ) async {
    if (_isRunningReset) {
      return;
    }

    _isRunningReset = true;
    try {
      final prefs = await SharedPreferences.getInstance();
      final packages =
          prefs.getStringList(AppSettings.allowedAppsKey) ?? <String>[];

      try {
        await _platformChannel.invokeMethod<void>('returnLauncherToFront');
      } on PlatformException {
        // Best effort only.
      }

      await CustomerAccountService.clearCurrentCustomer();

      if (packages.isNotEmpty) {
        try {
          await _platformChannel.invokeMethod<void>(
            'resetWhitelistedApps',
            <String, dynamic>{'packageNames': packages},
          );
        } on PlatformException {
          // Keep the UI responsive even if the device blocks package reset.
        }
      }

      await AppSettings.clearPendingReset();
      onRemainingChanged(null);

      try {
        await _platformChannel.invokeMethod<void>('restartApp');
      } on PlatformException {
        // Best effort only.
      }
    } finally {
      _isRunningReset = false;
    }
  }
}
