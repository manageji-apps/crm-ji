import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';

import '../data/session.dart';
import '../data/sync_engine.dart';
import 'account.dart';
import 'conflicts.dart';
import 'leads.dart';
import 'more.dart';
import 'tasks.dart';
import 'tickets.dart';

String ago(DateTime? t, [DateTime? now]) {
  if (t == null) return 'never';
  final d = (now ?? DateTime.now()).difference(t);
  if (d.inMinutes < 1) return 'just now';
  if (d.inMinutes < 60) return '${d.inMinutes} min ago';
  if (d.inHours < 24) return '${d.inHours} h ago';
  return '${d.inDays} d ago';
}

class HomeShell extends StatefulWidget {
  const HomeShell({super.key});
  @override
  State<HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<HomeShell> with WidgetsBindingObserver {
  int _tab = 0;
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) context.read<Session>().engine?.sync();   // coming back to the app: send and refresh
  }

  @override
  Widget build(BuildContext context) {
    final s = context.watch<Session>();
    final e = s.engine!;
    final pages = <_Page>[
      if (s.can('activity.read')) _Page('Tasks', Icons.checklist, const TasksScreen()),
      if (s.can('lead.read')) _Page('Leads', Icons.filter_alt_outlined, const LeadsScreen()),
      if (s.can('ticket.read')) _Page('Tickets', Icons.support_agent, const TicketsScreen()),
      if (s.can('calendar.read') || s.can('visit.read') || s.can('chat.use')) _Page('More', Icons.apps, const MoreScreen()),
      _Page('Account', Icons.person_outline, const AccountScreen()),
    ];
    final index = _tab.clamp(0, pages.length - 1);
    return Scaffold(
      appBar: AppBar(title: Text(pages[index].label), actions: [
        if (e.syncing) const Padding(padding: EdgeInsets.all(16), child: SizedBox(height: 18, width: 18, child: CircularProgressIndicator(strokeWidth: 2)))
        else IconButton(key: const Key('sync-now'), tooltip: 'Sync now', icon: const Icon(Icons.sync), onPressed: e.sync),
      ]),
      body: Column(children: [
        SyncBanner(engine: e),
        Expanded(child: pages[index].body),
      ]),
      bottomNavigationBar: NavigationBar(
        selectedIndex: index,
        onDestinationSelected: (i) => setState(() => _tab = i),
        destinations: [
          for (final p in pages)
            NavigationDestination(
              icon: Badge(isLabelVisible: p.label == 'Tasks' && (e.conflicts.isNotEmpty || e.waiting > 0), label: Text('${e.conflicts.length + e.waiting}'), child: Icon(p.icon)),
              label: p.label),
        ],
      ),
    );
  }
}

class _Page {
  _Page(this.label, this.icon, this.body);
  final String label;
  final IconData icon;
  final Widget body;
}

/// Always tells the truth about the state of the data on this phone.
class SyncBanner extends StatelessWidget {
  const SyncBanner({super.key, required this.engine});
  final SyncEngine engine;

  @override
  Widget build(BuildContext context) {
    final e = engine;
    final cs = Theme.of(context).colorScheme;
    Widget row(Color bg, Color fg, IconData icon, String text, {Widget? action, Key? key}) => Material(
          key: key, color: bg,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
            child: Row(children: [Icon(icon, size: 18, color: fg), const SizedBox(width: 8), Expanded(child: Text(text, style: TextStyle(color: fg))), ?action]),
          ));
    final items = <Widget>[];
    if (e.vaultProblem) items.add(row(cs.errorContainer, cs.onErrorContainer, Icons.lock_outline, 'The saved data on this phone could not be read, so it was erased. Unsent changes may be lost.', key: const Key('vault-problem')));
    if (e.needsLogin) items.add(row(cs.errorContainer, cs.onErrorContainer, Icons.login, 'Your session has expired. Sign out and sign in again; your changes are kept until then.', key: const Key('needs-login')));
    if (e.conflicts.isNotEmpty) {
      items.add(row(cs.tertiaryContainer, cs.onTertiaryContainer, Icons.warning_amber, '${e.conflicts.length} change(s) need your decision',
          key: const Key('conflict-banner'), action: TextButton(onPressed: () => Navigator.of(context).push(MaterialPageRoute(builder: (_) => const ConflictsScreen())), child: const Text('Review'))));
    }
    if (e.rejected.isNotEmpty) {
      items.add(row(cs.errorContainer, cs.onErrorContainer, Icons.block, '${e.rejected.length} change(s) were refused by the server',
          key: const Key('rejected-banner'), action: TextButton(onPressed: () => Navigator.of(context).push(MaterialPageRoute(builder: (_) => const ConflictsScreen())), child: const Text('Review'))));
    }
    if (e.expiredNotice) items.add(row(cs.surfaceContainerHighest, cs.onSurface, Icons.history, 'Saved data was removed because it had not been refreshed for ${e.retentionDays} days. Connect to load it again.', key: const Key('expired-banner')));
    if (e.offline) {
      items.add(row(cs.surfaceContainerHighest, cs.onSurface, Icons.cloud_off, 'Offline${e.waiting > 0 ? ' · ${e.waiting} change(s) waiting to be sent' : ''} · last synced ${ago(e.lastSync)}', key: const Key('offline-banner')));
    } else if (e.waiting > 0) {
      items.add(row(cs.surfaceContainerHighest, cs.onSurface, Icons.cloud_upload_outlined, '${e.waiting} change(s) waiting to be sent', key: const Key('waiting-banner')));
    } else if (e.lastError != null && !e.offline && !e.needsLogin) {
      items.add(row(cs.errorContainer, cs.onErrorContainer, Icons.error_outline, e.lastError!, key: const Key('error-banner')));
    }
    return Column(mainAxisSize: MainAxisSize.min, children: items);
  }
}
