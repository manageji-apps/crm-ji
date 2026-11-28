import 'package:crm_ji_mobile/data/models.dart';
import 'package:crm_ji_mobile/data/storage.dart';
import 'package:crm_ji_mobile/data/sync_engine.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fake_server.dart';

void main() {
  late FakeServer server;
  late MemoryKv kv;
  late MemoryBlob blob;
  late DateTime now;
  var seq = 0;

  SyncEngine engine() => SyncEngine(vault: Vault(kv, blob), api: server, clock: () => now, newId: () => 'op-${++seq}');

  setUp(() {
    server = FakeServer();
    kv = MemoryKv();
    blob = MemoryBlob();
    now = DateTime.utc(2027, 1, 10, 9);
    seq = 0;
  });

  Future<SyncEngine> start({String user = 'u1'}) async {
    final e = engine();
    await e.open(user);
    return e;
  }

  test('a task created, edited and completed offline is ONE queued change, sent once, and the local id is replaced', () async {
    final e = await start();
    server.offline = true;
    final t = await e.addTask('Call Acme', priority: 'HIGH');
    await e.updateTask(t.id, {'description': 'about renewal'});
    await e.completeTask(t.id, outcome: 'agreed');
    expect(e.ops, hasLength(1));
    expect(e.ops.single.type, OpType.create);
    expect(e.ops.single.fields, containsPair('status', 'COMPLETED'));
    expect(e.tasks.single.done, isTrue);
    await e.sync();
    expect(e.offline, isTrue);
    expect(e.waiting, 1);

    server.offline = false;
    await e.sync();
    expect(e.offline, isFalse);
    expect(e.waiting, 0);
    expect(server.tasks, hasLength(1));
    expect(server.tasks.values.single['subject'], 'Call Acme');
    expect(e.tasks.single.id, startsWith('srv-'));
    expect(e.tasks.single.isLocal, isFalse);
    expect(e.tasks.single.description, 'about renewal');
  });

  test('queued work survives a restart of the app', () async {
    final e = await start();
    server.offline = true;
    await e.addTask('Survives');
    final again = await start();
    expect(again.ops, hasLength(1));
    expect(again.tasks.single.subject, 'Survives');
    server.offline = false;
    await again.sync();
    expect(server.tasks, hasLength(1));
  });

  test('a lost answer does not create the task twice when the phone retries', () async {
    final e = await start();
    await e.addTask('Only once');
    server.dropNextResponse = true;
    await e.sync();
    expect(e.offline, isTrue);
    expect(server.tasks, hasLength(1));
    expect(e.waiting, 1);
    await e.sync();
    expect(server.tasks, hasLength(1));
    expect(e.waiting, 0);
    expect(e.tasks.single.id, startsWith('srv-'));
  });

  test('editing a synced task queues an update on the version the phone has, and later edits are merged into it', () async {
    final id = server.addTask('Send proposal');
    final e = await start();
    await e.sync();
    server.offline = true;
    await e.updateTask(id, {'subject': 'Send proposal v2'});
    await e.updateTask(id, {'priority': 'HIGH'});
    expect(e.ops, hasLength(1));
    expect(e.ops.single.baseVersion, 1);
    expect(e.ops.single.fields, {'subject': 'Send proposal v2', 'priority': 'HIGH'});
    server.offline = false;
    await e.sync();
    expect(server.tasks[id]!['subject'], 'Send proposal v2');
    expect(server.tasks[id]!['version'], 2);
    expect(e.tasks.single.version, 2);
  });

  test('a change on an old version is a conflict: nothing is overwritten and the user chooses', () async {
    final id = server.addTask('Send proposal');
    final e = await start();
    await e.sync();
    server.offline = true;
    await e.updateTask(id, {'description': 'from the phone'});
    server.offline = false;
    server.editOnWeb(id, {'subject': 'Send revised proposal'});
    await e.sync();
    expect(e.conflicts, hasLength(1));
    expect(e.waiting, 0);
    expect(server.tasks[id]!.containsKey('description'), isFalse);
    expect(e.inConflict(id), isTrue);
    expect(() => e.updateTask(id, {'priority': 'LOW'}), throwsStateError);
    expect(e.tasks.single.description, 'from the phone');

    await e.keepMine(e.conflicts.single.op.opId);
    expect(e.conflicts, isEmpty);
    expect(e.ops.single.baseVersion, 2);
    await e.sync();
    expect(server.tasks[id]!['description'], 'from the phone');
    expect(server.tasks[id]!['subject'], 'Send revised proposal');
    expect(e.tasks.single.version, 3);
  });

  test('"use the server\'s" drops the phone change', () async {
    final id = server.addTask('Call back');
    final e = await start();
    await e.sync();
    await e.updateTask(id, {'subject': 'Call back tomorrow'});
    server.editOnWeb(id, {'subject': 'Call back Friday'});
    await e.sync();
    expect(e.conflicts, hasLength(1));
    await e.useServer(e.conflicts.single.op.opId);
    expect(e.conflicts, isEmpty);
    expect(e.tasks.single.subject, 'Call back Friday');
    await e.sync();
    expect(server.tasks[id]!['subject'], 'Call back Friday');
    expect(e.waiting, 0);
  });

  test('completing something somebody else already completed is not a conflict', () async {
    final id = server.addTask('Done elsewhere');
    final e = await start();
    await e.sync();
    server.offline = true;
    await e.completeTask(id);
    expect(e.ops.single.type, OpType.complete);
    server.offline = false;
    server.editOnWeb(id, {'status': 'COMPLETED', 'outcome': 'web'});
    await e.sync();
    expect(e.conflicts, isEmpty);
    expect(e.tasks.single.done, isTrue);
    expect(server.tasks[id]!['outcome'], 'web');
  });

  test('a refused change is kept visible until dismissed, and a refused new task disappears from the list', () async {
    final e = await start();
    await e.addTask('   ');   // the phone lets it through; the server refuses it
    await e.sync();
    expect(e.rejected, hasLength(1));
    expect(e.rejected.single.code, 'VALIDATION_FAILED');
    expect(e.tasks, isEmpty);
    await e.dismissRejected(e.rejected.single.op.opId);
    expect(e.rejected, isEmpty);
  });

  test('refreshing never overwrites a task that has unsent changes, and drops tasks removed on the server', () async {
    final keep = server.addTask('Mine');
    final gone = server.addTask('Will vanish');
    final e = await start();
    await e.sync();
    server.offline = true;
    await e.updateTask(keep, {'subject': 'Mine, edited offline'});
    server.offline = false;
    server.tasks.remove(gone);
    // refresh only (the queue is non-empty so sync would push first): emulate a pull by syncing with the push blocked by a conflict
    server.editOnWeb(keep, {'priority': 'LOW'});
    await e.sync();
    expect(e.tasks.any((t) => t.id == gone), isFalse);
    expect(e.tasks.firstWhere((t) => t.id == keep).subject, 'Mine, edited offline');
  });

  test('cached data that was not refreshed within the retention period is removed, but unsent work is kept', () async {
    server.addTask('Old cached');
    final e = await start();
    await e.sync();
    server.leads = [{'id': 'l1', 'name': 'Cached Lead'}];
    await e.sync();
    expect(e.leads, hasLength(1));
    server.offline = true;
    await e.addTask('Unsent');
    now = now.add(const Duration(days: 8));
    final back = await start();
    expect(back.expiredNotice, isTrue);
    expect(back.leads, isEmpty);
    expect(back.tasks.map((t) => t.subject), ['Unsent']);
    expect(back.ops, hasLength(1));
  });

  test('data belonging to another user is destroyed, never shown', () async {
    server.addTask('Alice task');
    final a = await start(user: 'alice');
    await a.sync();
    expect(a.tasks, hasLength(1));
    final b = await start(user: 'bob');
    expect(b.tasks, isEmpty);
    expect(b.ops, isEmpty);
  });

  test('signing out erases the cache, the queue and the key', () async {
    final e = await start();
    server.offline = true;
    await e.addTask('Erase me');
    await e.wipe();
    expect(e.tasks, isEmpty);
    expect(blob.text, isNull);
    expect(kv.data.containsKey('vault.key'), isFalse);
  });

  test('a damaged vault is reported and replaced by an empty one', () async {
    final e = await start();
    await e.addTask('x');
    blob.text = 'AAAA${blob.text!.substring(4)}';
    final again = await start();
    expect(again.vaultProblem, isTrue);
    expect(again.tasks, isEmpty);
  });
}
