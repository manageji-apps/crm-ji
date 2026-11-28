import 'dart:async';
import 'dart:convert';

import 'package:http/http.dart' as http;

import 'storage.dart';

/// The server answered with an error (validation, permission, conflict, ...).
class ApiError implements Exception {
  ApiError(this.status, this.code, this.message, [this.details = const []]);
  final int status;
  final String code, message;
  final List<String> details;
  @override
  String toString() => details.isEmpty ? message : '$message (${details.join('; ')})';
}

/// The password was right but a second factor is needed; carries the short-lived challenge.
class MfaRequired implements Exception {
  MfaRequired(this.challenge);
  final String challenge;
}

/// No answer at all: no network, server down, timeout. Work stays queued on the device.
class OfflineError implements Exception {
  OfflineError([this.message = 'No connection to the server']);
  final String message;
  @override
  String toString() => message;
}

/// The refresh token no longer works: the user has to sign in again. Queued work is kept.
class SessionExpired implements Exception {
  @override
  String toString() => 'Your session has expired. Sign in again to continue.';
}

/// What the sync engine needs from the server (lets tests use a fake).
abstract class SyncApi {
  Future<Map<String, dynamic>> pull();
  Future<Map<String, dynamic>> pushOne(Map<String, dynamic> op);
}

class ApiClient implements SyncApi {
  ApiClient({required this.baseUrl, required this.kv, http.Client? client, this.timeout = const Duration(seconds: 15)}) : _http = client ?? http.Client();
  final String baseUrl;
  final SecureKv kv;
  final Duration timeout;
  final http.Client _http;
  Future<bool>? _refreshing;

  Uri _uri(String path, [Map<String, String>? q]) => Uri.parse('${baseUrl.replaceAll(RegExp(r'/+$'), '')}/api/v1$path').replace(queryParameters: q);

  Future<bool> get hasSession async => (await kv.read('auth.refresh')) != null;

  Future<Map<String, dynamic>> login(String email, String password) async {
    final r = await _send('POST', '/auth/login', body: {'email': email, 'password': password}, auth: false) as Map<String, dynamic>;
    if (r['mfaRequired'] == true) throw MfaRequired(r['challengeToken'] as String);
    await _store(r);
    return r;
  }

  /// Second step of a two-step sign-in: the challenge from [login] plus an authenticator or recovery code.
  Future<void> verifyMfa(String challenge, String code) async {
    final r = await _send('POST', '/auth/mfa/verify', body: {'challengeToken': challenge, 'code': code.trim()}, auth: false);
    await _store(r as Map<String, dynamic>);
  }

  Future<void> _store(Map<String, dynamic> t) async {
    await kv.write('auth.access', t['accessToken'] as String);
    if (t['refreshToken'] != null) await kv.write('auth.refresh', t['refreshToken'] as String);
  }

  Future<void> logout() async {
    final refresh = await kv.read('auth.refresh');
    try {
      if (refresh != null) await _send('POST', '/auth/logout', body: {'refreshToken': refresh}, auth: false);
    } catch (_) {/* offline logout still clears this device */}
    await kv.delete('auth.access');
    await kv.delete('auth.refresh');
  }

  Future<bool> _refresh() {
    return _refreshing ??= () async {
      try {
        final refresh = await kv.read('auth.refresh');
        if (refresh == null) return false;
        final r = await _send('POST', '/auth/refresh', body: {'refreshToken': refresh}, auth: false);
        await _store(r as Map<String, dynamic>);
        return true;
      } on ApiError {
        await kv.delete('auth.access');
        await kv.delete('auth.refresh');
        return false;
      } finally {
        _refreshing = null;
      }
    }();
  }

  Future<dynamic> get(String path, {Map<String, String>? query}) => _authed('GET', path, query: query);
  Future<dynamic> post(String path, Map<String, dynamic> body) => _authed('POST', path, body: body);

  Future<dynamic> _authed(String method, String path, {Map<String, dynamic>? body, Map<String, String>? query}) async {
    try {
      return await _send(method, path, body: body, query: query, auth: true);
    } on ApiError catch (e) {
      if (e.status != 401) rethrow;
      if (!await _refresh()) throw SessionExpired();
      try {
        return await _send(method, path, body: body, query: query, auth: true);
      } on ApiError catch (e2) {
        if (e2.status == 401) throw SessionExpired();
        rethrow;
      }
    }
  }

  Future<dynamic> _send(String method, String path, {Map<String, dynamic>? body, Map<String, String>? query, required bool auth}) async {
    final req = http.Request(method, _uri(path, query));
    req.headers['Accept'] = 'application/json';
    if (body != null) {
      req.headers['Content-Type'] = 'application/json';
      req.body = jsonEncode(body);
    }
    if (auth) {
      final t = await kv.read('auth.access');
      if (t == null) throw SessionExpired();
      req.headers['Authorization'] = 'Bearer $t';
    }
    http.Response res;
    try {
      res = await http.Response.fromStream(await _http.send(req).timeout(timeout));
    } on ApiError {
      rethrow;
    } catch (e) {
      throw OfflineError();
    }
    final text = utf8.decode(res.bodyBytes);
    dynamic json;
    try {
      json = text.isEmpty ? null : jsonDecode(text);
    } catch (_) {
      json = null;
    }
    if (res.statusCode >= 200 && res.statusCode < 300) return json;
    final m = json is Map ? json : const {};
    final details = [for (final d in (m['details'] as List? ?? const [])) if (d is Map) '${d['field']}: ${d['message']}'];
    throw ApiError(res.statusCode, (m['code'] as String?) ?? 'HTTP_${res.statusCode}', (m['message'] as String?) ?? 'The server answered ${res.statusCode}', details);
  }

  @override
  Future<Map<String, dynamic>> pull() async => Map<String, dynamic>.from(await get('/sync/pull') as Map);

  @override
  Future<Map<String, dynamic>> pushOne(Map<String, dynamic> op) async {
    final r = await post('/sync/push', {'operations': [op]}) as Map;
    final results = r['results'] as List;
    if (results.length != 1) throw ApiError(500, 'BAD_RESPONSE', 'Unexpected answer from the server');
    return Map<String, dynamic>.from(results.first as Map);
  }

  void close() => _http.close();
}
