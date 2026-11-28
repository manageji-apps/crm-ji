import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:uuid/uuid.dart';

import 'api_client.dart';
import 'models.dart';
import 'storage.dart';

/// Offline tasks and cached leads (SRS 5.18).
///
/// * Changes to tasks are applied on the phone at once and queued. At most one queued change exists per task: a second edit is merged
///   into the first, so the server sees one operation per task and never a chain that could conflict with itself.
/// * The queue is sent one operation at a time; the server remembers each operation id, so a retry after a lost answer changes nothing twice.
/// * A change made on an old version comes back as a conflict. It is kept, with the server's version, until the user picks "keep mine" or
///   "use server's": nothing is overwritten silently, in either direction.
/// * Cached data is encrypted ([Vault]), erased on sign-out, and dropped when it has not been refreshed for the server's retention period.
class SyncEngine extends ChangeNotifier {
  SyncEngine({required this.vault, required this.api, DateTime Function()? clock, String Function()? newId})
      : _now = clock ?? DateTime.now,
        _newId = newId ?? (() => const Uuid().v4());
  final Vault vault;
  final SyncApi api;
  final DateTime Function() _now;
  final String Function() _newId;

  List<Task> tasks = [];
  List<Lead> leads = [];
  List<PendingOp> ops = [];
  List<ConflictItem> conflicts = [];
  List<RejectedItem> rejected = [];
  DateTime? lastSync;
  int retentionDays = 7;
  String? userId;
  bool syncing = false, offline = false, needsLogin = false, vaultProblem = false, expiredNotice = false;
  String? lastError;
  Future<void>? _running;

  bool hasPending(String taskId) => ops.any((o) => o.taskId == taskId);
  bool inConflict(String taskId) => conflicts.any((c) => c.op.taskId == taskId);
  int get waiting => ops.length;

  // ------------------------------------------------------------------ persistence

  /// Opens the vault for [user]. Data that belongs to someone else is destroyed, never shown.
  Future<void> open(String user) async {
    final r = await vault.load();
    vaultProblem = r.unreadable;
    if (r.unreadable) await vault.wipe();
    final d = r.data;
    userId = user;
    if (d == null || d['userId'] != user) {
      if (d != null) await vault.wipe();
      tasks = []; leads = []; ops = []; conflicts = []; rejected = []; lastSync = null;
    } else {
      tasks = _list(d['tasks'], Task.fromJson);
      leads = _list(d['leads'], Lead.fromJson);
      ops = _list(d['ops'], PendingOp.fromJson);
      conflicts = _list(d['conflicts'], ConflictItem.fromJson);
      rejected = _list(d['rejected'], RejectedItem.fromJson);
      lastSync = d['lastSync'] == null ? null : DateTime.parse(d['lastSync'] as String);
      retentionDays = (d['retentionDays'] as num?)?.toInt() ?? 7;
      _expire();
    }
    notifyListeners();
  }

  static List<T> _list<T>(dynamic v, T Function(Map<String, dynamic>) f) => [for (final x in (v as List? ?? const [])) f(Map<String, dynamic>.from(x as Map))];

  /// Cached records that have not been refreshed within the retention period are removed. Unsent changes stay (the user must not lose
  /// work), together with the tasks they belong to.
  void _expire() {
    final ls = lastSync;
    if (ls == null || _now().difference(ls) <= Duration(days: retentionDays)) return;
    final keep = {...ops.map((o) => o.taskId), ...conflicts.map((c) => c.op.taskId)};
    tasks = tasks.where((t) => keep.contains(t.id)).toList();
    leads = [];
    expiredNotice = true;
  }

  Future<void> _save() => vault.save({
        'userId': userId, 'lastSync': lastSync?.toIso8601String(), 'retentionDays': retentionDays,
        'tasks': tasks.map((t) => t.toJson()).toList(), 'leads': leads.map((l) => l.toJson()).toList(),
        'ops': ops.map((o) => o.toJson()).toList(), 'conflicts': conflicts.map((c) => c.toJson()).toList(),
        'rejected': rejected.map((r) => r.toJson()).toList(),
      });

