/// Records as the server sends them (camelCase JSON). Only the fields the app shows are kept.
class Task {
  Task({required this.id, required this.version, required this.subject, this.description, this.status = 'OPEN', this.priority = 'NORMAL',
      this.dueAt, this.outcome, this.leadName, this.accountName});
  final String id;
  final int version;
  final String subject;
  final String? description, dueAt, outcome, leadName, accountName;
  final String status, priority;

  bool get isLocal => id.startsWith('local-');
  bool get done => status == 'COMPLETED';
  DateTime? get due => dueAt == null ? null : DateTime.tryParse(dueAt!)?.toLocal();

  factory Task.fromJson(Map<String, dynamic> j) => Task(
        id: j['id'] as String,
        version: (j['version'] as num?)?.toInt() ?? 0,
        subject: (j['subject'] as String?) ?? '',
        description: j['description'] as String?,
        status: (j['status'] as String?) ?? 'OPEN',
        priority: (j['priority'] as String?) ?? 'NORMAL',
        dueAt: j['dueAt'] as String?,
        outcome: j['outcome'] as String?,
        leadName: j['leadName'] as String?,
        accountName: j['accountName'] as String?,
      );
  Map<String, dynamic> toJson() => {
        'id': id, 'version': version, 'subject': subject, 'description': description, 'status': status, 'priority': priority,
        'dueAt': dueAt, 'outcome': outcome, 'leadName': leadName, 'accountName': accountName,
      };

  /// This task with the given API fields applied (the same names the server uses).
  Task patched(Map<String, dynamic> f) => Task(
        id: id,
        version: version,
        subject: f.containsKey('subject') ? f['subject'] as String : subject,
        description: f.containsKey('description') ? f['description'] as String? : description,
        status: f.containsKey('status') ? f['status'] as String : status,
        priority: f.containsKey('priority') ? f['priority'] as String : priority,
        dueAt: f.containsKey('dueAt') ? f['dueAt'] as String? : dueAt,
        outcome: f.containsKey('outcome') ? f['outcome'] as String? : outcome,
        leadName: leadName,
        accountName: accountName,
      );
}

class Lead {
  Lead({required this.id, required this.name, this.company, this.status = 'NEW', this.rating, this.score = 0, this.email, this.phone,
      this.jobTitle, this.requirements, this.ownerName});
  final String id, name, status;
  final String? company, rating, email, phone, jobTitle, requirements, ownerName;
  final int score;
  factory Lead.fromJson(Map<String, dynamic> j) => Lead(
        id: j['id'] as String, name: (j['name'] as String?) ?? '', company: j['company'] as String?, status: (j['status'] as String?) ?? 'NEW',
        rating: j['rating'] as String?, score: (j['score'] as num?)?.toInt() ?? 0, email: j['email'] as String?, phone: j['phone'] as String?,
        jobTitle: j['jobTitle'] as String?, requirements: j['requirements'] as String?, ownerName: j['ownerName'] as String?,
      );
  Map<String, dynamic> toJson() => {
        'id': id, 'name': name, 'company': company, 'status': status, 'rating': rating, 'score': score, 'email': email, 'phone': phone,
        'jobTitle': jobTitle, 'requirements': requirements, 'ownerName': ownerName,
      };
}

enum OpType { create, update, complete }

/// One change made while offline, waiting to be sent. [opId] makes a repeated upload harmless on the server.
class PendingOp {
  PendingOp({required this.opId, required this.type, required this.taskId, required this.baseVersion, required this.fields, required this.createdAt});
  final String opId;
  OpType type;
  String taskId;
  int baseVersion;
  final Map<String, dynamic> fields;
  final String createdAt;

  String get apiType => switch (type) { OpType.create => 'TASK_CREATE', OpType.update => 'TASK_UPDATE', OpType.complete => 'TASK_COMPLETE' };

  Map<String, dynamic> toApi() => {
        'opId': opId, 'type': apiType,
        if (type != OpType.create) 'id': taskId,
        if (type != OpType.create) 'baseVersion': baseVersion,
        'fields': fields,
      };
  Map<String, dynamic> toJson() => {'opId': opId, 'type': type.name, 'taskId': taskId, 'baseVersion': baseVersion, 'fields': fields, 'createdAt': createdAt};
  factory PendingOp.fromJson(Map<String, dynamic> j) => PendingOp(
        opId: j['opId'] as String, type: OpType.values.byName(j['type'] as String), taskId: j['taskId'] as String,
        baseVersion: (j['baseVersion'] as num).toInt(), fields: Map<String, dynamic>.from(j['fields'] as Map), createdAt: j['createdAt'] as String,
      );
}

/// A change the server did not apply because the task changed after the phone last synced. The user decides.
class ConflictItem {
  ConflictItem({required this.op, required this.server});
  final PendingOp op;
  final Task server;
  Map<String, dynamic> toJson() => {'op': op.toJson(), 'server': server.toJson()};
  factory ConflictItem.fromJson(Map<String, dynamic> j) =>
      ConflictItem(op: PendingOp.fromJson(Map<String, dynamic>.from(j['op'] as Map)), server: Task.fromJson(Map<String, dynamic>.from(j['server'] as Map)));
}

/// A change the server refused for good (validation, permission, record gone). Shown once so nothing disappears silently.
class RejectedItem {
  RejectedItem({required this.op, required this.code, required this.message});
  final PendingOp op;
  final String code, message;
  Map<String, dynamic> toJson() => {'op': op.toJson(), 'code': code, 'message': message};
  factory RejectedItem.fromJson(Map<String, dynamic> j) => RejectedItem(
      op: PendingOp.fromJson(Map<String, dynamic>.from(j['op'] as Map)), code: j['code'] as String, message: j['message'] as String);
}

class Ticket {
  Ticket({required this.id, required this.number, required this.subject, required this.status, required this.priority, this.requesterName});
  final String id, number, subject, status, priority;
  final String? requesterName;
  factory Ticket.fromJson(Map<String, dynamic> j) => Ticket(
        id: j['id'] as String, number: (j['number'] as String?) ?? '', subject: (j['subject'] as String?) ?? '', status: (j['status'] as String?) ?? '',
        priority: (j['priority'] as String?) ?? '', requesterName: j['requesterName'] as String?);
}
