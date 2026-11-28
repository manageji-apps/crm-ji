import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';

import '../data/api_client.dart';
import '../data/session.dart';

/// Online-only enterprise features (calendar, field visits, chat, notifications). Nothing here is cached or queued offline: an offline phone
/// is told so instead of silently losing a message or a check-in.
class MoreScreen extends StatelessWidget {
  const MoreScreen({super.key});
  @override
  Widget build(BuildContext context) {
    final s = context.watch<Session>();
    Widget tile(String key, IconData icon, String title, Widget Function() page) => ListTile(
        key: Key(key), leading: Icon(icon), title: Text(title), trailing: const Icon(Icons.chevron_right),
        onTap: () => Navigator.of(context).push(MaterialPageRoute(builder: (_) => page())));
    return ListView(children: [
      if (s.can('calendar.read')) tile('more-calendar', Icons.calendar_month, 'Calendar', () => const CalendarScreen()),
      if (s.can('visit.read')) tile('more-visits', Icons.directions_car_outlined, 'Field visits', () => const VisitsScreen()),
      if (s.can('chat.use')) tile('more-chat', Icons.chat_bubble_outline, 'Chat', () => const ChatListScreen()),
      tile('more-notifications', Icons.notifications_none, 'Notifications', () => const NotificationsScreen()),
    ]);
  }
}

/// Shared loader: runs [load], shows the spinner, the offline message or the error, then [builder].
class _Loader<T> extends StatefulWidget {
  const _Loader({required this.load, required this.builder, required this.title, this.fab});
  final Future<T> Function(ApiClient api) load;
  final Widget Function(BuildContext, T, VoidCallback reload) builder;
  final String title;
  final Widget Function(VoidCallback reload)? fab;
  @override
  State<_Loader<T>> createState() => _LoaderState<T>();
}

class _LoaderState<T> extends State<_Loader<T>> {
  late Future<T> _f = widget.load(context.read<Session>().api!);
  void _reload() => setState(() => _f = widget.load(context.read<Session>().api!));
  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: Text(widget.title)),
        floatingActionButton: widget.fab?.call(_reload),
        body: FutureBuilder<T>(
          future: _f,
          builder: (c, snap) {
            if (snap.connectionState != ConnectionState.done) return const Center(child: CircularProgressIndicator());
            if (snap.hasError) {
              final off = snap.error is OfflineError;
              return Center(child: Padding(padding: const EdgeInsets.all(32), child: Text(off ? '${widget.title} needs a connection.' : snap.error.toString(), key: const Key('more-error'), textAlign: TextAlign.center)));
            }
            return RefreshIndicator(onRefresh: () async => _reload(), child: widget.builder(c, snap.data as T, _reload));
          }),
      );
}

String _when(dynamic iso) {
  final t = DateTime.tryParse('$iso')?.toLocal();
  if (t == null) return '';
  String two(int n) => n.toString().padLeft(2, '0');
  return '${t.year}-${two(t.month)}-${two(t.day)} ${two(t.hour)}:${two(t.minute)}';
}

class CalendarScreen extends StatelessWidget {
  const CalendarScreen({super.key});
  @override
  Widget build(BuildContext context) => _Loader<List>(
        title: 'Calendar',
        load: (api) async {
          final from = DateTime.now().toUtc().subtract(const Duration(hours: 12)), to = from.add(const Duration(days: 14));
          return await api.get('/calendar', query: {'from': from.toIso8601String(), 'to': to.toIso8601String()}) as List;
        },
        builder: (c, list, _) => list.isEmpty
            ? ListView(children: const [Padding(padding: EdgeInsets.all(32), child: Center(child: Text('Nothing scheduled in the next two weeks.')))])
            : ListView.separated(itemCount: list.length, separatorBuilder: (_, _) => const Divider(height: 1), itemBuilder: (c, i) {
                final e = list[i] as Map;
                return ListTile(title: Text('${e['title']}'), subtitle: Text([_when(e['startsAt']), if (e['location'] != null) '${e['location']}', if (e['recurrence'] != null) 'repeats ${'${e['recurrence']}'.toLowerCase()}'].join(' · ')));
              }),
      );
}