  /// Device sign-out: everything cached on this phone is erased.
  Future<void> wipe() async {
    await vault.wipe();
    tasks = []; leads = []; ops = []; conflicts = []; rejected = []; lastSync = null; userId = null;
    needsLogin = false; offline = false; lastError = null; expiredNotice = false;
    notifyListeners();
  }

  // ------------------------------------------------------------------ changes made on the phone

  Future<Task> addTask(String subject, {String? description, String priority = 'NORMAL', DateTime? dueAt}) async {
    await _idle();
    final opId = _newId();
    final fields = <String, dynamic>{
      'subject': subject.trim(), 'priority': priority,
      if (description != null && description.trim().isNotEmpty) 'description': description.trim(),
      if (dueAt != null) 'dueAt': dueAt.toUtc().toIso8601String(),
    };
    final t = Task(id: 'local-$opId', version: 0, subject: fields['subject'] as String, description: fields['description'] as String?, priority: priority, dueAt: fields['dueAt'] as String?);
    tasks = [t, ...tasks];
    ops.add(PendingOp(opId: opId, type: OpType.create, taskId: t.id, baseVersion: 0, fields: fields, createdAt: _now().toUtc().toIso8601String()));
    await _changed();
    return t;
  }

  Future<void> updateTask(String id, Map<String, dynamic> fields) async {
    await _idle();
    _mutate(id, fields, completing: false);
    await _changed();
  }

  Future<void> completeTask(String id, {String? outcome}) async {
    await _idle();
    _mutate(id, {'status': 'COMPLETED', if (outcome != null && outcome.trim().isNotEmpty) 'outcome': outcome.trim()}, completing: true);
    await _changed();
  }

  void _mutate(String id, Map<String, dynamic> fields, {required bool completing}) {
    final i = tasks.indexWhere((t) => t.id == id);
    if (i < 0) throw StateError('unknown task');
    if (inConflict(id)) throw StateError('Resolve the conflict on this task first');
    final task = tasks[i];
    final pending = ops.where((o) => o.taskId == id).toList();
    if (pending.isEmpty) {
      final f = Map<String, dynamic>.from(fields);
      final onlyComplete = completing && f.keys.every((k) => k == 'status' || k == 'outcome');
      ops.add(PendingOp(
          opId: _newId(), type: onlyComplete ? OpType.complete : OpType.update, taskId: id, baseVersion: task.version,
          fields: onlyComplete ? {if (f['outcome'] != null) 'outcome': f['outcome']} : f, createdAt: _now().toUtc().toIso8601String()));
    } else {
      final op = pending.first;
      if (op.type == OpType.complete) {            // a completion that is also edited becomes one update
        op.type = OpType.update;
        op.fields['status'] = 'COMPLETED';
      }
      op.fields.addAll(fields);
    }
    tasks[i] = task.patched(fields);
  }

  Future<void> _changed() async {
    await _save();
    notifyListeners();
  }

  Future<void> _idle() async {
    if (_running != null) await _running;
  }

  // ------------------------------------------------------------------ talking to the server

  /// Sends the queue, then refreshes the cache. Safe to call at any time; a second call while one runs joins it.
  Future<void> sync() => _running ??= _sync().whenComplete(() => _running = null);

  Future<void> _sync() async {
    syncing = true;
    lastError = null;
    notifyListeners();
    try {
      await _push();
      await _pull();
      offline = false;
      needsLogin = false;
      expiredNotice = false;
    } on OfflineError {
      offline = true;
      lastError = 'No connection. Your changes are kept on this device and will be sent later.';
    } on SessionExpired {
      needsLogin = true;
      lastError = 'Your session has expired. Sign in again; your changes are kept.';
    } on ApiError catch (e) {
      lastError = e.message;
    } finally {
      syncing = false;
      await _save();
      notifyListeners();
    }
  }

