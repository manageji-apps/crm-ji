import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';

import '../data/api_client.dart';
import '../data/session.dart';

class LoginScreen extends StatefulWidget {
  const LoginScreen({super.key});
  @override
  State<LoginScreen> createState() => _LoginScreenState();
}

class _LoginScreenState extends State<LoginScreen> {
  final _form = GlobalKey<FormState>();
  late final _server = TextEditingController(text: context.read<Session>().baseUrl.isEmpty ? Session.defaultServer() : context.read<Session>().baseUrl);
  final _email = TextEditingController(), _password = TextEditingController();
  bool _busy = false, _showPassword = false;
  String? _error, _challenge;
  final _code = TextEditingController();

  Future<void> _submit() async {
    if (!_form.currentState!.validate()) return;
    setState(() { _busy = true; _error = null; });
    try {
      final s = context.read<Session>();
      if (_challenge != null) {
        await s.completeMfa(_server.text, _challenge!, _code.text);
      } else {
        await s.signIn(_server.text, _email.text, _password.text);
      }
    } on MfaRequired catch (m) {
      setState(() { _challenge = m.challenge; _code.clear(); });
    } on ApiError catch (e) {
      setState(() {
        if (e.code == 'INVALID_CHALLENGE') _challenge = null;
        _error = _challenge != null ? 'That code is not right.' : (e.status == 401 ? 'E-mail or password is not correct.' : e.message);
      });
    } on OfflineError {
      setState(() => _error = 'Cannot reach the server. Check the address and your connection.');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: SafeArea(
        child: Center(
          child: SingleChildScrollView(
            padding: const EdgeInsets.all(24),
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 420),
              child: Form(
                key: _form,
                child: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                  Text('CRM Ji', textAlign: TextAlign.center, style: Theme.of(context).textTheme.headlineLarge),
                  const SizedBox(height: 4),
                  Text('Sign in to your organisation', textAlign: TextAlign.center, style: Theme.of(context).textTheme.bodyMedium),
                  const SizedBox(height: 24),
                  if (_challenge != null) ...[
                    const Text('Two-step verification: enter the 6-digit code from your authenticator app, or a recovery code.'),
                    const SizedBox(height: 12),
                    TextFormField(key: const Key('mfa-code'), controller: _code, autofocus: true, decoration: const InputDecoration(labelText: 'Code', border: OutlineInputBorder()),
                      validator: (v) => (v == null || v.trim().isEmpty) ? 'Enter the code' : null, onFieldSubmitted: (_) => _submit()),
                  ] else ...[
                  TextFormField(
                    key: const Key('server'), controller: _server, keyboardType: TextInputType.url,
                    decoration: const InputDecoration(labelText: 'Server address', border: OutlineInputBorder()),
                    validator: (v) => (v == null || !RegExp(r'^https?://').hasMatch(v.trim())) ? 'Start with http:// or https://' : null,
                  ),
                  const SizedBox(height: 12),
                  TextFormField(
                    key: const Key('email'), controller: _email, keyboardType: TextInputType.emailAddress, autofillHints: const [AutofillHints.username],
                    decoration: const InputDecoration(labelText: 'E-mail', border: OutlineInputBorder()),
                    validator: (v) => (v == null || !v.contains('@')) ? 'Enter your e-mail address' : null,
                  ),
                  const SizedBox(height: 12),
                  TextFormField(
                    key: const Key('password'), controller: _password, obscureText: !_showPassword, autofillHints: const [AutofillHints.password],
                    decoration: InputDecoration(
                      labelText: 'Password', border: const OutlineInputBorder(),
                      suffixIcon: IconButton(icon: Icon(_showPassword ? Icons.visibility_off : Icons.visibility), onPressed: () => setState(() => _showPassword = !_showPassword)),
                    ),
                    validator: (v) => (v == null || v.isEmpty) ? 'Enter your password' : null,
                    onFieldSubmitted: (_) => _submit(),
                  ),
                  ],
                  if (_error != null) Padding(padding: const EdgeInsets.only(top: 12), child: Text(_error!, key: const Key('login-error'), style: TextStyle(color: Theme.of(context).colorScheme.error))),
                  const SizedBox(height: 20),
                  FilledButton(key: const Key('sign-in'), onPressed: _busy ? null : _submit, child: _busy ? const SizedBox(height: 20, width: 20, child: CircularProgressIndicator(strokeWidth: 2)) : const Text('Sign in')),
                ]),
              ),
            ),
          ),
        ),
      ),
    );
  }
}
