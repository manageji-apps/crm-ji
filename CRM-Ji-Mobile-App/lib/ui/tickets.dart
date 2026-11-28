import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';

import '../data/api_client.dart';
import '../data/models.dart';
import '../data/session.dart';

/// Tickets need a connection: they are not cached and cannot be changed offline.
class TicketsScreen extends StatefulWidget {
  const TicketsScreen({super.key});
  @override
  State<TicketsScreen> createState() => _TicketsScreenState();
}

class _TicketsScreenState extends State<TicketsScreen> {
  late Future<List<Ticket>> _future = _load();

  Future<List<Ticket>> _load() async {
    final api = context.read<Session>().api!;
    final r = await api.get('/tickets', query: {'size': '50'}) as Map;
    return [for (final x in (r['items'] as List)) Ticket.fromJson(Map<String, dynamic>.from(x as Map))]
        .where((t) => t.status != 'CLOSED').toList();
  }

  @override
  Widget build(BuildContext context) {
    return RefreshIndicator(
      onRefresh: () async { setState(() => _future = _load()); await _future.catchError((_) => <Ticket>[]); },
      child: FutureBuilder<List<Ticket>>(
        future: _future,
        builder: (c, snap) {
          if (snap.connectionState != ConnectionState.done) return const Center(child: CircularProgressIndicator());
          if (snap.hasError) {
            final off = snap.error is OfflineError;
            return ListView(children: [Padding(padding: const EdgeInsets.all(32), child: Center(child: Text(off ? 'Tickets need a connection. Pull down to try again.' : snap.error.toString(), key: const Key('tickets-offline'), textAlign: TextAlign.center)))]);
          }
          final list = snap.data!;
          if (list.isEmpty) return ListView(children: const [Padding(padding: EdgeInsets.all(32), child: Center(child: Text('No open tickets.')))]);
          return ListView.separated(
            itemCount: list.length, separatorBuilder: (_, _) => const Divider(height: 1),
            itemBuilder: (c, i) {
              final t = list[i];
              return ListTile(
                key: Key('ticket-${t.id}'), title: Text('${t.number} · ${t.subject}'), subtitle: Text([t.status.replaceAll('_', ' ').toLowerCase(), t.priority.toLowerCase(), if (t.requesterName != null) t.requesterName!].join(' · ')),
                onTap: () => Navigator.of(c).push(MaterialPageRoute(builder: (_) => TicketDetail(id: t.id))));
            });
        },
      ),
    );
  }
}

class TicketDetail extends StatefulWidget {
  const TicketDetail({super.key, required this.id});
  final String id;
  @override
  State<TicketDetail> createState() => _TicketDetailState();
}

class _TicketDetailState extends State<TicketDetail> {
  Map<String, dynamic>? _t;
  String? _error;
  final _reply = TextEditingController();
  bool _internal = false, _busy = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final r = await context.read<Session>().api!.get('/tickets/${widget.id}');
      if (mounted) setState(() { _t = Map<String, dynamic>.from(r as Map); _error = null; });
    } catch (e) {
      if (mounted) setState(() => _error = e is OfflineError ? 'This ticket needs a connection.' : e.toString());
    }
  }

  Future<void> _send() async {
    if (_reply.text.trim().isEmpty) return;
    setState(() => _busy = true);
    try {
      await context.read<Session>().api!.post('/tickets/${widget.id}/comments', {'body': _reply.text.trim(), 'internal': _internal});
      _reply.clear();
      await _load();
    } on OfflineError {
      if (mounted) ScaffoldMessenger.of(context).showSnackBar(const SnackBar(content: Text('No connection: replies are not saved offline. Try again when online.')));
    } on ApiError catch (e) {
      if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(e.message)));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final t = _t;
    final canWork = t?['canWork'] == true && !{'RESOLVED', 'CLOSED'}.contains(t?['status']);
    return Scaffold(
      appBar: AppBar(title: Text(t == null ? 'Ticket' : '${t['number']}')),
      body: _error != null
          ? Center(child: Padding(padding: const EdgeInsets.all(24), child: Text(_error!, key: const Key('ticket-error'))))
          : t == null
              ? const Center(child: CircularProgressIndicator())
              : Column(children: [
                  Expanded(child: ListView(padding: const EdgeInsets.all(16), children: [
                    Text(t['subject'] as String, style: Theme.of(context).textTheme.titleLarge),
                    const SizedBox(height: 4),
                    Text('${(t['status'] as String).replaceAll('_', ' ').toLowerCase()} · ${(t['priority'] as String).toLowerCase()}'),
                    if (t['description'] != null) Padding(padding: const EdgeInsets.only(top: 12), child: Text(t['description'] as String)),
                    const Divider(height: 32),
                    for (final c in (t['comments'] as List).cast<Map>())
                      Card(
                        color: c['internal'] == true ? Theme.of(context).colorScheme.tertiaryContainer : null,
                        child: ListTile(
                          title: Text('${c['fromCustomer'] == true ? 'Customer' : (c['authorName'] ?? 'Agent')}${c['internal'] == true ? ' · internal note' : ''}', style: Theme.of(context).textTheme.labelMedium),
                          subtitle: Text(c['body'] as String))),
                  ])),
                  if (canWork)
                    SafeArea(child: Padding(padding: const EdgeInsets.all(12), child: Column(children: [
                      TextField(key: const Key('ticket-reply'), controller: _reply, minLines: 1, maxLines: 4, decoration: const InputDecoration(hintText: 'Reply to the customer', border: OutlineInputBorder())),
                      Row(children: [
                        Checkbox(value: _internal, onChanged: (v) => setState(() => _internal = v!)), const Text('Internal note'), const Spacer(),
                        FilledButton(key: const Key('ticket-send'), onPressed: _busy ? null : _send, child: const Text('Send')),
                      ]),
                    ]))),
                ]),
    );
  }
}