  Future<void> _push() async {
    while (ops.isNotEmpty) {
      final op = ops.first;
      final r = await api.pushOne(op.toApi());
      ops.removeAt(0);
      switch (r['status']) {
        case 'APPLIED':
          final rec = Task.fromJson(Map<String, dynamic>.from(r['record'] as Map));
          final i = tasks.indexWhere((t) => t.id == op.taskId);
          if (i >= 0) {
            tasks[i] = rec;
          } else {
            tasks.insert(0, rec);
          }
          for (final o in ops.where((o) => o.taskId == op.taskId)) {
            o.taskId = rec.id;
            o.baseVersion = rec.version;
          }
        case 'CONFLICT':
          final server = r['server'];
          if (server is Map) {
            conflicts.add(ConflictItem(op: op, server: Task.fromJson(Map<String, dynamic>.from(server))));
          } else {
            tasks.removeWhere((t) => t.id == op.taskId);
            rejected.add(RejectedItem(op: op, code: 'NOT_FOUND', message: 'The task no longer exists on the server'));
          }
        default:
          if (op.type == OpType.create) tasks.removeWhere((t) => t.id == op.taskId);
          rejected.add(RejectedItem(op: op, code: (r['code'] as String?) ?? 'REJECTED', message: (r['message'] as String?) ?? 'The server did not accept this change'));
      }
      await _save();
      notifyListeners();
    }
  }

  Future<void> _pull() async {
    final d = await api.pull();
    final fresh = [for (final x in (d['tasks'] as List? ?? const [])) Task.fromJson(Map<String, dynamic>.from(x as Map))];
    final mine = {...ops.map((o) => o.taskId), ...conflicts.map((c) => c.op.taskId)};
    final keep = tasks.where((t) => mine.contains(t.id)).toList();      // tasks with unsent changes keep what the user did
    tasks = [...keep, ...fresh.where((t) => !mine.contains(t.id))];
    leads = [for (final x in (d['leads'] as List? ?? const [])) Lead.fromJson(Map<String, dynamic>.from(x as Map))];
    retentionDays = (d['retentionDays'] as num?)?.toInt() ?? retentionDays;
    lastSync = _now();
  }

  // ------------------------------------------------------------------ conflicts

  /// "Keep mine": the user's change is sent again, now against the version they have seen.
  Future<void> keepMine(String opId) async {
    await _idle();
    final i = conflicts.indexWhere((c) => c.op.opId == opId);
    if (i < 0) return;
    final c = conflicts.removeAt(i);
    final op = PendingOp(opId: _newId(), type: c.op.type, taskId: c.op.taskId, baseVersion: c.server.version, fields: Map.of(c.op.fields), createdAt: _now().toUtc().toIso8601String());
    ops.add(op);
    final t = tasks.indexWhere((t) => t.id == op.taskId);
    final merged = Task.fromJson(c.server.toJson()).patched(op.type == OpType.complete ? {'status': 'COMPLETED', ...op.fields} : op.fields);
    if (t >= 0) {
      tasks[t] = Task(id: merged.id, version: c.server.version, subject: merged.subject, description: merged.description, status: merged.status, priority: merged.priority,
          dueAt: merged.dueAt, outcome: merged.outcome, leadName: merged.leadName, accountName: merged.accountName);
    }
    await _changed();
  }

  /// "Use the server's": the phone's change is dropped and the server's version replaces it.
  Future<void> useServer(String opId) async {
    await _idle();
    final i = conflicts.indexWhere((c) => c.op.opId == opId);
    if (i < 0) return;
    final c = conflicts.removeAt(i);
    final t = tasks.indexWhere((t) => t.id == c.op.taskId);
    if (t >= 0) tasks[t] = c.server;
    await _changed();
  }

  Future<void> dismissRejected(String opId) async {
    rejected.removeWhere((r) => r.op.opId == opId);
    await _changed();
  }
}
