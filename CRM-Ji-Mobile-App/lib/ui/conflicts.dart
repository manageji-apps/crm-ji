import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';

import '../data/session.dart';

String _describe(Map<String, dynamic> f) {
  const names = {'subject': 'Title', 'description': 'Notes', 'priority': 'Priority', 'dueAt': 'Due', 'status': 'Status', 'outcome': 'Outcome'};
  return [for (final e in f.entries) '${names[e.key] ?? e.key}: ${e.value ?? '(cleared)'}'].join('\n');
}

/// Changes that need a decision, and changes the server refused. Nothing here is resolved automatically.
class ConflictsScreen extends StatelessWidget {
  const ConflictsScreen({super.key});
  @override
  Widget build(BuildContext context) {
    final e = context.watch<Session>().engine!;
    return Scaffold(
      appBar: AppBar(title: const Text('Changes to review')),
      body: ListView(padding: const EdgeInsets.all(12), children: [
        if (e.conflicts.isEmpty && e.rejected.isEmpty) const Padding(padding: EdgeInsets.all(32), child: Center(child: Text('Nothing to review.', key: Key('nothing-to-review')))),
        for (final c in e.conflicts)
          Card(
            key: Key('conflict-${c.op.opId}'),
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Text(c.server.subject, style: Theme.of(context).textTheme.titleMedium),
                const SizedBox(height: 4),
                const Text('This task was changed by someone else after you last synced.'),
                const SizedBox(height: 12),
                Text('Your change', style: Theme.of(context).textTheme.labelLarge),
                Text(_describe(c.op.fields.isEmpty ? {'status': 'Completed'} : c.op.fields)),
                const SizedBox(height: 8),
                Text('On the server now', style: Theme.of(context).textTheme.labelLarge),
                Text('Title: ${c.server.subject}\nStatus: ${c.server.status}\nPriority: ${c.server.priority}${c.server.description == null ? '' : '\nNotes: ${c.server.description}'}'),
                const SizedBox(height: 12),
                Row(children: [
                  Expanded(child: OutlinedButton(key: Key('use-server-${c.op.opId}'), onPressed: () => e.useServer(c.op.opId), child: const Text("Use the server's"))),
                  const SizedBox(width: 12),
                  Expanded(child: FilledButton(key: Key('keep-mine-${c.op.opId}'), onPressed: () async { await e.keepMine(c.op.opId); await e.sync(); }, child: const Text('Keep mine'))),
                ]),
              ]),
            ),
          ),
        for (final r in e.rejected)
          Card(
            key: Key('rejected-${r.op.opId}'),
            child: ListTile(
              title: Text(r.op.fields['subject'] as String? ?? 'A change to a task'), subtitle: Text('Refused: ${r.message}\n${_describe(r.op.fields)}'), isThreeLine: true,
              trailing: TextButton(onPressed: () => e.dismissRejected(r.op.opId), child: const Text('Dismiss'))),
          ),
      ]),
    );
  }
}
