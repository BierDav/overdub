# Proposal: Overdub keeps the signing key safe

Status: proposed, nothing is built.

If the private key of an app is lost, its installed releases never get an update again. Today `overdub keygen` writes two plain files next to each other and tells the owner to move one away. Everything after that is up to the owner. Owners expect that their key survives because the storage of their deployment server is backed up. It does not: the server never gets it ([ADR 0010](../decisions/0010-optional-deployment-server.md)).

## Proposal

**The command line encrypts both private keys on the computer of the owner, with a recovery code that it makes. The server stores only the encrypted file.** It is in the database, so it is in every backup of it. The server cannot open it and never sees the code. The owner keeps one code in a password manager or on paper.

```
overdub keygen --server https://overdub.example.com/shop    # makes, encrypts, stores and checks
overdub key save overdub.key overdub.backup.key --server …  # the same for keys that exist
overdub key check --server …                                # proves that restoring works, writes nothing
overdub key restore --server …                              # writes overdub.key on a new computer
```

`--file overdub.keys` in place of `--server` does the same with a file. Nothing changes in apps, updates or their format, so this can come before or after a store release.

### What opens the file

| | If somebody steals the database | If it is lost |
| --- | --- | --- |
| **Recovery code, made by Overdub (proposed)** | 130 random bits. Nobody can guess that, on any number of computers | as with every secret: the copy is worthless |
| Passphrase | People choose what can be guessed. A slow hash makes that dearer, not impossible, and the thief has years | the same, and it is easier to forget |
| Token, as with [tracks](../decisions/0019-tracks-for-branches.md) | nothing to guess | Tokens are in CI and on computers of agents, and "Revoke all tokens" deletes them. Each would be worth as much as the key, and the emergency would destroy the copy |

The code has 28 characters in groups of four, without letters that look alike. The last two find typing errors.

**The file has a standard format:** public keys in plain text, then one encrypted PEM block (PKCS #8, PBES2, AES-256) for each private key. `openssl pkcs8` opens it with the code, so restoring does not need Overdub. We tried it: Java 21 writes it, OpenSSL 3.5 reads it. This format does not notice changes by itself. So the command line takes a key only if it fits the public key in the build file or the kept release, never only because the file says so.

### Is the backup key in there, too?

**Yes, as the default.** [ADR 0023](../decisions/0023-trusted-keys-in-order.md) has a second key for the day when the first one is stolen. What matters is that the thief of the first does not have the second.

| The first key is taken from | Is the second safe in the same file? |
| --- | --- |
| CI, a repository, a log | yes: the code was never there |
| a stolen computer or its backup | yes, unless the code is on it in plain text |
| the server or its backups | yes: neither key can be opened |
| malware on the computer while the password manager is open | **no.** A key on paper or on a stick in a drawer would be |

The last row is a real loss. But today both files begin in the same folder, and nobody checks whether one is ever moved. With this proposal, `keygen` never writes the backup key to the disk in plain text. `key restore` gives it out only with `--backup-key`, because using it cannot be undone. Whoever wants the last row covered uses `--without-backup-key` and keeps that key apart. Two codes in the same password manager would only look safer.

### Keys that exist

`overdub key save` reads files or standard input. From the Keychain of a Mac:

```sh
security find-generic-password -s "<name>" -w | overdub key save - --server …
```

`security` prints a text of several lines as hexadecimal digits, so the command has to accept these as well (tried on a Mac). A key that was made in the Secure Enclave cannot leave it, and cannot be saved. With only one key, the file holds one, and the command says that the next store release should get a second.

### Owners without the server

They use `--file` and put the file where their backups are, for example in a private repository. With a server that is a good second place as well, because the server and its backup can fail together. Not in a public repository: there, a code that leaks later would be enough.

### What the owner sees

| | |
| --- | --- |
| **No copy** | The app in the console has a red line: "Nobody can restore the key of this app." `overdub release` and `overdub publish` say it each time. They do not stop: a repair must not wait for this |
| **Old:** the app trusts a key that is not in the file | "The copy lacks the second key", in the same places |
| **Does not fit** | `key check` fails and names the key. `keygen` and `key save` store nothing that they could not read back |
| **Not checked for 180 days** | a yellow line in the console, and one [message](../../server/README.md#messages) |

The console can only say what the server knows. A server that lies can hide that the file is gone. Only `key check` is proof.

### So that it works on the day

1. **At the start.** `keygen` shows the code, clears it and asks for it again. It then fetches the file from the server, opens it with what was typed, signs something and checks that with the public key. Only then it prints `publicKeys`. So no app is built with a key that cannot be restored.
2. **Twice a year.** `key check` does the same with the code from the password manager.
3. **In our tests.** One goes the whole way: `keygen`, a new computer with an empty disk, a server from a backup of the database, `key restore`, `publish`, and the app takes the update. Another opens a file that we made with the first version, for ever. A third opens it with OpenSSL.

The docs say how to try the backup of the server itself. Overdub cannot see whether there is one.

## Rules that follow

- **The code is never typed into the console.** A web page comes from the server, so a server that was taken over could read it. The console only offers the encrypted file for download.
- **The code never gets into the log of an agent or of CI.** It is shown and read only on a real terminal. Without one, the command stops, unless `--code-file` names a file for it, which only the owner can read.
- **The server never replaces a copy, it adds one.** A token of the app can add and fetch, up to 20 copies. The identity of a GitHub job can do neither. Deleting needs a sign-in to the console. So a stolen token cannot destroy the copy. The console shows when one was added or fetched, and with which token.
- **An app can be connected without a key.** Today the console wants the public key first, and `keygen` would want the server first. So `keygen` enters it if there is none yet.

## What this does not solve

- Without the code, the copy is worthless. Whoever still has `overdub.key` can save it again with a new code. The backup key is then gone, and the next store release needs a new one.
- Whoever has the code and any copy of the file has both keys. A new code (`key save --new-code`) does not help against old backups of the server. Only a store release does.
- The password manager must not have its only copy on the same server.

## The alternative: a server that signs by itself

| | Encrypted copy | The server has the key |
| --- | --- | --- |
| Somebody copies the database or a backup | gets nothing | can update every app. If only tokens open the key, as with tracks: gets nothing |
| Somebody takes over the running server | can hold updates back | brings code to everybody at once. With tokens: as soon as somebody publishes |
| CI | needs the private key as a secret | needs only a token, or in GitHub Actions nothing |
| A computer is lost | `key restore` and the code | nothing to do |
| "Take back" and `withdraw` | need the key on a computer | a button |
| What we build | four commands, a table, some lines in the console | signing on the server, new rights for tokens, a log of what was signed, and ADR 0010 is replaced |
| Going back | delete the copies | a new key with a store release, because old backups have the key |

It is more comfortable, and it would get the private key out of CI, where it is most likely to be stolen. But today a server that was taken over can hold updates back and nothing more. After this it could run code in every installed app. The backup key would still have to stay away from it, so the encrypted copy is needed in any case.

**Recommendation: build the encrypted copy, with both keys in it. Do not let the server sign.** This can be decided again later at no cost. The other way round it cannot.
