# ADR 0026: The server keeps the signing keys, but cannot open them

- **Status:** accepted
- **Date:** 2026-12-31
- **Changed:** 2027-01-01. Check the public keys before uploading a store release.

## Context

Without its private key, an app in the store never gets an update again. `overdub keygen` wrote two plain files and left the rest to the owner. Owners expect that the key survives because their deployment server is backed up. But the server never got it ([ADR 0010](0010-optional-deployment-server.md)), for a good reason: whoever has the key brings code to every installed app.

## Decision

**The command line encrypts the keys on the computer of the owner, and the server stores only the encrypted file.** It is in the database, so in every backup of it. Neither the server nor a copy of its database can ever sign for Main.

**A code that Overdub makes opens a key.** It has 130 random bits, so nobody can guess it from a stolen database. A passphrase can be guessed. A token ([ADR 0019](0019-tracks-for-branches.md)) would be gone with "Revoke all tokens", on the day when the copy is needed.

**Each key has a code of its own.** [ADR 0023](0023-trusted-keys-in-order.md) has two keys so that the thief of the first does not have the second. The first code is typed for checks and restores, the second one almost never. So one code that leaks or is lost does not cost both keys.

**Nobody depends on Overdub for restoring.** The file has a standard format that `openssl` opens. An HMAC with a key from the code protects it against changes, and the command line compares with the public keys that the app was built with.

**A key counts as safe only after it was restored once.** `keygen` asks for the codes again and opens the file from the server with them, before it prints the public keys for the app. `key check` repeats that at any time. It also compares the keys in order with those in the build file and the newest kept release, because a store release with other keys can never be corrected.

**Codes are typed only into the `overdub` command,** never into the console, which comes from the server.

**Or they never reach a person.** The owner can name commands that put each code into a store of their own and read it back. Somebody who does not want to handle codes would otherwise write a script that plays the terminal, and that would see them. By default a terminal is needed.

Nothing changes in apps, so one that is already released can move without a new store build. Without a server, the same file goes where the owner has their backups. The [proposal](../proposals/keep-the-key.md) has the commands, the rules for copies and the steps for the day of a loss.

## Alternatives

- **The keys themselves in a password manager:** no more effort for the owner, and nothing to build. But one leak gives away everything, and Overdub cannot tell anybody that a key was never saved.
- **The server signs by itself:** no key in CI and no codes. But then a stolen token or a hole in the server runs code in every installed app. Old backups keep the key, so only a store release could take this back.
- **The server signs, and a token opens the key:** a stolen database is harmless, but a stolen token is not, and revoking all tokens destroys the key.
- **One code for both keys:** one thing less to keep. Losing it loses both, and so does typing it once on a computer with malware.

## Consequences

- Whoever loses the computer and all codes has lost the app's updates for good. A backup of the server does not help without a code.
- A broken computer costs nothing but the restore. One that somebody else may have costs the first key, because it lies there in plain text for signing. Then the backup key has to end it. An app with only one key needs a store release for that.
- Whoever has a code and any copy of the file has that key. A new code does not change that for old backups.
- CI still needs the first key as a secret.
- Somebody with a token for Main gets the encrypted file. It is worth nothing without a code.