class NotificationsScreen extends StatelessWidget {
  const NotificationsScreen({super.key});
  @override
  Widget build(BuildContext context) => _Loader<Map>(
        title: 'Notifications',
        load: (api) async => await api.get('/notifications', query: {'size': '30'}) as Map,
        fab: (reload) => FloatingActionButton.extended(
            key: const Key('notifications-read-all'), label: const Text('Mark all read'), icon: const Icon(Icons.done_all),
            onPressed: () async { await context.read<Session>().api!.post('/notifications/read-all', {}); reload(); }),
        builder: (c, data, _) {
          final items = data['items'] as List;
          if (items.isEmpty) return ListView(children: const [Padding(padding: EdgeInsets.all(32), child: Center(child: Text('Nothing new.')))]);
          return ListView.separated(itemCount: items.length, separatorBuilder: (_, _) => const Divider(height: 1), itemBuilder: (c, i) {
            final n = items[i] as Map;
            return ListTile(title: Text('${n['title']}', style: TextStyle(fontWeight: n['readAt'] == null ? FontWeight.bold : FontWeight.normal)), subtitle: Text('${n['body'] ?? ''}\n${_when(n['createdAt'])}'), isThreeLine: n['body'] != null);
          });
        },
      );
}

class ChatListScreen extends StatelessWidget {
  const ChatListScreen({super.key});
  @override
  Widget build(BuildContext context) => _Loader<List>(
        title: 'Chat',
        load: (api) async => await api.get('/conversations') as List,
        builder: (c, list, _) => list.isEmpty
            ? ListView(children: const [Padding(padding: EdgeInsets.all(32), child: Center(child: Text('No conversations yet. Start one from the web app.')))])
            : ListView.separated(itemCount: list.length, separatorBuilder: (_, _) => const Divider(height: 1), itemBuilder: (c, i) {
                final x = list[i] as Map;
                final name = x['name'] ?? (x['kind'] == 'DIRECT' ? x['others'] : '${x['entityType']} chat');
                final unread = int.tryParse('${x['unread']}') ?? 0;
                return ListTile(
                    key: Key('chat-${x['id']}'), title: Text('$name'), subtitle: Text('${x['kind']}'.toLowerCase()),
                    trailing: unread > 0 ? Badge(label: Text('$unread')) : null,
                    onTap: () => Navigator.of(c).push(MaterialPageRoute(builder: (_) => ChatScreen(id: '${x['id']}', title: '$name'))));
              }),
      );
}

class ChatScreen extends StatefulWidget {
  const ChatScreen({super.key, required this.id, required this.title});
  final String id, title;
  @override
  State<ChatScreen> createState() => _ChatScreenState();
}

class _ChatScreenState extends State<ChatScreen> {
  final _text = TextEditingController();
  late Future<Map> _f = _load();
  String? _error;
  Future<Map> _load() async {
    final api = context.read<Session>().api!;
    final r = await api.get('/conversations/${widget.id}/messages', query: {'size': '60'}) as Map;
    await api.post('/conversations/${widget.id}/read', {});
    return r;
  }

  Future<void> _send() async {
    final body = _text.text.trim();
    if (body.isEmpty) return;
    try {
      await context.read<Session>().api!.post('/conversations/${widget.id}/messages', {'body': body});
      _text.clear();
      setState(() { _error = null; _f = _load(); });
    } on OfflineError {
      setState(() => _error = 'You are offline: the message was not sent.');   // chat is never queued, so nothing is sent twice or out of order
    } catch (e) {
      setState(() => _error = '$e');
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: Text(widget.title)),
        body: Column(children: [
          Expanded(child: FutureBuilder<Map>(future: _f, builder: (c, snap) {
            if (snap.connectionState != ConnectionState.done) return const Center(child: CircularProgressIndicator());
            if (snap.hasError) return Center(child: Text(snap.error is OfflineError ? 'Chat needs a connection.' : '${snap.error}', key: const Key('more-error')));
            final items = (snap.data!['items'] as List).reversed.toList();
            return ListView(children: [for (final m in items) ListTile(
                title: Text('${(m as Map)['authorName']}  ${_when(m['createdAt'])}', style: const TextStyle(fontSize: 12)),
                subtitle: Text(m['deletedAt'] != null ? 'message deleted' : '${m['body']}', style: const TextStyle(fontSize: 15)))]);
          })),
          if (_error != null) Padding(padding: const EdgeInsets.all(8), child: Text(_error!, key: const Key('chat-error'), style: const TextStyle(color: Colors.red))),
          SafeArea(child: Padding(padding: const EdgeInsets.all(8), child: Row(children: [
            Expanded(child: TextField(key: const Key('chat-input'), controller: _text, decoration: const InputDecoration(hintText: 'Message'), onSubmitted: (_) => _send())),
            IconButton(key: const Key('chat-send'), icon: const Icon(Icons.send), onPressed: _send),
          ]))),
        ]),
      );
}

