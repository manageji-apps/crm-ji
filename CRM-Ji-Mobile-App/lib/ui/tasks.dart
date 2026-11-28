import 'package:intl/intl.dart';
import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';

import '../data/models.dart';
import '../data/session.dart';
import '../data/sync_engine.dart';

final _day = DateFormat('d MMM');
final _dayTime = DateFormat('d MMM, HH:mm');

class TasksScreen extends StatefulWidget {
  const TasksScreen({super.key});
  @override
  State<TasksScreen> createState() => _TasksScreenState();
}

class _TasksScreenState extends State<TasksScreen> {
  bool _showDone = false;

  @override
  Widget build(BuildContext context) {
    final s = context.watch<Session>();
    final e = s.engine!;
    final canWrite = s.can('activity.write');
    final open = e.tasks.where((t) => !t.done).toList()..sort(_byDue);
    final done = e.tasks.where((t) => t.done).toList();
    final now = DateTime.now();
    final startOfToday = DateTime(now.year, now.month, now.day);
    List<Task> pick(bool Function(Task) f) => open.where(f).toList();
    final overdue = pick((t) => t.due != null && t.due!.isBefore(startOfToday));
    final today = pick((t) => t.due != null && !t.due!.isBefore(startOfToday) && t.due!.isBefore(startOfToday.add(const Duration(days: 1))));
    final later = pick((t) => t.due != null && !t.due!.isBefore(startOfToday.add(const Duration(days: 1))));
    final undated = pick((t) => t.due == null);

    Widget section(String title, List<Task> list, {Color? color}) => list.isEmpty
        ? const SizedBox.shrink()
        : Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
            Padding(padding: const EdgeInsets.fromLTRB(16, 16, 16, 4), child: Text('$title (${list.length})', style: Theme.of(context).textTheme.titleSmall?.copyWith(color: color))),
            for (final t in list) _TaskTile(task: t, engine: e, canWrite: canWrite),
          ]);

    return Scaffold(
      floatingActionButton: canWrite ? FloatingActionButton.extended(key: const Key('add-task'), onPressed: () => _edit(context, e, null), icon: const Icon(Icons.add), label: const Text('New task')) : null,
      body: RefreshIndicator(
        onRefresh: e.sync,
        child: ListView(padding: const EdgeInsets.only(bottom: 96), children: [
          if (open.isEmpty && !_showDone)
            const Padding(padding: EdgeInsets.all(32), child: Center(child: Text('No open tasks. Pull down to refresh.', key: Key('no-tasks')))),
          section('Overdue', overdue, color: Theme.of(context).colorScheme.error),
          section('Today', today),
          section('Coming up', later),
          section('No date', undated),
          SwitchListTile(key: const Key('show-done'), title: Text('Show completed (${done.length})'), value: _showDone, onChanged: (v) => setState(() => _showDone = v)),
          if (_showDone) for (final t in done) _TaskTile(task: t, engine: e, canWrite: canWrite),
        ]),
      ),
    );
  }

  static int _byDue(Task a, Task b) {
    if (a.due == null && b.due == null) return 0;
    if (a.due == null) return 1;
    if (b.due == null) return -1;
    return a.due!.compareTo(b.due!);
  }
}

class _TaskTile extends StatelessWidget {
  const _TaskTile({required this.task, required this.engine, required this.canWrite});
  final Task task;
  final SyncEngine engine;
  final bool canWrite;

  @override
  Widget build(BuildContext context) {
    final pending = engine.hasPending(task.id), conflict = engine.inConflict(task.id);
    final due = task.due;
    final sub = [
      if (due != null) (due.hour == 0 && due.minute == 0 ? _day.format(due) : _dayTime.format(due)),
      if (task.priority == 'HIGH' || task.priority == 'URGENT') task.priority.toLowerCase(),
      if (task.leadName != null) task.leadName!,
      if (task.accountName != null) task.accountName!,
    ].join(' · ');
    return ListTile(
      key: Key('task-${task.id}'),
      leading: Checkbox(
        key: Key('check-${task.id}'), value: task.done,
        onChanged: canWrite && !task.done && !conflict ? (_) => engine.completeTask(task.id).then((_) => engine.sync()) : null),
      title: Text(task.subject, style: task.done ? const TextStyle(decoration: TextDecoration.lineThrough) : null),
      subtitle: sub.isEmpty ? null : Text(sub),
      trailing: conflict
          ? const Icon(Icons.warning_amber, key: Key('conflict-icon'))
          : pending ? const Tooltip(message: 'Waiting to be sent', child: Icon(Icons.cloud_upload_outlined, key: Key('pending-icon'), size: 20)) : null,
      onTap: () => _edit(context, engine, task),
    );
  }
}

Future<void> _edit(BuildContext context, SyncEngine e, Task? t) {
  final canWrite = context.read<Session>().can('activity.write');
  return showModalBottomSheet(
    context: context, isScrollControlled: true, useSafeArea: true,
    builder: (_) => Padding(padding: EdgeInsets.only(bottom: MediaQuery.of(context).viewInsets.bottom), child: _TaskForm(engine: e, task: t, canWrite: canWrite)),
  );
}

