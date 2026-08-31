import 'dart:async';

import 'package:multicast_dns/multicast_dns.dart';

class PisoCoinDiscoveredDevice {
  const PisoCoinDiscoveredDevice({
    required this.hostname,
    required this.port,
    this.ipAddress,
  });

  final String hostname;
  final int port;
  final String? ipAddress;
}

class PisoCoinDiscoveryService {
  const PisoCoinDiscoveryService();

  static const String _serviceType = '_pisocoin._tcp.local';

  Future<List<PisoCoinDiscoveredDevice>> scan({
    Duration timeout = const Duration(seconds: 4),
  }) async {
    final client = MDnsClient();
    final devices = <String, PisoCoinDiscoveredDevice>{};

    try {
      await client.start();

      final pointerRecords = await _collectRecords<PtrResourceRecord>(
        client.lookup<PtrResourceRecord>(
          ResourceRecordQuery.serverPointer(_serviceType),
        ),
        timeout,
      );

      for (final pointer in pointerRecords) {
        final srvRecords = await _collectRecords<SrvResourceRecord>(
          client.lookup<SrvResourceRecord>(
            ResourceRecordQuery.service(pointer.domainName),
          ),
          const Duration(milliseconds: 900),
        );

        for (final srv in srvRecords) {
          final hostname = _normalizeHostname(srv.target);
          if (!_isValidPisoCoinHostname(hostname)) {
            continue;
          }

          final ipAddress = await _lookupIpv4Address(client, srv.target);
          devices[hostname.toLowerCase()] = PisoCoinDiscoveredDevice(
            hostname: hostname,
            port: srv.port,
            ipAddress: ipAddress,
          );
        }
      }
    } catch (_) {
      return const <PisoCoinDiscoveredDevice>[];
    } finally {
      client.stop();
    }

    final sortedDevices = devices.values.toList()
      ..sort((a, b) => a.hostname.compareTo(b.hostname));
    return sortedDevices;
  }

  Future<String?> _lookupIpv4Address(MDnsClient client, String hostname) async {
    try {
      final records = await _collectRecords<IPAddressResourceRecord>(
        client.lookup<IPAddressResourceRecord>(
          ResourceRecordQuery.addressIPv4(hostname),
        ),
        const Duration(milliseconds: 700),
      );
      if (records.isEmpty) {
        return null;
      }
      return records.first.address.address;
    } catch (_) {
      return null;
    }
  }

  Future<List<T>> _collectRecords<T extends ResourceRecord>(
    Stream<T> stream,
    Duration timeout,
  ) async {
    final records = <T>[];
    final completer = Completer<List<T>>();
    Timer? timer;
    late StreamSubscription<T> subscription;

    void finish() {
      if (completer.isCompleted) {
        return;
      }
      timer?.cancel();
      subscription.cancel();
      completer.complete(records);
    }

    subscription = stream.listen(
      records.add,
      onError: (_) => finish(),
      onDone: finish,
      cancelOnError: false,
    );
    timer = Timer(timeout, finish);

    return completer.future;
  }

  String _normalizeHostname(String rawHostname) {
    var hostname = rawHostname.trim();
    while (hostname.endsWith('.')) {
      hostname = hostname.substring(0, hostname.length - 1);
    }
    return hostname;
  }

  bool _isValidPisoCoinHostname(String hostname) {
    final lower = hostname.toLowerCase();
    return lower.startsWith('pisocoin-') && lower.endsWith('.local');
  }
}
