@Tags(['live'])
library;

import 'dart:convert';
import 'dart:io';

import 'package:crm_ji_mobile/data/api_client.dart';
import 'package:crm_ji_mobile/data/storage.dart';
import 'package:crm_ji_mobile/data/sync_engine.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;

/// Runs the real client engine against a real, running backend (default http://localhost:8095).
///   flutter test --tags live
/// It creates its own tenant, so it can be repeated. Skipped unless the server answers.
const server = String.fromEnvironment('CRM_URL', defaultValue: 'http://localhost:8095');
const pw = 'Passw0rd!234';

/// Passes the request to the real server, then pretends the answer never arrived (a lost response on a flaky network).
class LossyClient extends http.BaseClient {
  LossyClient(this.inner);
  final http.Client inner;
  int dropPushAnswers = 0;
  bool offline = false;
  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) async {
    if (offline) throw http.ClientException('offline');
    final r = await inner.send(request);
    if (dropPushAnswers > 0 && request.url.path.endsWith('/sync/push')) {
      dropPushAnswers--;
      await r.stream.drain<void>();
      throw http.ClientException('connection lost');
    }
    return r;
  }
}

Future<Map<String, dynamic>> raw(http.Client c, String method, String path, {Map<String, dynamic>? body, String? token}) async {
  final req = http.Request(method, Uri.parse('$server/api/v1$path'))..headers['Content-Type'] = 'application/json';
  if (token != null) req.headers['Authorization'] = 'Bearer $token';
  if (body != null) req.body = jsonEncode(body);
  final res = await http.Response.fromStream(await c.send(req));
  expect(res.statusCode, lessThan(300), reason: '$method $path -> ${res.statusCode} ${res.body}');
  return res.body.isEmpty ? {} : jsonDecode(res.body) as Map<String, dynamic>;
}

void main() {
  setUpAll(() => HttpOverrides.global = null); // flutter test blocks real HTTP by default

  test('offline work reaches the real server exactly once, conflicts are explicit, and the cache is encrypted', () async {
    final plain = http.Client();
    try {
      await plain.get(Uri.parse('$server/actuator/health')).timeout(const Duration(seconds: 3));
    } catch (_) {
      markTestSkipped('backend not running at $server');
      return;
    }
    final stamp = DateTime.now().microsecondsSinceEpoch;
    final admin = await raw(plain, 'POST', '/auth/register-tenant', body: {'organizationName': 'Mobile Co $stamp', 'adminName': 'Admin', 'email': 'm.admin.$stamp@e2e.test', 'password': pw});
    final adminTok = admin['accessToken'] as String;
    final inv = await raw(plain, 'POST', '/users/invite', token: adminTok, body: {'email': 'sam.$stamp@e2e.test', 'fullName': 'Sam Mobile', 'roleCodes': ['SALES_EXEC']});
    await raw(plain, 'POST', '/auth/accept-invite', body: {'token': inv['inviteToken'], 'password': pw});

    final kv = MemoryKv(), blob = MemoryBlob();
    final lossy = LossyClient(http.Client());
    final api = ApiClient(baseUrl: server, kv: kv, client: lossy);
    await api.login('sam.$stamp@e2e.test', pw);
    final me = Map<String, dynamic>.from(await api.get('/auth/me') as Map);
    final tok = (await kv.read('auth.access'))!;
    await raw(plain, 'POST', '/leads', token: tok, body: {'name': 'Mobile Lead $stamp', 'company': 'Acme', 'email': 'ml.$stamp@x.test'});

    final engine = SyncEngine(vault: Vault(kv, blob), api: api);
    await engine.open(me['userId'] as String);
    await engine.sync();
    expect(engine.leads.map((l) => l.name), contains('Mobile Lead $stamp'));
    expect(engine.offline, isFalse);

    // --- offline: create a task, edit it, add a second one and complete it
    lossy.offline = true;
    final t1 = await engine.addTask('Visit the Acme site', priority: 'HIGH', dueAt: DateTime.now().add(const Duration(days: 1)));
    await engine.updateTask(t1.id, {'description': 'bring the brochure'});
    final t2 = await engine.addTask('Send invoice');
    await engine.completeTask(t2.id, outcome: 'sent by phone');
    expect(engine.waiting, 2);
    await engine.sync();
    expect(engine.offline, isTrue);
    expect(blob.text, isNot(contains('Visit the Acme site')));   // encrypted at rest

    // --- back online, but the first answer is lost on the way back
    lossy.offline = false;
    lossy.dropPushAnswers = 1;
    await engine.sync();
    expect(engine.waiting, 2, reason: 'the phone does not know the first change was applied');
    await engine.sync();
    expect(engine.waiting, 0);
    final onServer = await raw(plain, 'GET', '/tasks?size=50', token: tok);
    final items = (onServer['items'] as List).cast<Map>();
    expect(items.where((t) => t['subject'] == 'Visit the Acme site'), hasLength(1), reason: 'no duplicate after the retry');
    expect(items.where((t) => t['subject'] == 'Send invoice'), hasLength(1));
    final invoice = items.firstWhere((t) => t['subject'] == 'Send invoice');
    expect(invoice['status'], 'COMPLETED');
    expect(invoice['outcome'], 'sent by phone');
    expect(items.firstWhere((t) => t['subject'] == 'Visit the Acme site')['description'], 'bring the brochure');
    expect(engine.tasks.every((t) => !t.isLocal), isTrue);

    // --- conflict: the web edits the task while the phone is offline and edits it too
    final visit = engine.tasks.firstWhere((t) => t.subject == 'Visit the Acme site');
    lossy.offline = true;
    await engine.updateTask(visit.id, {'priority': 'LOW'});
    lossy.offline = false;
    final cur = items.firstWhere((t) => t['id'] == visit.id);
    await raw(plain, 'PATCH', '/tasks/${visit.id}', token: tok, body: {'subject': 'Visit the Acme office', 'version': cur['version']});
    await engine.sync();
    expect(engine.conflicts, hasLength(1));
    var now = await raw(plain, 'GET', '/tasks/${visit.id}', token: tok);
    expect(now['priority'], 'HIGH', reason: 'the phone change was not applied');
    expect(now['subject'], 'Visit the Acme office');
    await engine.keepMine(engine.conflicts.single.op.opId);
    await engine.sync();
    now = await raw(plain, 'GET', '/tasks/${visit.id}', token: tok);
    expect(now['priority'], 'LOW');
    expect(now['subject'], 'Visit the Acme office', reason: 'the web edit is kept, only the phone field was applied');
    expect(engine.conflicts, isEmpty);
    expect(engine.waiting, 0);

    // --- a refused change is reported, not lost
    await engine.addTask('');   // the phone allows it, the server refuses it
    await engine.sync();
    expect(engine.rejected.single.code, 'VALIDATION_FAILED');

    // --- the server never gives this user anyone else's data
    final other = await raw(plain, 'POST', '/auth/register-tenant', body: {'organizationName': 'Other Co $stamp', 'adminName': 'O', 'email': 'o.$stamp@e2e.test', 'password': pw});
    await raw(plain, 'POST', '/tasks', token: other['accessToken'] as String, body: {'subject': 'Other tenant task'});
    await engine.sync();
    expect(engine.tasks.map((t) => t.subject), isNot(contains('Other tenant task')));

    // --- sign-out erases the device
    await api.logout();
    await engine.wipe();
    expect(blob.text, isNull);
    expect(await kv.read('auth.refresh'), isNull);
  }, timeout: const Timeout(Duration(seconds: 90)));
}
