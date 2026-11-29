import 'controller_endpoint.dart';
import 'standalone_mqtt_service.dart';

export 'standalone_mqtt_service.dart' show MqttCoinEvent;

class ControllerCommunicationService {
  ControllerCommunicationService._();

  static final ControllerCommunicationService instance =
      ControllerCommunicationService._();

  ControllerTransport? _activeTransport;
  ControllerEndpoint? _activeEndpoint;
  bool _started = false;

  ControllerEndpoint? get activeEndpoint => _activeEndpoint;
  bool get isConnected => StandaloneMqttService.instance.isConnected;
  String? get connectedHost => StandaloneMqttService.instance.connectedHost;
  String? get resolvedHost => StandaloneMqttService.instance.resolvedHost;
  int? get connectedPort => StandaloneMqttService.instance.connectedPort;
  Stream<Map<String, dynamic>> get messages =>
      StandaloneMqttService.instance.messages;
  Stream<MqttCoinEvent> get coinEvents =>
      StandaloneMqttService.instance.coinEvents;

  Future<void> start() async {
    if (_started) {
      return;
    }
    _started = true;
    await applySettings();
  }

  Future<void> applySettings() async {
    final config = await ControllerEndpointConfig.load();
    final endpoint = config.activeEndpoint;
    print(
      '[CONTROLLER] Mode=${endpoint.label} Host=${endpoint.host} Port=${endpoint.port}',
    );

    if (_activeTransport != endpoint.transport) {
      await _stopInactiveTransport(endpoint.transport);
    }

    _activeTransport = endpoint.transport;
    _activeEndpoint = endpoint;
  }

  Future<bool> checkConnection() async {
    await applySettings();
    final endpoint =
        _activeEndpoint ??
        (await ControllerEndpointConfig.load()).activeEndpoint;
    return StandaloneMqttService.instance.connectByEndpoint(endpoint);
  }

  Future<bool> connect() => checkConnection();

  Future<bool> checkEndpoint(ControllerEndpoint endpoint) {
    _activeTransport = endpoint.transport;
    _activeEndpoint = endpoint;
    return StandaloneMqttService.instance.connectByEndpoint(endpoint);
  }

  Future<MqttCoinOpenResult> openSession({
    required String launcherDeviceId,
    required String launcherDeviceName,
  }) async {
    await start();
    return StandaloneMqttService.instance.openSession(
      launcherDeviceId: launcherDeviceId,
      launcherDeviceName: launcherDeviceName,
    );
  }

  Future<void> closeSession({
    required String launcherDeviceId,
    required String launcherDeviceName,
  }) async {
    await start();
    await StandaloneMqttService.instance.closeSession(
      launcherDeviceId: launcherDeviceId,
      launcherDeviceName: launcherDeviceName,
    );
  }

  Future<void> acknowledgeCoinCredit({
    required String launcherDeviceId,
    required String launcherDeviceName,
    required String eventId,
  }) async {
    await StandaloneMqttService.instance.acknowledgeCoinCredit(
      launcherDeviceId: launcherDeviceId,
      launcherDeviceName: launcherDeviceName,
      eventId: eventId,
    );
  }

  Future<Map<String, dynamic>?> ping({
    required String launcherDeviceId,
    required String launcherDeviceName,
  }) async {
    await start();
    return StandaloneMqttService.instance.ping(
      launcherDeviceId: launcherDeviceId,
      launcherDeviceName: launcherDeviceName,
    );
  }

  Future<void> stop() async {
    if (!_started && _activeTransport == null) {
      return;
    }
    _started = false;
    _activeTransport = null;
    _activeEndpoint = null;
    await StandaloneMqttService.instance.disconnect();
  }

  Future<void> restart() async {
    await stop();
    await start();
  }

  Future<void> _stopInactiveTransport(ControllerTransport nextTransport) async {
    if (nextTransport == ControllerTransport.http) {
      print('[CONTROLLER] stopping socket transport before HTTP');
      await StandaloneMqttService.instance.disconnect();
      return;
    }

    print('[CONTROLLER] stopping HTTP controller transport before socket');
    await StandaloneMqttService.instance.disconnect();
  }
}
