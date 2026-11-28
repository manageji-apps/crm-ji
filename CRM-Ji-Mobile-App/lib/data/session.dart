import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;

import 'api_client.dart';
import 'storage.dart';
import 'sync_engine.dart';

/// Who is signed in on this device, and the objects that talk to their server.
class Session extends ChangeNotifier {
  Session({required this.kv, required this.blob, this.clientFactory});
  final SecureKv kv;
  final BlobStore blob;
  final http.Client Function()? clientFactory;

  String baseUrl = '';
  ApiClient? api;
  SyncEngine? engine;
  Map<String, dynamic>? me;
  bool restoring = true;
  Timer? _timer;

  bool get signedIn => engine != null;
  String get userName => (me?['name'] as String?) ?? (me?['email'] as String?) ?? '';
  bool can(String permission) => ((me?['permissions'] as List?) ?? const []).contains(permission);

  static String defaultServer() {
    if (kIsWeb) return 'http://localhost:8095';
    return defaultTargetPlatform == TargetPlatform.android ? 'http://10.0.2.2:8095' : 'http://localhost:8095';
  }

  ApiClient _client(String url) => ApiClient(baseUrl: url, kv: kv, client: clientFactory?.call());

  /// Called once at start: stays signed in across restarts, and works offline from the encrypted cache.
  Future<void> restore() async {
    try {
      baseUrl = await kv.read('server.url') ?? defaultServer();
      final cached = await kv.read('me');
      final c = _client(baseUrl);
      if (cached != null && await c.hasSession) {
        api = c;
        me = jsonDecode(cached) as Map<String, dynamic>;
        await _start();
        unawaited(engine!.sync());
      }
    } finally {
      restoring = false;
      notifyListeners();
    }
  }

  Future<void> signIn(String url, String email, String password) async {
    final clean = url.trim().replaceAll(RegExp(r'/+$'), '');
    final c = _client(clean);
    await c.login(email.trim(), password);   // throws MfaRequired when a second step is needed
    await _finishSignIn(clean, c);
  }

  /// Completes a sign-in that stopped at [MfaRequired].
  Future<void> completeMfa(String url, String challenge, String code) async {
    final clean = url.trim().replaceAll(RegExp(r'/+$'), '');
    final c = _client(clean);
    await c.verifyMfa(challenge, code);
    await _finishSignIn(clean, c);
  }

  Future<void> _finishSignIn(String clean, ApiClient c) async {
    final profile = Map<String, dynamic>.from(await c.get('/auth/me') as Map);
    baseUrl = clean;
    api = c;
    me = profile;
    await kv.write('server.url', clean);
    await kv.write('me', jsonEncode(profile));
    await _start();
    unawaited(engine!.sync());
    notifyListeners();
  }

  Future<void> _start() async {
    engine = SyncEngine(vault: Vault(kv, blob), api: api!);
    await engine!.open(me!['userId'] as String);
    engine!.addListener(notifyListeners);
    _timer?.cancel();
    _timer = Timer.periodic(const Duration(seconds: 60), (_) => engine?.sync());
  }

  /// Signing out of the device also erases its cached data and its encryption key.
  Future<void> signOut() async {
    _timer?.cancel();
    final e = engine;
    engine = null;
    await api?.logout();
    await e?.wipe();
    await Vault(kv, blob).wipe();
    await kv.delete('me');
    api = null;
    me = null;
    notifyListeners();
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }
}
