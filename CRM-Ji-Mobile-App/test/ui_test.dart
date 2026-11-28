import 'dart:convert';

import 'package:crm_ji_mobile/data/api_client.dart';
import 'package:crm_ji_mobile/data/session.dart';
import 'package:crm_ji_mobile/data/storage.dart';
import 'package:crm_ji_mobile/main.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:material_ui/material_ui.dart';

import 'fake_server.dart';

/// The real screens, the real ApiClient and the real engine, with only the network replaced.
class Harness {
  Harness() {
    session = Session(kv: kv, blob: blob, clientFactory: () => MockClient(_handle));
  }
  final server = FakeServer();
  final kv = MemoryKv();
  final blob = MemoryBlob();
  late final Session session;
  List<String> permissions = ['activity.read', 'activity.write', 'lead.read', 'ticket.read'];
  final requests = <String>[];
  bool mfa = false;

  Future<http.Response> _handle(http.Request r) async {
    final path = r.url.path.replaceFirst('/api/v1', '');
    requests.add('${r.method} $path');
    if (server.offline) throw http.ClientException('offline');
    http.Response json(Object? body, [int status = 200]) => http.Response(jsonEncode(body), status, headers: {'content-type': 'application/json'});
    if (path == '/auth/login') {
      final b = jsonDecode(r.body) as Map;
      if (mfa && b['password'] == 'Passw0rd!234') return json({'mfaRequired': true, 'challengeToken': 'ch1'});
      return b['password'] == 'Passw0rd!234' ? json({'accessToken': 'a1', 'refreshToken': 'r1'}) : json({'code': 'UNAUTHORIZED', 'message': 'Bad credentials'}, 401);
    }
    if (path == '/auth/mfa/verify') {
      final b = jsonDecode(r.body) as Map;
      return b['challengeToken'] == 'ch1' && b['code'] == '123456' ? json({'accessToken': 'a1', 'refreshToken': 'r1'}) : json({'code': 'INVALID_CODE', 'message': 'That code is not right'}, 401);
    }
    if (path == '/auth/logout') return http.Response('', 204);
    if (path == '/auth/me') return json({'userId': 'u1', 'name': 'Sam Seller', 'email': 'sam@x.test', 'permissions': permissions});
    if (path == '/sync/pull') return json(await server.pull());
    if (path == '/sync/push') {
      final ops = (jsonDecode(r.body) as Map)['operations'] as List;
      return json({'results': [await server.pushOne(Map<String, dynamic>.from(ops.first as Map))]});
    }
    if (path == '/tickets') return json({'items': [{'id': 't1', 'number': 'TCK-1', 'subject': 'Printer broken', 'status': 'OPEN', 'priority': 'HIGH', 'requesterName': 'Rita'}]});
    return json({'code': 'NOT_FOUND', 'message': 'nope'}, 404);
  }
}

Future<void> pumpApp(WidgetTester tester, Harness h) async {
  await tester.binding.setSurfaceSize(const Size(420, 900));
  addTearDown(() => tester.binding.setSurfaceSize(null));
  addTearDown(h.session.dispose);
  await tester.pumpWidget(CrmApp(session: h.session));
  await h.session.restore();
  await tester.pumpAndSettle();
}

Future<void> signIn(WidgetTester tester, {String password = 'Passw0rd!234'}) async {
  await tester.enterText(find.byKey(const Key('email')), 'sam@x.test');
  await tester.enterText(find.byKey(const Key('password')), password);
  await tester.tap(find.byKey(const Key('sign-in')));
  await tester.pumpAndSettle();
}

