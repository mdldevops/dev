import 'dart:async';

import 'package:shared_preferences/shared_preferences.dart';

import '../app_settings.dart';
import 'package:piso_stream/services/controller_communication_service.dart';
import 'package:piso_stream/services/local_db_service.dart';
import 'package:piso_stream/services/api_service.dart';
import 'package:piso_stream/services/session_service.dart';
import 'package:piso_stream/services/socket_service.dart';

class KioskController {
  final String deviceId;
  final String deviceName;
  final bool sessionAlreadyStarted;

  late SocketService socket;
  StreamSubscription<dynamic>? _standaloneCoinSubscription;
  Future<void> _standaloneCoinEventQueue = Future<void>.value();
  Future<void>? _endSessionFuture;

  int total = 0;
  int minutes = 0;

  bool initialized = false;
  bool isActive = false;
  bool isConnected = false;
  bool _isStandaloneMode = false;
  bool _isEndingSession = false;
  bool _acceptStandaloneCoinEvents = true;
  bool _serverListenersAttached = false;
  bool _backgroundServicesEnabled = true;
  Timer? _sessionStatePoller;
  bool _isSyncingSessionState = false;
  String? _lastStandaloneCoinEventId;

  Function(int total, int minutes)? onUpdate;
  Function()? onSessionStarted;
  Function()? onConnected;
  Function()? onDisconnected;
  Function(String)? onError;

  late final void Function(Map<String, dynamic>) _handleEvent;
  late final void Function() _handleConnected;
  late final void Function() _handleDisconnect;
  late final void Function(String) _handleSocketError;

  KioskController({
    required this.deviceId,
    required this.deviceName,
    this.sessionAlreadyStarted = false,
  });

  void _applySessionState(Map<String, dynamic> data) {
    final status = (data['status'] ?? '').toString();

    if (status == 'started') {
      final nextTotal = (data['total'] as num?)?.toInt() ?? total;
      final nextMinutes = (data['time'] as num?)?.toInt() ?? minutes;
      final addedMinutes = nextMinutes > minutes ? nextMinutes - minutes : 0;
      final wasActive = isActive;

      isActive = true;
      total = nextTotal;
      minutes = nextMinutes;

      if (!wasActive && onSessionStarted != null) {
        onSessionStarted!();
      }

      if (onUpdate != null && addedMinutes > 0) {
        onUpdate!(total, addedMinutes);
      }

      return;
    }

    isActive = false;
  }

  Future<void> _syncSessionState() async {
    if (_isSyncingSessionState || _isEndingSession) {
      return;
    }

    _isSyncingSessionState = true;
    final result = await ApiService.getSessionState(deviceId);
    _isSyncingSessionState = false;

    if (_isEndingSession || result == null) {
      return;
    }

    _applySessionState(result);
  }

  void _startSessionStatePolling() {
    _sessionStatePoller?.cancel();
    if (!_backgroundServicesEnabled) {
      return;
    }
    // Poll more frequently (every 500ms) to catch coin insertions quickly
    _sessionStatePoller = Timer.periodic(const Duration(milliseconds: 500), (
      _,
    ) {
      _syncSessionState();
    });
  }

