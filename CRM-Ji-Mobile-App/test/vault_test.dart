import 'package:crm_ji_mobile/data/storage.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('saved data is encrypted, round-trips, and the key is kept apart from it', () async {
    final kv = MemoryKv(), blob = MemoryBlob();
    final v = Vault(kv, blob);
    await v.save({'tasks': [{'subject': 'Secret renewal terms for Acme'}]});
    expect(blob.text, isNot(contains('Secret')));
    expect(blob.text, isNot(contains('Acme')));
    expect(kv.data.keys, contains('vault.key'));
    expect(kv.data['vault.key'], isNot(equals(blob.text)));
    final r = await Vault(kv, blob).load();
    expect(r.unreadable, isFalse);
    expect(r.data!['tasks'][0]['subject'], 'Secret renewal terms for Acme');
  });

  test('two saves of the same data produce different ciphertext (fresh nonce)', () async {
    final kv = MemoryKv(), blob = MemoryBlob();
    final v = Vault(kv, blob);
    await v.save({'a': 1});
    final first = blob.text;
    await v.save({'a': 1});
    expect(blob.text, isNot(first));
  });

  test('a tampered file fails authentication and is reported, not trusted', () async {
    final kv = MemoryKv(), blob = MemoryBlob();
    final v = Vault(kv, blob);
    await v.save({'a': 'value'});
    final bytes = blob.text!.split('');
    bytes[bytes.length ~/ 2] = bytes[bytes.length ~/ 2] == 'A' ? 'B' : 'A';
    blob.text = bytes.join();
    final r = await v.load();
    expect(r.unreadable, isTrue);
    expect(r.data, isNull);
  });

  test('without the key the data cannot be read', () async {
    final kv = MemoryKv(), blob = MemoryBlob();
    await Vault(kv, blob).save({'a': 'value'});
    kv.data.remove('vault.key');
    final r = await Vault(kv, blob).load();
    expect(r.unreadable, isTrue);
  });

  test('an empty vault is simply empty; wipe destroys data and key', () async {
    final kv = MemoryKv(), blob = MemoryBlob();
    final v = Vault(kv, blob);
    final empty = await v.load();
    expect(empty.data, isNull);
    expect(empty.unreadable, isFalse);
    await v.save({'a': 1});
    await v.wipe();
    expect(blob.text, isNull);
    expect(kv.data.containsKey('vault.key'), isFalse);
  });
}
