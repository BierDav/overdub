# Proposal: Overdub keeps the signing key safe

Status: proposed, nothing is built. What the reviewers changed is at the end.

If the private key of an app is lost, its installed releases never get an update again. Today `overdub keygen` writes two plain files next to each other and tells the owner to move one away. Everything after that is up to the owner. Owners expect that their key survives because their deployment server is backed up. It does not: the server never gets it ([ADR 0010](../decisions/0010-optional-deployment-server.md)).

## Recommendation

**The command line encrypts both private keys on the computer of the owner. The server stores only the encrypted file,** so it is in every backup of its database. It cannot open the file and never sees what does.

**A backup of the server alone is not enough.** The owner has to keep a recovery code. Only a server that can open the key by itself could avoid that, and we advise against it.

| | **A. Encrypted copy (proposed)** | B. The keys themselves in a password manager | C. The server has the key | D. As C, but only a token opens it, like [tracks](../decisions/0019-tracks-for-branches.md) |
| --- | --- | --- | --- | --- |
| The computer is lost | file and code | password manager | nothing to do | nothing to do, but a token is needed |
| The database or a backup is stolen | the thief has nothing | – | **code in every app** | nothing |
| The running server is taken over | as today: it can hold updates back and take them back, but bring no code of its own to Main | as today | **code in every app, at once** | **the same, as soon as somebody publishes** |
| A token is stolen | nothing | – | **code in every app** | **code in every app** |
| The password manager is stolen | nothing without the file. If the sign-in to the console is in it, too: every key whose code is there | every key in it | nothing | nothing |
| All tokens are revoked | nothing happens | – | nothing happens | the key is lost, so A or B is needed as well |
| GitHub Actions | needs the private key as a secret | the same | needs no secret | needs a token as a secret |
| What we build | commands, a table, a part of the console | `key check`, some text | signing on the server, rights, a log. Replaces ADR 0010 | as C, and what opens the key |
| Changing our mind | possible at any time | possible at any time | needs new keys and a store release: old backups have the key | the same, if a token was ever stolen |

- **Why not C or D:** they take the key out of CI, where it is most easily stolen. That is a real advantage. But then one stolen token or one hole in the server is enough to run code in every installed app. The backup key would still have to stay away from the server, so it would need A or B in any case.
- **Why not only B:** it is the least to build, and **every owner can do it today**. But a leaked password manager is then enough for everything, Overdub cannot tell anybody that a key was never saved, and the server that is backed up anyway does nothing for it. If A is too much, B with a `key check` is the second best.

Nothing changes in apps, updates or their format. So this can come before or after a store release, and it does not hold up any.

## How it works

