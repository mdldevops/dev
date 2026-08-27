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
  final StreamController<Duration?> _remainingController =
      StreamController<Duration?>.broadcast();

  Stream<Duration?> get remainingChanges => _remainingController.stream;

  Future<void> start() async {
    _timer?.cancel();

    final prefs = await SharedPreferences.getInstance();
    final backgroundEnabled =
        prefs.getBool(AppSettings.backgroundServicesEnabledKey) ?? true;
    final enabled = prefs.getBool(AppSettings.deepFreezeEnabledKey) ?? false;
    final resetAtMillis = prefs.getInt(AppSettings.pendingResetAtKey);
    final pendingResetRemaining = resetAtMillis == null
        ? null
        : DateTime.fromMillisecondsSinceEpoch(
            resetAtMillis,
          ).difference(DateTime.now());

    if (!backgroundEnabled || !enabled || pendingResetRemaining == null) {
      _remainingController.add(null);
      return;
    }

    if (pendingResetRemaining <= Duration.zero) {
      _remainingController.add(Duration.zero);
      unawaited(_runPendingReset());
      return;
    }

    _timer = Timer.periodic(const Duration(seconds: 1), (timer) async {
      final prefs = await SharedPreferences.getInstance();
      final resetAtMillis = prefs.getInt(AppSettings.pendingResetAtKey);

      if (resetAtMillis == null) {
        timer.cancel();
        _remainingController.add(null);
        return;
      }

      final remaining = DateTime.fromMillisecondsSinceEpoch(
        resetAtMillis,
      ).difference(DateTime.now());

      if (remaining <= Duration.zero) {
        timer.cancel();
        _remainingController.add(Duration.zero);
        await _runPendingReset();
        return;
      }

      _remainingController.add(remaining);
    });
  }

  Future<void> stop() async {
    _timer?.cancel();
    _timer = null;
  }

  Future<void> _runPendingReset() async {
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
      _remainingController.add(null);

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