/// Field visits. Location is taken only when the person taps check-in / check-out and confirms the coordinates: this build has no background
/// tracking and no GPS plug-in, so it asks for the coordinates (a device build would fill them from the phone after the user's permission).
class VisitsScreen extends StatelessWidget {
  const VisitsScreen({super.key});
  @override
  Widget build(BuildContext context) => _Loader<Map>(
        title: 'Field visits',
        load: (api) async => await api.get('/visits', query: {'size': '40'}) as Map,
        builder: (c, data, reload) {
          final items = data['items'] as List;
          if (items.isEmpty) return ListView(children: const [Padding(padding: EdgeInsets.all(32), child: Center(child: Text('No visits planned.')))]);
          return ListView.separated(itemCount: items.length, separatorBuilder: (_, _) => const Divider(height: 1), itemBuilder: (c, i) {
            final v = items[i] as Map;
            final status = '${v['status']}';
            return ListTile(
              key: Key('visit-${v['id']}'), title: Text('${v['accountName']}'), subtitle: Text('${v['plannedFor']} · ${status.replaceAll('_', ' ').toLowerCase()}${v['purpose'] != null ? ' · ${v['purpose']}' : ''}'),
              trailing: status == 'PLANNED' || status == 'CHECKED_IN'
                  ? TextButton(key: Key('visit-action-${v['id']}'), child: Text(status == 'PLANNED' ? 'Check in' : 'Check out'), onPressed: () => _act(context, v, status, reload))
                  : null);
          });
        },
      );

  Future<void> _act(BuildContext context, Map v, String status, VoidCallback reload) async {
    final lat = TextEditingController(), lng = TextEditingController(), notes = TextEditingController();
    final ok = await showDialog<bool>(context: context, builder: (d) => AlertDialog(
      title: Text(status == 'PLANNED' ? 'Check in' : 'Check out'),
      content: Column(mainAxisSize: MainAxisSize.min, children: [
        TextField(key: const Key('visit-lat'), controller: lat, decoration: const InputDecoration(labelText: 'Latitude'), keyboardType: TextInputType.number),
        TextField(key: const Key('visit-lng'), controller: lng, decoration: const InputDecoration(labelText: 'Longitude'), keyboardType: TextInputType.number),
        if (status == 'CHECKED_IN') TextField(key: const Key('visit-notes'), controller: notes, decoration: const InputDecoration(labelText: 'Visit notes')),
      ]),
      actions: [TextButton(onPressed: () => Navigator.pop(d, false), child: const Text('Cancel')), FilledButton(key: const Key('visit-confirm'), onPressed: () => Navigator.pop(d, true), child: const Text('Confirm'))]));
    if (ok != true || !context.mounted) return;
    try {
      final body = <String, dynamic>{'lat': double.tryParse(lat.text), 'lng': double.tryParse(lng.text), if (notes.text.trim().isNotEmpty) 'notes': notes.text.trim()};
      await context.read<Session>().api!.post('/visits/${v['id']}/${status == 'PLANNED' ? 'check-in' : 'check-out'}', body);
      reload();
    } catch (e) {
      if (context.mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(e is OfflineError ? 'You are offline: nothing was recorded.' : '$e')));
    }
  }
}