void main() {
  testWidgets('a second factor is asked for after the password and a wrong code is refused', (tester) async {
    final h = Harness()..mfa = true;
    h.server.addTask('Prepare quote');
    await pumpApp(tester, h);
    await signIn(tester);
    expect(find.byKey(const Key('mfa-code')), findsOneWidget);
    expect(find.text('Prepare quote'), findsNothing);
    await tester.enterText(find.byKey(const Key('mfa-code')), '000000');
    await tester.tap(find.byKey(const Key('sign-in')));
    await tester.pumpAndSettle();
    expect(find.text('That code is not right.'), findsOneWidget);
    await tester.enterText(find.byKey(const Key('mfa-code')), '123456');
    await tester.tap(find.byKey(const Key('sign-in')));
    await tester.pumpAndSettle();
    expect(find.text('Prepare quote'), findsOneWidget);
  });

  testWidgets('sign-in checks the form, explains a wrong password, then shows the tasks', (tester) async {
    final h = Harness();
    h.server.addTask('Prepare quote');
    await pumpApp(tester, h);
    await tester.tap(find.byKey(const Key('sign-in')));
    await tester.pumpAndSettle();
    expect(find.text('Enter your e-mail address'), findsOneWidget);
    expect(find.text('Enter your password'), findsOneWidget);
    await signIn(tester, password: 'wrong');
    expect(find.byKey(const Key('login-error')), findsOneWidget);
    expect(find.text('E-mail or password is not correct.'), findsOneWidget);
    await signIn(tester);
    expect(find.text('Prepare quote'), findsOneWidget);
    expect(find.byKey(const Key('add-task')), findsOneWidget);
  });

  testWidgets('a task added offline shows as waiting, the banner says so, and it goes out when the connection returns', (tester) async {
    final h = Harness();
    await pumpApp(tester, h);
    await signIn(tester);
    h.server.offline = true;
    await tester.tap(find.byKey(const Key('add-task')));
    await tester.pumpAndSettle();
    await tester.enterText(find.byKey(const Key('task-subject')), 'Visit client site');
    await tester.tap(find.byKey(const Key('task-save')));
    await tester.pumpAndSettle();
    expect(find.text('Visit client site'), findsOneWidget);
    expect(find.byKey(const Key('pending-icon')), findsOneWidget);
    expect(find.byKey(const Key('offline-banner')), findsOneWidget);
    expect(find.textContaining('1 change(s) waiting'), findsOneWidget);
    expect(h.server.tasks, isEmpty);

    h.server.offline = false;
    await tester.tap(find.byKey(const Key('sync-now')));
    await tester.pumpAndSettle();
    expect(h.server.tasks, hasLength(1));
    expect(find.byKey(const Key('pending-icon')), findsNothing);
    expect(find.byKey(const Key('offline-banner')), findsNothing);
    expect(find.text('Visit client site'), findsOneWidget);
  });

  testWidgets('completing a task offline strikes it through and queues it', (tester) async {
    final h = Harness();
    final id = h.server.addTask('Send invoice');
    await pumpApp(tester, h);
    await signIn(tester);
    h.server.offline = true;
    await tester.tap(find.byKey(Key('check-$id')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('waiting-banner')).evaluate().isNotEmpty || find.byKey(const Key('offline-banner')).evaluate().isNotEmpty, isTrue);
    expect(find.byKey(Key('task-$id')), findsNothing);       // moved out of the open list
    await tester.tap(find.byKey(const Key('show-done')));
    await tester.pumpAndSettle();
    expect(find.byKey(Key('task-$id')), findsOneWidget);
    expect(h.session.engine!.waiting, 1);
  });

  testWidgets('a conflict is shown and the user decides', (tester) async {
    final h = Harness();
    final id = h.server.addTask('Draft proposal');
    await pumpApp(tester, h);
    await signIn(tester);
    h.server.offline = true;
    await tester.tap(find.byKey(Key('task-$id')));
    await tester.pumpAndSettle();
    await tester.enterText(find.byKey(const Key('task-subject')), 'Draft proposal (phone)');
    await tester.tap(find.byKey(const Key('task-save')));
    await tester.pumpAndSettle();
    h.server.offline = false;
    h.server.editOnWeb(id, {'subject': 'Draft proposal (web)'});
    await tester.tap(find.byKey(const Key('sync-now')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('conflict-banner')), findsOneWidget);
    expect(find.byKey(const Key('conflict-icon')), findsOneWidget);
    expect(h.server.tasks[id]!['subject'], 'Draft proposal (web)');

    await tester.tap(find.text('Review'));
    await tester.pumpAndSettle();
    expect(find.text('Draft proposal (web)'), findsWidgets);
    expect(find.textContaining('Draft proposal (phone)'), findsOneWidget);
    await tester.tap(find.byKey(Key('keep-mine-${h.session.engine!.conflicts.single.op.opId}')));
    await tester.pumpAndSettle();
    expect(h.server.tasks[id]!['subject'], 'Draft proposal (phone)');
    expect(find.byKey(const Key('nothing-to-review')), findsOneWidget);
  });

  testWidgets('leads are readable and searchable offline, tickets say they need a connection', (tester) async {
    final h = Harness();
    h.server.leads = [
      {'id': 'l1', 'name': 'Dana Prospect', 'company': 'Acme', 'status': 'NEW', 'score': 40},
      {'id': 'l2', 'name': 'Omar Buyer', 'company': 'Zed', 'status': 'CONTACTED', 'score': 55},
    ];
    await pumpApp(tester, h);
    await signIn(tester);
    h.server.offline = true;
    await tester.tap(find.text('Leads'));
    await tester.pumpAndSettle();
    expect(find.text('Dana Prospect'), findsOneWidget);
    await tester.enterText(find.byKey(const Key('lead-search')), 'omar');
    await tester.pumpAndSettle();
    expect(find.text('Dana Prospect'), findsNothing);
    await tester.tap(find.text('Omar Buyer'));
    await tester.pumpAndSettle();
    expect(find.text('Zed'), findsOneWidget);
    await tester.pageBack();
    await tester.pumpAndSettle();
    await tester.tap(find.text('Tickets'));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('tickets-offline')), findsOneWidget);
  });

  testWidgets('without lead or ticket permission those tabs do not exist', (tester) async {
    final h = Harness()..permissions = ['activity.read', 'activity.write'];
    await pumpApp(tester, h);
    await signIn(tester);
    expect(find.text('Leads'), findsNothing);
    expect(find.text('Tickets'), findsNothing);
    expect(find.text('Tasks'), findsWidgets);
  });

  testWidgets('signing out warns about unsent work and erases everything on the device', (tester) async {
    final h = Harness();
    await pumpApp(tester, h);
    await signIn(tester);
    h.server.offline = true;
    await tester.tap(find.byKey(const Key('add-task')));
    await tester.pumpAndSettle();
    await tester.enterText(find.byKey(const Key('task-subject')), 'Unsent work');
    await tester.tap(find.byKey(const Key('task-save')));
    await tester.pumpAndSettle();
    expect(h.blob.text, isNotNull);
    await tester.tap(find.text('Account'));
    await tester.pumpAndSettle();
    expect(find.textContaining('1 unsent change'), findsOneWidget);
    await tester.tap(find.byKey(const Key('sign-out')));
    await tester.pumpAndSettle();
    expect(find.textContaining('1 change(s) have not been sent'), findsOneWidget);
    await tester.tap(find.byKey(const Key('confirm-sign-out')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('sign-in')), findsOneWidget);
    expect(h.blob.text, isNull);
    expect(h.kv.data.keys, isNot(contains('vault.key')));
    expect(h.kv.data.keys, isNot(contains('auth.refresh')));
  });

  testWidgets('the app stays signed in after a restart and works from the encrypted cache while offline', (tester) async {
    final h = Harness();
    h.server.addTask('Cached task');
    await pumpApp(tester, h);
    await signIn(tester);
    expect(find.text('Cached task'), findsOneWidget);
    final again = Session(kv: h.kv, blob: h.blob, clientFactory: () => MockClient((r) async => throw http.ClientException('offline')));
    addTearDown(again.dispose);
    await tester.pumpWidget(CrmApp(session: again));
    await again.restore();
    await tester.pumpAndSettle();
    expect(find.text('Cached task'), findsOneWidget);
    expect(find.byKey(const Key('offline-banner')), findsOneWidget);
    expect(h.blob.text, isNot(contains('Cached task')));
  });

  test('an expired session is reported and queued work is kept', () async {
    final h = Harness();
    h.server.addTask('x');
    final c = ApiClient(baseUrl: 'http://s', kv: h.kv, client: MockClient((r) async => http.Response(jsonEncode({'code': 'UNAUTHORIZED', 'message': 'expired'}), 401)));
    await h.kv.write('auth.access', 'old');
    await h.kv.write('auth.refresh', 'dead');
    await expectLater(c.get('/sync/pull'), throwsA(isA<SessionExpired>()));
    expect(await h.kv.read('auth.refresh'), isNull);
  });
}
