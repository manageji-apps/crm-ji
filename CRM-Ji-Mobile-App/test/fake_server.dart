import 'package:crm_ji_mobile/data/api_client.dart';

/// A stand-in server that follows the same sync rules as the real one: operation ids are remembered, versions are checked,
/// a stale change is a conflict, validation failures are refusals.
class FakeServer implements SyncApi {
  final Map<String, Map<String, dynamic>> tasks = {};
  final Map<String, Map<String, dynamic>> _applied = {};
  List<Map<String, dynamic>> leads = [];
  bool offline = false;
  bool dropNextResponse = false; // the change is applied but the phone never hears about it
  int pushes = 0, _n = 0;

  String addTask(String subject, {String status = 'OPEN'}) {
    final id = 'srv-${++_n}';
    tasks[id] = {'id': id, 'version': 1, 'subject': subject, 'status': status, 'priority': 'NORMAL'};
    return id;
  }

  /// A change made by somebody else (the web app).
  void editOnWeb(String id, Map<String, dynamic> f) {
    final t = tasks[id]!;
    t.addAll(f);
    t['version'] = (t['version'] as int) + 1;
  }

  @override
  Future<Map<String, dynamic>> pull() async {
    if (offline) throw OfflineError();
    return {'serverTime': DateTime.now().toIso8601String(), 'retentionDays': 7, 'tasks': tasks.values.map((t) => Map<String, dynamic>.from(t)).toList(), 'leads': leads};
  }

  @override
  Future<Map<String, dynamic>> pushOne(Map<String, dynamic> op) async {
    if (offline) throw OfflineError();
    pushes++;
    final opId = op['opId'] as String;
    if (_applied.containsKey(opId)) return {..._applied[opId]!, 'replayed': true};
    final f = Map<String, dynamic>.from(op['fields'] as Map);
    Map<String, dynamic> res;
    switch (op['type']) {
      case 'TASK_CREATE':
        if ((f['subject'] as String?)?.trim().isEmpty ?? true) {
          res = {'opId': opId, 'status': 'REJECTED', 'code': 'VALIDATION_FAILED', 'message': 'Validation failed'};
        } else {
          final id = 'srv-${++_n}';
          tasks[id] = {'id': id, 'version': 1, 'status': 'OPEN', 'priority': 'NORMAL', ...f};
          res = {'opId': opId, 'status': 'APPLIED', 'record': Map<String, dynamic>.from(tasks[id]!)};
        }
      case 'TASK_UPDATE' || 'TASK_COMPLETE':
        final t = tasks[op['id']];
        if (t == null) {
          res = {'opId': opId, 'status': 'REJECTED', 'code': 'NOT_FOUND', 'message': 'Task not found'};
        } else if (op['type'] == 'TASK_COMPLETE' && t['status'] == 'COMPLETED') {
          res = {'opId': opId, 'status': 'APPLIED', 'record': Map<String, dynamic>.from(t), 'note': 'The task was already completed'};
        } else if (t['version'] != op['baseVersion']) {
          res = {'opId': opId, 'status': 'CONFLICT', 'code': 'VERSION_CONFLICT', 'message': 'changed', 'server': Map<String, dynamic>.from(t)};
        } else {
          t.addAll(f);
          if (op['type'] == 'TASK_COMPLETE') t['status'] = 'COMPLETED';
          t['version'] = (t['version'] as int) + 1;
          res = {'opId': opId, 'status': 'APPLIED', 'record': Map<String, dynamic>.from(t)};
        }
      default:
        res = {'opId': opId, 'status': 'REJECTED', 'code': 'VALIDATION_FAILED', 'message': 'bad type'};
    }
    _applied[opId] = res;
    if (dropNextResponse) {
      dropNextResponse = false;
      throw OfflineError();
    }
    return res;
  }
}