  Future<void> initialize() async {
    final prefs = await SharedPreferences.getInstance();
    final setupMode = prefs.getString(AppSettings.setupModeKey);
    _isStandaloneMode = AppSettings.isStandaloneModeValue(setupMode);
    _backgroundServicesEnabled =
        prefs.getBool(AppSettings.backgroundServicesEnabledKey) ?? true;

    if (_isStandaloneMode) {
      await _initializeStandalone();
      return;
    }

    print("Initializing kiosk...");

    socket = SocketService(url: ApiService.socketUrl, deviceId: deviceId);

    _handleEvent = (data) {
      if (_isEndingSession) return;
      final event = data['event'];

      switch (event) {
        case 'coin_inserted':
          if (data['deviceId'] == deviceId) {
            final nextTotal = (data['total'] as num?)?.toInt() ?? total;
            final nextMinutes = (data['time'] as num?)?.toInt() ?? minutes;
            final addedMinutes = nextMinutes > minutes
                ? nextMinutes - minutes
                : 0;

            total = nextTotal;
            minutes = nextMinutes;

            print(
              "Coin inserted: total=$total, minutes=$minutes, added=$addedMinutes",
            );

            if (onUpdate != null && addedMinutes > 0) {
              onUpdate!(total, addedMinutes);
            }
          }
          break;

        case 'session_started':
          if (data['deviceId'] == deviceId) {
            isActive = true;

            print("Your session started.");

            if (onSessionStarted != null) {
              onSessionStarted!();
            }
          }
          break;
      }
    };

    _handleDisconnect = () {
      isConnected = false;
      print("Socket disconnected");
      if (onDisconnected != null) {
        onDisconnected!();
      }
    };

    _handleConnected = () {
      isConnected = true;
      print("Socket connected callback");
      if (onConnected != null) {
        onConnected!();
      }
    };

    _handleSocketError = (error) {
      isConnected = false;
      print("Socket error: $error");
      if (onError != null) {
        onError!(error);
      }
    };

    socket.addEventListener(_handleEvent);
    socket.addConnectedListener(_handleConnected);
    socket.addDisconnectedListener(_handleDisconnect);
    socket.addErrorListener(_handleSocketError);
    _serverListenersAttached = true;

    var socketReady = false;
    try {
      await socket.ensureConnected().timeout(const Duration(seconds: 10));
      isConnected = true;
      socketReady = true;
    } catch (error) {
      print("Socket connection timed out: $error");
      isConnected = false;
      if (onError != null) {
        onError!(
          'Socket connection timed out. The session request will continue while the app keeps reconnecting.',
        );
      }
    }

    if (sessionAlreadyStarted) {
      isActive = true;
      print("Session already reserved before opening the page");

      if (onSessionStarted != null) {
        onSessionStarted!();
      }

      if (!socketReady && onError != null) {
        onError!(
          'Session started, but live coin updates are waiting for the socket to reconnect.',
        );
      }
    } else {
      final result = await ApiService.startSessionWithRetry(
        deviceId,
        deviceName,
      );

      if (result == null) {
        print("Failed to start session");
        return;
      }

      final status = (result['status'] ?? '').toString();
      if (status == 'started') {
        isActive = true;
        print("Session started immediately");

        if (onSessionStarted != null) {
          onSessionStarted!();
        }

        if (!socketReady && onError != null) {
          onError!(
            'Session started, but live coin updates are waiting for the socket to reconnect.',
          );
        }
      } else {
        isActive = false;
        final message = (result['message'] ?? 'Unable to start coin session.')
            .toString();
        print(message);
        if (onError != null) {
          onError!(message);
        }
      }
    }

    initialized = true;
    _startSessionStatePolling();
    unawaited(_syncSessionState());
  }

  Future<void> _initializeStandalone() async {
    print("Initializing standalone direct-controller kiosk...");

    final controller = ControllerCommunicationService.instance;
    _standaloneCoinSubscription?.cancel();
    _acceptStandaloneCoinEvents = true;
    _standaloneCoinSubscription = controller.coinEvents.listen(
      _queueStandaloneCoinEvent,
    );

    final connected = await controller.connect();
    if (!connected) {
      isConnected = false;
      initialized = false;
      if (onError != null) {
        onError!('Unable to connect to the standalone coin controller.');
      }
      return;
    }

    if (sessionAlreadyStarted) {
      isConnected = controller.isConnected;
      isActive = true;
      initialized = true;
      _startStandaloneHeartbeat();

      if (onConnected != null && isConnected) {
        onConnected!();
      }
      if (onSessionStarted != null) {
        onSessionStarted!();
      }
      return;
    }

    final openResult = await controller.openSession(
      launcherDeviceId: deviceId,
      launcherDeviceName: deviceName,
    );

    if (!openResult.allowed) {
      isConnected = true;
      initialized = false;
      isActive = false;
      if (onError != null) {
        onError!(openResult.message);
      }
      return;
    }

    isConnected = controller.isConnected;
    isActive = true;
    initialized = true;
    _startStandaloneHeartbeat();

    if (onConnected != null && isConnected) {
      onConnected!();
    }
    if (onSessionStarted != null) {
      onSessionStarted!();
    }
  }

  void _queueStandaloneCoinEvent(MqttCoinEvent event) {
    if (!_acceptStandaloneCoinEvents || _isEndingSession) return;
    final next = _standaloneCoinEventQueue.then(
      (_) => _processStandaloneCoinEvent(event),
    );
    _standaloneCoinEventQueue = next.catchError((Object error) {
      print('[KIOSK] Coin event processing failed before close: $error');
    });
  }