class _TaskForm extends StatefulWidget {
  const _TaskForm({required this.engine, required this.task, required this.canWrite});
  final SyncEngine engine;
  final Task? task;
  final bool canWrite;
  @override
  State<_TaskForm> createState() => _TaskFormState();
}

class _TaskFormState extends State<_TaskForm> {
  late final _subject = TextEditingController(text: widget.task?.subject);
  late final _desc = TextEditingController(text: widget.task?.description);
  late final _outcome = TextEditingController(text: widget.task?.outcome);
  late String _priority = widget.task?.priority ?? 'NORMAL';
  late DateTime? _due = widget.task?.due;
  String? _err;

  Future<void> _save() async {
    if (_subject.text.trim().isEmpty) { setState(() => _err = 'Give the task a title'); return; }
    final e = widget.engine, t = widget.task, nav = Navigator.of(context);
    if (t == null) {
      await e.addTask(_subject.text, description: _desc.text, priority: _priority, dueAt: _due);
    } else {
      final f = <String, dynamic>{};
      if (_subject.text.trim() != t.subject) f['subject'] = _subject.text.trim();
      if (_desc.text.trim() != (t.description ?? '')) f['description'] = _desc.text.trim().isEmpty ? null : _desc.text.trim();
      if (_priority != t.priority) f['priority'] = _priority;
      if (_due?.toUtc().toIso8601String() != (t.due?.toUtc().toIso8601String())) f['dueAt'] = _due?.toUtc().toIso8601String();
      if (t.done && _outcome.text.trim() != (t.outcome ?? '')) f['outcome'] = _outcome.text.trim();
      if (f.isNotEmpty) await e.updateTask(t.id, f);
    }
    nav.pop();
    await e.sync();
  }

  Future<void> _pickDue() async {
    final d = await showDatePicker(context: context, initialDate: _due ?? DateTime.now(), firstDate: DateTime(2020), lastDate: DateTime(2100));
    if (d == null || !mounted) return;
    final tm = await showTimePicker(context: context, initialTime: TimeOfDay.fromDateTime(_due ?? DateTime(d.year, d.month, d.day, 9)));
    setState(() => _due = DateTime(d.year, d.month, d.day, tm?.hour ?? 9, tm?.minute ?? 0));
  }

  @override
  Widget build(BuildContext context) {
    final t = widget.task;
    final locked = t != null && widget.engine.inConflict(t.id);
    final ro = !widget.canWrite || locked;
    return SingleChildScrollView(
      padding: const EdgeInsets.all(16),
      child: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
        Text(t == null ? 'New task' : 'Task', style: Theme.of(context).textTheme.titleLarge),
        if (locked) const Padding(padding: EdgeInsets.only(top: 8), child: Text('This task has a conflict. Resolve it from the banner first.')),
        const SizedBox(height: 12),
        TextField(key: const Key('task-subject'), controller: _subject, enabled: !ro, decoration: InputDecoration(labelText: 'Title', border: const OutlineInputBorder(), errorText: _err)),
        const SizedBox(height: 12),
        TextField(key: const Key('task-desc'), controller: _desc, enabled: !ro, maxLines: 3, decoration: const InputDecoration(labelText: 'Notes', border: OutlineInputBorder())),
        const SizedBox(height: 12),
        DropdownButtonFormField<String>(
          key: const Key('task-priority'), initialValue: _priority, decoration: const InputDecoration(labelText: 'Priority', border: OutlineInputBorder()),
          items: const ['LOW', 'NORMAL', 'HIGH', 'URGENT'].map((p) => DropdownMenuItem(value: p, child: Text(p[0] + p.substring(1).toLowerCase()))).toList(),
          onChanged: ro ? null : (v) => setState(() => _priority = v!)),
        const SizedBox(height: 12),
        OutlinedButton.icon(
          key: const Key('task-due'), onPressed: ro ? null : _pickDue, icon: const Icon(Icons.event),
          label: Text(_due == null ? 'No due date' : _dayTime.format(_due!))),
        if (_due != null && !ro) Align(alignment: Alignment.centerLeft, child: TextButton(onPressed: () => setState(() => _due = null), child: const Text('Clear date'))),
        if (t != null && t.done) ...[
          const SizedBox(height: 12),
          TextField(controller: _outcome, enabled: !ro, decoration: const InputDecoration(labelText: 'Outcome', border: OutlineInputBorder())),
        ],
        const SizedBox(height: 16),
        Row(children: [
          if (t != null && !t.done && !ro) Expanded(child: OutlinedButton(key: const Key('task-complete'), onPressed: () async {
            final nav = Navigator.of(context);
            await widget.engine.completeTask(t.id, outcome: _outcome.text);
            nav.pop();
            await widget.engine.sync();
          }, child: const Text('Mark done'))),
          if (t != null && !t.done && !ro) const SizedBox(width: 12),
          Expanded(child: FilledButton(key: const Key('task-save'), onPressed: ro ? null : _save, child: const Text('Save'))),
        ]),
      ]),
    );
  }
}
