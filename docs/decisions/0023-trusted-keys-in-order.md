# ADR 0023: An app trusts several keys, and a later one ends those before it

- **Status:** accepted
- **Date:** 2026-12-31

## Context

The app in the store contains the public key of its owner ([ADR 0007](0007-signed-static-files.md)). There was only one. If the private key was lost, that release could never be updated again. If somebody stole it, nobody could stop them.

Several keys that are all worth the same would only help after a loss. A thief could go on signing. Worse, an app takes no update with a smaller number than it has seen ([ADR 0009](0009-updates-go-back-by-themselves.md)). Whoever has a key can sign the highest number there is, and then the owner cannot repair anything, with no key at all.

This has to be right before the first store release, because nothing can add it to an app that people already have.

## Decision

**An app has a list of public keys, and their order counts.** The first one signs every update. The second one lies in a safe.

**Updates are compared by the place of their key first, and by their number only after that.** So the first update of the backup key is newer than everything that the first key can ever sign. The app already remembers the newest update it has seen, and with it now the key. That is all it takes to end a key: no list of revoked keys, no date, no other kind of file.

**Nothing of an ended key comes back,** also if there is no space to store the update that ends it: then the app runs as it was shipped. The app reports an update of an ended key as refused, not as an old one: somebody may be using a stolen key. If an update of a later key does not work, the app runs as it was shipped, and does not return to the update before it.

**The format of updates stays the same.** The app finds out which key fits. The place of the key is in the upper byte of the number that the app remembers, and never leaves the device. The place means nothing with other keys, so what the app remembers belongs to the build and its list of keys. After a store release with a new list, the app starts from the shipped version, as after every new build.

**The keys are in the build file.** There the build checks that they are keys, `overdub release` keeps them with the manifest, and `overdub publish` refuses a key that the release does not trust. The server does not hear when an app refuses an update, so a wrong key has to be found before. An app with [tracks](0019-tracks-for-branches.md) can still pass others at the start.

**`overdub keygen` makes two keys,** unless somebody asks for one more with `--one`. [ADR 0026](0026-keep-the-key.md) says how they are kept. Publishing with a later key needs `--retire-earlier-keys`, because nobody can undo it. The number of the update before is only counted on from if the same key has signed it, as far as the keys of the release are recorded. Otherwise a thief could use up the numbers of the backup key, too.

## Alternatives

- **A signed message that replaces a key.** It could name keys that did not exist when the app was built. But it needs a format of its own, and whoever steals the key that signs it owns all apps for good.
- **Certificates with an end date.** Phones with a wrong clock would refuse repairs.
- **Comparing the number with the clock of the phone,** to refuse those of the far future. The same problem.

## Consequences

- An app learns that a key has ended only from an update. A new installation of the same release trusts the first key until then. If the device loses its local update history, for example because the `memory` file is missing or damaged, it trusts the keys as a new installation would. A thief who also controls the server can use that. Only a store release without the key ends it.
- Code of a thief that has already run in the app can do what the app can, and also change what it remembers.
- After the backup key was used, it is the key for every day of this release. The next store release needs a new second one.
- Two releases with exactly the same code have the same build ID and get the same update. So `overdub publish` wants a key that both of them trust. If only the keys are different, remove the folder of the older release when nobody uses it any more.
- If the last key is stolen, nothing helps but a store release.
- The deployment server knows one key for each app. Its owner changes it in the settings. `overdub withdraw --server` then ends the first key for everybody at once: whoever has stolen it may have published with `--no-undo`, and with a number up to a day ahead. So the command line asks the server for the last number and counts on from it. It signs none that is more than two days ahead: a server that lies could use up the numbers of the backup key.
- The APKs of [tracks](0019-tracks-for-branches.md) and development builds trust one key. Android checks their signer as well, so a stolen key alone brings no foreign code into them. After a change people install one APK by hand.
- `withdraw` writes the update format of its own version. If there is no update of the build yet, nothing says which one the app reads. A release with a file `keys` and no other sign has format 6. The version that brings format 7 has to write the format down in `overdub/<release>/`.