  Future<void> _processStandaloneCoinEvent(MqttCoinEvent event) async {
    if (event.activeLauncherDeviceId != deviceId) return;
    final controller = ControllerCommunicationService.instance;
    if (_lastStandaloneCoinEventId == event.eventId) {
      await controller.acknowledgeCoinCredit(
        launcherDeviceId: deviceId,
        launcherDeviceName: deviceName,
        eventId: event.eventId,
      );
      return;
    }
    _lastStandaloneCoinEventId = event.eventId;

    final addedMinutes = await LocalDbService.instance.convertAmountToMinutes(
      event.amount,
    );
    total += event.amount;
    minutes += addedMinutes;
    await LocalDbService.instance.recordStandaloneSale(
      amount: event.amount,
      minutesAdded: addedMinutes,
    );
    if (onUpdate != null && addedMinutes > 0) {
      onUpdate!(total, addedMinutes);
    }
    await controller.acknowledgeCoinCredit(
      launcherDeviceId: deviceId,
      launcherDeviceName: deviceName,
      eventId: event.eventId,
    );
  }

  Future<void> endSession() {
    final currentAttempt = _endSessionFuture;
    if (currentAttempt != null) return currentAttempt;

    late final Future<void> attempt;
    attempt = _endSession().catchError((Object error, StackTrace stackTrace) {
      if (identical(_endSessionFuture, attempt)) {
        _endSessionFuture = null;
      }
      Error.throwWithStackTrace(error, stackTrace);
    });
    _endSessionFuture = attempt;
    return attempt;
  }

  Future<void> prepareForEndSession() {
    _beginEndSession();
    return _standaloneCoinEventQueue;
  }

  void _beginEndSession() {
    _isEndingSession = true;
    _acceptStandaloneCoinEvents = false;
    _sessionStatePoller?.cancel();
    _sessionStatePoller = null;
    if (!_isStandaloneMode) {
      _stopServerListeners();
    }
  }

  Future<void> _endSession() async {
    _beginEndSession();
    if (_isStandaloneMode) {
      await SessionService.instance.stopControllerHeartbeat();
      try {
        await _standaloneCoinEventQueue;
        print('[KIOSK] Controller close command starting launcherId=$deviceId');
        await ControllerCommunicationService.instance.closeSession(
          launcherDeviceId: deviceId,
          launcherDeviceName: deviceName,
        );
        print(
          '[KIOSK] Controller session shutdown confirmed launcherId=$deviceId',
        );
      } finally {
        await _standaloneCoinSubscription?.cancel();
        _standaloneCoinSubscription = null;
        print('[KIOSK] Coin event subscription stopped launcherId=$deviceId');
        initialized = false;
        isActive = false;
        // The controller connection is intentionally kept for the next session.
      }
      return;
    }

    try {
      final ended = await ApiService.endSession(
        deviceId,
        deviceName: deviceName,
      ).timeout(const Duration(seconds: 10));
      if (!ended) {
        throw StateError('Server did not confirm the session end.');
      }
      print('[KIOSK] Server session shutdown confirmed deviceId=$deviceId');
    } on TimeoutException {
      print('[KIOSK] Server session shutdown timed out deviceId=$deviceId');
      rethrow;
    } catch (error) {
      print(
        '[KIOSK] Server session shutdown failed deviceId=$deviceId: $error',
      );
      rethrow;
    } finally {
      initialized = false;
      isActive = false;
    }
  }

  void _stopServerListeners() {
    _sessionStatePoller?.cancel();
    _sessionStatePoller = null;
    if (_serverListenersAttached) {
      socket.removeEventListener(_handleEvent);
      socket.removeConnectedListener(_handleConnected);
      socket.removeDisconnectedListener(_handleDisconnect);
      socket.removeErrorListener(_handleSocketError);
      _serverListenersAttached = false;
    }
  }

  void dispose() {
    _beginEndSession();
    unawaited(_standaloneCoinSubscription?.cancel());
    _standaloneCoinSubscription = null;
    if (_isStandaloneMode) {
      unawaited(SessionService.instance.stopControllerHeartbeat());
    }
    initialized = false;
    isActive = false;
  }

  void _startStandaloneHeartbeat() {
    unawaited(
      SessionService.instance.startControllerHeartbeat(
        launcherDeviceId: deviceId,
        launcherDeviceName: deviceName,
      ),
    );
  }
}