```
overdub keygen [--server https://overdub.example.com/shop]  # makes both keys and the encrypted file
overdub key save overdub.key overdub.backup.key [--server …]  # the same for keys that exist
overdub key check [--server …]                              # proves that restoring works
overdub key restore [--server …]                            # writes overdub.key on a new computer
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

**The backup key is in the same file, with the second code.** [ADR 0023](../decisions/0023-trusted-keys-in-order.md) has two keys so that the thief of the first does not have the second. This stays true: `key check` and `key restore` ask only for the first code. The second is typed when the keys are made, and then only with `key restore --backup-key` on the day of an emergency. So something that watches the keyboard on a normal day gets one key. And whoever loses one code still has the other key.

The second code belongs on paper. Both in one password manager is less safe, but still better than today, where both keys begin in the same folder and nobody checks whether one is moved.

*One code for both* would be one thing less to keep. But losing it loses both keys, and so does typing it once on a computer with malware.

### The file

Public keys in plain text, and for each private key an encrypted PEM block in the standard format (PKCS #8, PBES2, AES-256). **`openssl pkcs8` opens it with the code, so restoring does not need Overdub.** We tried it: Java 17 and 21 write and read it, OpenSSL 3.5 reads it.

This format does not notice changes, so each block has a checksum that only the code can make (HMAC), over the block, its public key and its place. A server cannot change or swap keys without being noticed. The command line also compares with `publicKeys` in the kept release or, before the first one, in the build file. Without both, `restore` says that it cannot tell whether this is the current key.

### Keys that exist

`overdub key save` reads files, or one key from standard input. From the Keychain of a Mac:

```sh
security find-generic-password -s "<name>" -w | overdub key save - --server …
```

`security` prints a text of several lines as hexadecimal digits, so the command accepts these as well (tried on a Mac). A key that was made in the Secure Enclave cannot leave it. The files stay where they are, and the command tells the owner to delete the plain backup key. If there is only one key, it says that the next store release should have a second.

### What the owner sees

| | |
| --- | --- |
| **No copy** | The console has a red line for the app: "No copy of the key is stored here." `overdub publish` says it as well |
| **Old:** the release trusts a key that is not in any copy | `publish` compares the kept release with the public keys of the copies, and names what is missing. It only warns: a repair must not wait for this. A GitHub job may ask for these public keys, but not for the file |
| **Does not fit or does not open** | `keygen` and `key save` fail, and say that nothing is safe yet. Later, `key check` fails and names the key |

The console says "stored on 3 January", never "safe": the server cannot know whether a file opens. Only `key check` is proof.

### So that it works on the day

1. **At the start.** `keygen` shows the codes and asks for them again. It then fetches the file from the server, opens it with what was typed, signs something and checks that with the public key. Only then it prints `publicKeys`. So no app is built with a key that cannot be restored.
2. **Whenever you like,** `key check` does the same with the first code. The docs recommend it before each store release.
3. **In our tests.** One goes the whole way: `keygen`, an empty computer, a server from a backup of its database, `key restore`, `publish`, and the app takes the update. Another opens a file of the first version, for ever. A third opens it with OpenSSL.

**On the day itself,** with a new computer and nothing else:

1. If the server is gone, too, restore it from its backup. Overdub cannot see whether there is one, so the docs say how to try that.
2. Sign in to the console and download `overdub.keys`. That needs no token.
3. `overdub key restore`, and type the first code. After a theft, or if that code is lost: `--backup-key` and the second one.
4. Go on with the [list in the README](../../README.md#the-two-keys).

## Rules that follow

- **Only the `overdub` command asks for a code.** The console never does, because a server that was taken over could read it. This sentence stands next to the codes when they are shown, and what a server answers is marked as its text.
- **Codes are shown and read only on a terminal** (`/dev/tty`, so a key can still come through a pipe). They are not in the output that a log keeps. An agent can still open a terminal of its own, so the docs say: run `keygen` yourself. For machines there is `--code-file`. It takes only codes that Overdub has made.
- **The server never replaces a copy, it adds one,** up to 20 with 16 KB each. A token for Main can add and fetch. One for tracks and a GitHub job can do neither. Somebody who has signed in can always add one. `check` and `restore` try all copies until one opens, so junk hides nothing.
- **Only somebody who has signed in can delete one.** Deleted copies can be brought back for 30 days, also those of an app that was disconnected.
- **An app can be connected before it has a key,** because `keygen` needs the server and the server wants a key. The owner pastes the public key later, as today. No token gets a new right for this. If the app has a key already, `keygen --server` stops before it makes any.

## What this does not solve

- If both codes are lost, the copy is worthless. Whoever still has `overdub.key` can save it again. The next store release then needs a new backup key.
- Whoever has a code and any copy of the file has that key. New codes do not help against old backups. Only a store release does.
- The password manager must not have its only copy on the same server.
- Malware on the computer where `keygen` runs gets everything, as today.

## What the reviewers changed

Two members of the council (Opus and Gemini, 7/10 each) and a security reviewer read the first version. GPT was not available. The first version had one code for both keys, compared only with C and said that a server that was taken over "can hold updates back and nothing more". New since then: B, D, the second code, the checksum, the steps for the day, the rules for junk and deleted copies, and a safe `keygen` without options. Left out: a reminder after 180 days, and entering the public key with a token.
