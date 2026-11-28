import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';

import 'data/session.dart';
import 'data/storage.dart';
import 'ui/home.dart';
import 'ui/login.dart';

void main() {
  final kv = PlatformSecureKv();
  runApp(CrmApp(session: Session(kv: kv, blob: DefaultBlob(kv))..restore()));
}

class CrmApp extends StatelessWidget {
  const CrmApp({super.key, required this.session});
  final Session session;

  @override
  Widget build(BuildContext context) {
    return ChangeNotifierProvider<Session>.value(
      value: session,
      child: MaterialApp(
        title: 'CRM Ji',
        debugShowCheckedModeBanner: false,
        theme: ThemeData(colorScheme: ColorScheme.fromSeed(seedColor: const Color(0xFF1668DC)), useMaterial3: true),
        home: const _Gate(),
      ),
    );
  }
}

class _Gate extends StatelessWidget {
  const _Gate();
  @override
  Widget build(BuildContext context) {
    final s = context.watch<Session>();
    if (s.restoring) return const Scaffold(body: Center(child: CircularProgressIndicator()));
    return s.signedIn ? const HomeShell() : const LoginScreen();
  }
}
