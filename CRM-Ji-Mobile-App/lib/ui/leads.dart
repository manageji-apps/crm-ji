import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';

import '../data/models.dart';
import '../data/session.dart';
import 'home.dart';

/// Leads are cached read-only: they can be looked up offline, edits are made on the web app.
class LeadsScreen extends StatefulWidget {
  const LeadsScreen({super.key});
  @override
  State<LeadsScreen> createState() => _LeadsScreenState();
}

class _LeadsScreenState extends State<LeadsScreen> {
  String _q = '';
  @override
  Widget build(BuildContext context) {
    final e = context.watch<Session>().engine!;
    final q = _q.trim().toLowerCase();
    final list = e.leads.where((l) => q.isEmpty || l.name.toLowerCase().contains(q) || (l.company ?? '').toLowerCase().contains(q)).toList();
    return Column(children: [
      Padding(
        padding: const EdgeInsets.all(12),
        child: TextField(key: const Key('lead-search'), decoration: const InputDecoration(prefixIcon: Icon(Icons.search), hintText: 'Search leads', border: OutlineInputBorder()), onChanged: (v) => setState(() => _q = v)),
      ),
      Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16),
        child: Align(alignment: Alignment.centerLeft, child: Text('Saved on this phone · refreshed ${ago(e.lastSync)} · read only', style: Theme.of(context).textTheme.bodySmall)),
      ),
      Expanded(
        child: RefreshIndicator(
          onRefresh: e.sync,
          child: list.isEmpty
              ? ListView(children: const [Padding(padding: EdgeInsets.all(32), child: Center(child: Text('No leads saved. Connect and pull down to refresh.', key: Key('no-leads'))))])
              : ListView.separated(
                  itemCount: list.length, separatorBuilder: (_, _) => const Divider(height: 1),
                  itemBuilder: (c, i) {
                    final l = list[i];
                    return ListTile(
                      key: Key('lead-${l.id}'), title: Text(l.name), subtitle: Text([if (l.company != null) l.company!, l.status.toLowerCase(), 'score ${l.score}'].join(' · ')),
                      trailing: l.rating == null ? null : Chip(label: Text(l.rating!)), onTap: () => Navigator.of(c).push(MaterialPageRoute(builder: (_) => LeadDetail(lead: l))));
                  }),
        ),
      ),
    ]);
  }
}

class LeadDetail extends StatelessWidget {
  const LeadDetail({super.key, required this.lead});
  final Lead lead;
  @override
  Widget build(BuildContext context) {
    Widget row(String label, String? v) => v == null || v.isEmpty ? const SizedBox.shrink() : ListTile(dense: true, title: Text(label, style: Theme.of(context).textTheme.bodySmall), subtitle: SelectableText(v, style: Theme.of(context).textTheme.bodyLarge));
    return Scaffold(
      appBar: AppBar(title: Text(lead.name)),
      body: ListView(children: [
        row('Company', lead.company), row('Job title', lead.jobTitle), row('Status', lead.status), row('Rating', lead.rating), row('Score', '${lead.score} of 100'),
        row('E-mail', lead.email), row('Phone', lead.phone), row('Requirements', lead.requirements), row('Owner', lead.ownerName),
        const Padding(padding: EdgeInsets.all(16), child: Text('Leads are saved for offline reading. Make changes in the web app.')),
      ]),
    );
  }
}
