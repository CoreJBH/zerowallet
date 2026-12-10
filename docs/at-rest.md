# The node store at rest

The question this page answers: what is on the phone in plain text, what protects it, and
what this app can and cannot do about it in 1.3.1.

## What is on disk

| Path | Written by | Protected by |
| --- | --- | --- |
| `SharedPreferences/purewallet_seed` | `SecureStore` | AES-256-GCM with a key generated inside the Android Keystore, bound to the device lock where the phone allows it |
| `SharedPreferences/purewallet_settings` | `Prefs` | every value sealed with `SecretStore` (Keystore key); a value without the `v1:` marker is refused |
| `SharedPreferences/purewallet_payment_notes` | `PaymentNotes` | the same seal; a note that cannot be sealed is not saved at all |
| `files/ldk-node/<network>.zwsealed` | `NodeStoreVault` | the whole node store as one AES-256-GCM container under a Keystore key that is not bound to the device lock - present whenever no node is running |
| `files/ldk-node/<network>/` | ldk-node | plain files, and only while a node is running. See below. |
| `cache/backups/*.zwbackup` | `BackupLayer` | AES-256-GCM with a key from the recovery phrase (PBKDF2, 210,000 rounds), deleted ten minutes after a share |
| `files/logs/ldk-node.log` | debug builds only | nothing, and it does not exist in a release build |

## The node store

`ldk-node` keeps its channel manager, channel monitors, on-chain wallet and its own keys seed
in a SQLite database plus a directory of monitors under `files/ldk-node/<network>/`. ldk-node
0.7.0 has no encrypted-store option: the files are what the library writes, and the Rust
`ldk` crate expects a `KVStore` it can read at start. Every Lightning wallet on Android that
embeds LDK has the same directory in the same shape.

What this app can do about that, and does:

- **While the node runs** the directory is plain files. Nothing else can be true - the
  library needs a filesystem path and reads it as it works.
- **Whenever the node is stopped** (the user pressed `Stop node`, a backup or a restore
  stopped it, a network switch moved away from it, the start failed, or the app is on a chain
  that is not running) the directory is packed, sealed into
  `files/ldk-node/<network>.zwsealed` under an AES-256-GCM key generated inside the Android
  Keystore, overwritten with zeros and deleted. The next start opens the container back into
  the chain's directory before the node is built.

The ordering is what makes it safe to lose power at any point:

1. **Seal.** The container is written through the cipher straight to
   `<network>.zwsealed.new` (no plaintext archive ever touches the disk), synced, and only
   then renamed over `<network>.zwsealed`. The plaintext is deleted after that rename.
2. **Open.** The container is decrypted into `<network>.unseal/`, the staging directory is
   renamed into place, and only then is the container deleted.
3. **Both present.** A seal that died while deleting files, or an open that died before
   deleting the container, leaves both. The container wins: it is the copy that was complete
   when it was written, and the directory is a remnant of it.
4. **Neither readable.** A container that fails its authentication tag, is truncated, or
   cannot be opened with this phone's key deletes nothing and creates no store. The start
   fails with a sentence instead of building an empty node over the file - which is what
   keeps a lost Keystore key from looking like a wiped wallet.

## What the store key does and does not protect

The key is generated inside the Keystore, cannot be exported, and is deliberately **not**
bound to the device lock. A node that asked for a fingerprint on every resume, restart or
automatic save would be a node nobody leaves running, and the wallet's promise is that it
reconnects by itself. So:

- **Not** another ordinary app: the files are the app's own sandbox in either state, and the
  manifest sets `allowBackup="false"`, `fullBackupContent="false"` and keeps the store out of
  device-to-device transfer (`data_extraction_rules.xml`).
- **Not** a copy of this app's data taken by `adb pull` on an unrooted phone, a backup tool
  that picked the directory up, or a forensic image handed to something that is not this
  phone's Keystore: what it holds is ciphertext.
- **Yes** by code running inside this app's own uid on a rooted phone, or by an exploit that
  reaches app-private storage: that code can ask the Keystore the same question the app asks.
  This is the boundary every non-custodial Android wallet without secure hardware shares.

## Options this app considered

1. **Stop the node while the app is idle (background).** The node is what holds the channel
   keys decrypted; with it stopped, nothing is running that can sign - and the store is then
   sealed by the rule above. *Not implemented* as an automatic idle stop: a Lightning node
   that is not running cannot receive, and a channel whose counterparty closes while this
   side is offline needs the node up to react. It stays an explicit choice.
2. **Encrypt the store at rest.** *Implemented in 1.3.1*, as described above: sealed while
   stopped, plain while running. Encrypting it while the node runs is not possible through
   the library's storage interface; it would need an in-memory filesystem this app does not
   have, and the key would still have to open without the user.
3. **Run the node in a separate process with its own storage.** Does not change what a
   forensic image contains, only who can read it while the app runs.
4. **Ask the user to keep channel amounts small.** The honest mitigation available today, and
   the one the app says out loud in the README: the exposure is the channel balance.

## What is done in 1.3.1

- The store is sealed whenever no node is running, and opened back before the node starts.
- The seed is sealed with a Keystore key that is bound to the device lock where the phone
  allows it, and a wallet whose key is unbound says so on the home screen and in Settings.
- Showing the phrase always opens the Keystore copy; no process-wide copy of the words exists.
- Exported channel backups exist only as ciphertext, their keys derived from the phrase, and
  the plaintext archive the export passes through is overwritten and deleted before the export
  returns. Automatic backups write the same format into a folder the user chose, keep the
  newest three, and only run while the app is open.
- The node's own log file is never written in a release build.
- A wipe deletes the store, its container, the store key, the logs, the backup cache and the
  Keystore keys together.

## What a user should take from this

Anyone who can run code inside this app on a rooted or unlocked phone can take the channel
balance. That is not a bug in this wallet; it is the boundary of what an on-device Lightning
node can promise without hardware it does not control. Keeping channel balances small,
keeping the phone's own encryption and screen lock on, and keeping the channel backup file
somewhere else are the things that do help.
