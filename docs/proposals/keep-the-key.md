# Proposal: Overdub keeps the signing key safe

Status: decided in [ADR 0026](../decisions/0026-keep-the-key.md), way A with two codes. Built. The [README](../../README.md#the-two-keys) says how to use it.

If the private key of an app is lost, its installed releases never get an update again. Today `overdub keygen` writes two plain files next to each other and tells the owner to move one away. Everything after that is up to the owner. Owners expect that their key survives because their deployment server is backed up. It does not: the server never gets it ([ADR 0010](../decisions/0010-optional-deployment-server.md)).

## Recommendation

**The command line encrypts both private keys on the computer of the owner. The server stores only the encrypted file,** so it is in every backup of its database. It cannot open the file and never sees what does.

**A backup of the server alone is not enough.** The owner has to keep two recovery codes, one for each key. Only a server that can open the key by itself could avoid that, and we advise against it.

| | **A. Encrypted copy (proposed)** | B. The keys themselves in a password manager | C. The server has the key | D. As C, but only a token opens it, like [tracks](../decisions/0019-tracks-for-branches.md) |
| --- | --- | --- | --- | --- |
| **What you keep yourself** | two codes | two keys | the backup key | the backup key and a token |
| The computer is lost | file and code | password manager | nothing to do | make a new token with the one that you kept |
| The database or a backup is stolen | the thief has nothing | nothing | **the thief has the key.** With a token or the server: code in every app | nothing |
| The running server is taken over | as today: it can hold updates back and take them back, but bring no code of its own to Main. It can also destroy the copies | as today | **code in every app, at once** | **the same, as soon as somebody publishes** |
| A token for Main is stolen | as today, and the thief gets the encrypted file | as today | **code in every app** | **code in every app** |
| The password manager is stolen | nothing without the file. With the sign-in to the console or to the place of `overdub.keys` in it: every key whose code is there | every key in it | the backup key, if it is there. With the sign-in in it: **code in every app** | the same, if a token is in it |
| All tokens are revoked | nothing happens | nothing happens | nothing happens | the key is lost, so A or B is needed as well |
| GitHub Actions | needs the private key as a secret | the same | needs no secret | needs a token as a secret |
| What we build | commands, a table, a part of the console | `key check`, some text | signing on the server, rights, a log. Replaces ADR 0010 | as C, and what opens the key |
| Changing our mind | possible at any time | possible at any time | needs new keys and a store release: old backups have the key | the same, if a token was ever stolen |

- **Why not C or D:** they take the key out of CI, where it is most easily stolen. That is a real advantage. But then one stolen token or one hole in the server is enough to run code in every installed app. The backup key would still have to stay away from the server, so it would need A or B in any case.
- **Why not only B:** it is the least to build, it is no more effort for the owner, and **everybody can do it today**. What A adds is that one leak is not enough. With B, a leaked password manager gives away everything, Overdub cannot tell anybody that a key was never saved, and the server that is backed up anyway does nothing for it. If A is too much, B with a `key check` is the second best.

Nothing changes in apps, updates or their format. So this can come before or after a store release, and it does not hold up any.

## How it works

```
overdub keygen [--server https://overdub.example.com/shop]  # makes both keys and the encrypted file
overdub key save overdub.key overdub.backup.key [--server …]  # the same for keys that exist
overdub key check [--server …]                              # proves that restoring works
overdub key restore [--server …]                            # writes overdub.key on a new computer
overdub key next overdub.backup.key [--server …]            # after an emergency: makes the next backup key
```

All of them work with the file `overdub.keys`, and with `--server` also with the server. So **owners without a server** have the same: they put `overdub.keys` where their backups are, for example into a private repository. That is a good second place with a server, too. Not into a public repository: there, a code that leaks later is enough.

`keygen` writes `overdub.key` as today, but **never the backup key in plain text**, also without options.

### What opens the file: two codes, made by Overdub

Each key has a code of its own, with 130 random bits: 28 characters in groups of four, without letters that look alike. The last two find typing errors.

| | If somebody steals the database and guesses for years |
| --- | --- |
| **Code (proposed)** | hopeless, on any number of computers |
| Passphrase | People choose what can be guessed. A slow hash makes that dearer, not impossible |
| Token, as with tracks | also hopeless. But tokens are in CI and on computers of agents, and "Revoke all tokens" would destroy the copy on the day it is needed |

**The backup key is in the same file, with the second code.** [ADR 0023](../decisions/0023-trusted-keys-in-order.md) has two keys so that the thief of the first does not have the second. This stays true: `key check` and `key restore` ask only for the first code. The second is typed when the keys are made, and then only with `--backup-key`. So something that watches the keyboard on a normal day gets one key. And whoever loses one code still has the other key.

The second code belongs on paper. Both in one password manager is less safe, but still better than today, where both keys begin in the same folder and nobody checks whether one is moved.

*One code for both* would be one thing less to keep. But losing it loses both keys, and so does typing it once on a computer with malware.

### The file

Public keys in plain text, and for each private key an encrypted PEM block in the standard format (PKCS #8, PBES2, AES-256). **`openssl pkcs8` opens it with the code, so restoring does not need Overdub.** We tried it: Java 17 and 21 write and read it, OpenSSL 3.5 reads it.

This format does not notice changes, so each block has a checksum (HMAC) over the block, its public key and its place. Its key is derived from the code of the block, with a label of its own. The first one also covers the whole second block with its public key and checksum, or that there is none, so `key check` notices with the first code if somebody has damaged the backup key. `key restore` then still gives out the first key, with a warning. The checksum is verified before the block is read. A block without one, or with other parameters than ours, is skipped. So a server cannot change or swap keys unnoticed. `openssl` does not look at the checksum, so the docs say to compare the public key. The command line also compares with `publicKeys` in the kept release or, before the first one, in the build file. Without both, `restore` says that it cannot tell whether this is the current key.

### Keys that exist

`overdub key save` reads files, or one key from standard input. From the Keychain of a Mac:

```sh
security find-generic-password -s "<name>" -w | overdub key save - --server …
```

`security` prints a text of several lines as hexadecimal digits, so the command accepts these as well (tried on a Mac). A key that was made in the Secure Enclave cannot leave it. The command always makes new codes. The files stay where they are, and it tells the owner to delete the plain backup key.

**An app that is already released with one key needs no new store build.** Nothing in the app changes. The file then holds one key with one code, and `key save` compares it with the kept release, or with `publicKeys` in the build file if the release was kept before Overdub recorded its keys. A build file may have changed since then, so in that case it says "not checked against the installed app". The place of a key comes from there as well, not from the order on the command line: a backup key that is saved alone does not become the first. It says that the next store release should have a second key.

### What the owner sees

| | |
| --- | --- |
| **No copy** | The console has a red line for the app: "No copy of the key is stored here." `overdub publish` says it as well |
| **Old:** the release trusts a key that is not in any copy | `publish` compares the kept release with the public keys of the copies, and names what is missing. It only warns: a repair must not wait for this. A GitHub job may ask for these public keys, but not for the file |
| **Does not fit or does not open** | `keygen` and `key save` fail, and say that nothing is safe yet. Later, `key check` fails and names the key |

The console says "stored on 3 January", never "safe", and `publish` says which keys a copy *claims* to have: the server cannot know whether a file opens. Only `key check` is proof.

### So that it works on the day

1. **At the start.** `keygen` shows the codes and asks for them again. It then fetches the file from the server, opens it with what was typed, signs something and checks that with the public key. Only then it prints `publicKeys`. So no app is built with a key that cannot be restored.
2. **Before each store release,** `key check` does the same with the first code. It says that the second code was not tried, because a lost sheet of paper would otherwise stay unnoticed until the emergency. So look at the paper each time. `key check --backup-key` tries that code: rarely, and on a computer that you trust. With `--server`, a check passes only if the copy on the server opens, and it names the place that it has checked.
3. **In our tests.** One goes the whole way: `keygen`, an empty computer, a server from a backup of its database, `key restore`, `publish`, and the app takes the update. The same with an app that has only one key, and with a computer that is still signed in to the console after the emergency. Another opens a file of the first version, for ever. A third opens it with OpenSSL.

**On the day itself,** with a new computer and nothing else:

1. If the server is gone, too, restore it from its backup. Then press "Revoke all tokens", because an old backup brings revoked ones back. Overdub cannot see whether there is one, so the docs say how to try that.
2. Sign in to the console and download `overdub.keys`. That needs no token. It contains all copies, each with its date and who added it.
3. **The computer is broken or erased, and nobody else can have read its disk:** `overdub key restore` and the first code. Make a token in the console and publish as always. Nothing else changes.
4. **The computer was lost or stolen, somebody else may have the key for another reason, or the first code is lost:**
   - If somebody else may have the computer, sign it out first, because the console may be open on it, and "Revoke all tokens" does not end that. End its access to GitHub or Gitea and to the sign-in provider. Then change `OAUTH_SESSION_SECRET`, also `OVERDUB_ADMIN_TOKEN` if it was there, and restart the server.
   - `overdub key restore --backup-key` and the second code. Then follow the [list in the README](../../README.md#when-a-key-is-stolen). It revokes all tokens and ends the first key for good.
   - **With only one key** there is nothing that ends it: restore it with its code, revoke all tokens and replace the key in CI. Only a store release with two new keys ends the stolen one. The same goes if somebody may have both keys.
5. After that, the backup key signs every day. `overdub key next` makes the next backup key and saves both with two new codes. It asks for these again and tests the stored file, as `keygen` does. It never writes the new one in plain text, unlike `keygen --one` in that list today.

## Rules that follow

- **Only the `overdub` command asks for a code.** The console never does, because a server that was taken over could read it. This sentence stands next to the codes when they are shown. What a server answers is printed without control characters, and every line of a message is marked as its text. Only the link, the key or the token that a `track` command prints for a script stands alone.
- **Codes are shown and read only on a terminal** (`/dev/tty`, so a key can still come through a pipe). They are on its alternate screen, which is cleared before the command asks for them. A recorder of the terminal still sees them, and so does an agent that opens one of its own. So the docs say: run `keygen` yourself. `--code-file` only reads, one code for each file, for `check` and `restore`.
- **A code can also go into a store without a terminal,** if the owner names a command that takes it and one that gives it back. It counts only after it came back and opened the file. The command line shows nothing of what these commands print and overwrites no entry that it can see. What this gives up is in the [README](../../README.md#codes-that-nobody-sees): with both stores open, this computer has both codes.
- **The server never replaces or deletes a copy, it adds one,** up to 20 with 16 KB each. A token for Main can add and fetch. One for tracks and a GitHub job can do neither. Somebody who has signed in can always add one, by uploading `overdub.keys` in the console. `check` and `restore` try all copies until one opens, so junk hides nothing.
- **When an app is disconnected, its copies stay for 30 days.** Only somebody who can still push to its repository at that moment, or who made the app if it has none, can get them, never a new app of the same name. The console shows them, and who disconnected the app and when. Nobody can shorten the 30 days.
- **An app can be connected before it has a key,** because `keygen` needs the server and the server wants a key. The owner pastes the public key later, as today. No token gets a new right for this. If the app has a key already, `keygen --server` stops before it makes any.
- **What a loss means is said in one sentence,** by `keygen` and `key save` next to the codes, and by the console next to the copy: "If you lose this computer and both codes, nobody can ever update the installed apps again. Keep the first code in your password manager and the second one on paper." With one key it says "this computer and the code". It also says that the owner needs a sign-in to the console that works without this computer, or a copy of `overdub.keys` in another place.

## What this does not solve

- If both codes are lost, the copy is worthless. Whoever still has `overdub.key` can save it again. The next store release then needs a new backup key.
- With both codes in one password manager, most of the protection against its theft is gone.
- Whoever has a code and any copy of the file has that key. New codes do not help against old backups. Only a store release does.
- The password manager must not have its only copy on the same server.
- Malware on the computer where `keygen` runs gets everything, as today.
