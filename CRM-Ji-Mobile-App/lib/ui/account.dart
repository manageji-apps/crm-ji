import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';

import '../data/session.dart';
import 'home.dart';

class AccountScreen extends StatelessWidget {
  const AccountScreen({super.key});
  @override
  Widget build(BuildContext context) {
    final s = context.watch<Session>();
    final e = s.engine!;
    return ListView(children: [
      ListTile(leading: const Icon(Icons.person), title: Text(s.userName, key: const Key('account-name')), subtitle: Text(s.baseUrl)),
      const Divider(),
      ListTile(leading: const Icon(Icons.sync), title: const Text('Last synced'), subtitle: Text(ago(e.lastSync), key: const Key('last-synced'))),
      ListTile(leading: const Icon(Icons.cloud_upload_outlined), title: const Text('Changes waiting to be sent'), subtitle: Text('${e.waiting}', key: const Key('waiting-count'))),
      ListTile(leading: const Icon(Icons.history), title: const Text('Saved data expires'), subtitle: Text('after ${e.retentionDays} days without a refresh')),
      const ListTile(leading: Icon(Icons.lock_outline), title: Text('Saved data is encrypted'), subtitle: Text('Tasks and leads on this phone are encrypted; the key is kept in the phone\'s secure storage.')),
      const Divider(),
      ListTile(
        key: const Key('sign-out'), leading: const Icon(Icons.logout), title: const Text('Sign out and erase data'),
        subtitle: Text(e.waiting > 0 ? 'Warning: ${e.waiting} unsent change(s) will be lost.' : 'Removes everything saved on this device.'),
        onTap: () async {
          final ok = await showDialog<bool>(
            context: context,
            builder: (c) => AlertDialog(
              title: const Text('Sign out?'),
              content: Text(e.waiting > 0 ? '${e.waiting} change(s) have not been sent yet and will be lost. Connect and sync first if you can.' : 'All data saved on this phone will be erased.'),
              actions: [TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('Cancel')), FilledButton(key: const Key('confirm-sign-out'), onPressed: () => Navigator.pop(c, true), child: const Text('Sign out'))],
            ),
          );
          if (ok == true) await s.signOut();
        },
      ),
    ]);
  }
}
