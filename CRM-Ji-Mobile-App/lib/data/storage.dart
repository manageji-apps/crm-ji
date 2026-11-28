import 'dart:convert';
import 'dart:io' show File, Directory;
import 'dart:math';
import 'dart:typed_data';

import 'package:cryptography/cryptography.dart';
import 'package:flutter/foundation.dart' show kIsWeb;
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:path_provider/path_provider.dart';

/// Small key/value store for secrets (tokens, the vault key). On a phone this is the Android Keystore / iOS Keychain.
abstract class SecureKv {
  Future<String?> read(String key);
  Future<void> write(String key, String value);
  Future<void> delete(String key);
}

class PlatformSecureKv implements SecureKv {
  static const _s = FlutterSecureStorage();
  @override
  Future<String?> read(String key) => _s.read(key: key);
  @override
  Future<void> write(String key, String value) => _s.write(key: key, value: value);
  @override
  Future<void> delete(String key) => _s.delete(key: key);
}

class MemoryKv implements SecureKv {
  final Map<String, String> data = {};
  @override
  Future<String?> read(String key) async => data[key];
  @override
  Future<void> write(String key, String value) async => data[key] = value;
  @override
  Future<void> delete(String key) async => data.remove(key);
}

/// Where the encrypted blob lives.
abstract class BlobStore {
  Future<String?> read();
  Future<void> write(String text);
  Future<void> delete();
}

class MemoryBlob implements BlobStore {
  String? text;
  @override
  Future<String?> read() async => text;
  @override
  Future<void> write(String t) async => text = t;
  @override
  Future<void> delete() async => text = null;
}

/// Ciphertext in an application-private file (phones, desktop); on the web it goes to the secure key/value store.
class DefaultBlob implements BlobStore {
  DefaultBlob(this.kv, {this.name = 'crm_vault.bin'});
  final SecureKv kv;
  final String name;
  Future<File> _file() async {
    final dir = await getApplicationSupportDirectory();
    await Directory(dir.path).create(recursive: true);
    return File('${dir.path}/$name');
  }

  @override
  Future<String?> read() async {
    if (kIsWeb) return kv.read('vault.blob');
    final f = await _file();
    return await f.exists() ? f.readAsString() : null;
  }

  @override
  Future<void> write(String text) async {
    if (kIsWeb) return kv.write('vault.blob', text);
    await (await _file()).writeAsString(text, flush: true);
  }

  @override
  Future<void> delete() async {
    if (kIsWeb) return kv.delete('vault.blob');
    final f = await _file();
    if (await f.exists()) await f.delete();
  }
}

class VaultLoad {
  VaultLoad(this.data, {this.unreadable = false});
  final Map<String, dynamic>? data;

  /// The file exists but could not be decrypted (damaged, tampered with, or the key is gone).
  final bool unreadable;
}

/// Everything cached for offline use (records, the queue of unsent changes) is kept encrypted (AES-256-GCM). The key lives in secure storage,
/// never next to the data. A damaged or tampered file fails authentication and is reported, never silently trusted.
class Vault {
  Vault(this.kv, this.blob);
  final SecureKv kv;
  final BlobStore blob;
  final _aes = AesGcm.with256bits();

  Future<SecretKey> _key({required bool create}) async {
    var k = await kv.read('vault.key');
    if (k == null) {
      if (!create) throw StateError('no key');
      final rnd = Random.secure();
      k = base64.encode(Uint8List.fromList(List.generate(32, (_) => rnd.nextInt(256))));
      await kv.write('vault.key', k);
    }
    return SecretKey(base64.decode(k));
  }

  Future<void> save(Map<String, dynamic> data) async {
    final box = await _aes.encrypt(utf8.encode(jsonEncode(data)), secretKey: await _key(create: true));
    await blob.write(base64.encode(box.concatenation()));
  }

  Future<VaultLoad> load() async {
    final text = await blob.read();
    if (text == null) return VaultLoad(null);
    try {
      final box = SecretBox.fromConcatenation(base64.decode(text), nonceLength: 12, macLength: 16);
      final clear = await _aes.decrypt(box, secretKey: await _key(create: false));
      return VaultLoad(jsonDecode(utf8.decode(clear)) as Map<String, dynamic>);
    } catch (_) {
      return VaultLoad(null, unreadable: true);
    }
  }

  /// Device logout: the data and the key are destroyed.
  Future<void> wipe() async {
    await blob.delete();
    await kv.delete('vault.key');
  }
}
