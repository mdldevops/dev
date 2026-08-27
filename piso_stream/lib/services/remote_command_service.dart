import 'api_service.dart';
import 'device_identity_service.dart';
import 'socket_service.dart';

class RemoteCommandService {
  RemoteCommandService._();

  static final RemoteCommandService instance = RemoteCommandService._();

  SocketService? _socket;
  bool _started = false;
  final Set<void Function(String)> _broadcastListeners = <void Function(String)>{};

  Future<void> start() async {
    if (_started) {
      return;
    }
    _started = true;
    final deviceId = await DeviceIdentityService.getOrCreateDeviceId();
    final socket = SocketService(url: ApiService.socketUrl, deviceId: deviceId);
    for (final listener in _broadcastListeners) {
      socket.addBroadcastListener(listener);
    }
    socket.connect();
    _socket = socket;
    print('[REMOTE] Cloud socket service ready');
  }

  Future<void> stop() async {
    if (_socket != null) {
      for (final listener in _broadcastListeners) {
        _socket?.removeBroadcastListener(listener);
      }
      _socket?.disconnect();
    }
    _started = false;
    _socket = null;
    SocketService.disconnectShared();
    print('[REMOTE] Cloud socket service stopped');
  }

  Future<void> restart() async {
    await stop();
    await start();
  }

  Future<void> dispatch(String command, [Map<String, dynamic>? payload]) async {
    print('[REMOTE] Command received: $command');
  }

  void addBroadcastListener(void Function(String) listener) {
    _broadcastListeners.add(listener);
    _socket?.addBroadcastListener(listener);
  }

  void removeBroadcastListener(void Function(String) listener) {
    _broadcastListeners.remove(listener);
    _socket?.removeBroadcastListener(listener);
  }
}
