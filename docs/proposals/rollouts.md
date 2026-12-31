# Proposal: rollouts with a deployment server

Status: built, see [ADR 0010](../decisions/0010-optional-deployment-server.md) and [server/README.md](../../server/README.md). Three reviewers read the first version of this proposal and gave it 6/10 each. What they changed is at the end.

A static folder ([ADR 0007](../decisions/0007-signed-static-files.md)) gives an update to every app at once and hears nothing back. An **optional** server decides who gets an update and when, and shows how it does. The basic case: 1 %, then 10 %, then everybody, and it pauses by itself if the update crashes.

## Five harder cases

1. **The app that never restarts.** A kiosk or a till runs for weeks, and an update is used from the next start on. A wrong tax rate has to be gone today.
2. **The update that is wrong but does not crash.** The new checkout works, but fewer people finish it. No crash counter sees that.
3. **One fix, seven builds.** Versions 1.3 and 1.4 are in use on iOS, Android and the desktop. Each needs its own file. People think of it as one fix with one button to stop it.
4. **One customer first.** Staff, then the customer who reported the bug, then the others. The server must not learn who anybody is.
5. **Taking it back without the key.** An app never takes an update with a smaller number than it has seen, and the server has no key to sign a new one.

## In the app

Nothing new is needed for the basic case. `Updates.check()` works with a folder and with the server. Two optional additions cover the harder ones:

```kotlin
// 1: it says whether an update waits for the next start
if (Updates.check().kind == UpdateEvent.Kind.READY) restartWhenIdle()

// 4: words that only you understand
Updates.check(groups = setOf("staff", "customer-17"))

// 2: counted, and sent with the next download
Updates.signal("checkout-done")
```

That is all. Cases 3 and 5 need nothing in the app.

## What the app says

It asks for `<build>/latest`, as before. A folder answers with the name of a file. The server answers `check-in 1`, and only then the app sends lines of text to `<build>/check-in`:

```
check-in 1
id 945f9e5acf274ea08c32fef3e58c8bda
platform android
running 1766570000000 worked
group staff
signal 1766570000000 3 checkout-done
failed 1766560000000
crash 1766560000000
java.lang.IllegalStateException
    in at.example.shop.total
```

The answer is the name of the file for this device, or nothing. So a folder never gets an ID, and a released app can move from a folder to the server without a new build. The ID is random and made by the app. Crashes come without their messages, because those often contain what somebody has typed. Both sides ignore lines that they do not know.

## Who gets it, and when

A **rollout** is one change. It holds one signed update per build (case 3), and everything below applies to all of them together:

```
overdub publish android/update.ovd ios/update.ovd --key overdub.key --server https://overdub.example.com/shop
```

A **plan** says how it proceeds. The console edits it:

- **Steps:** a share of all devices, groups, or both. Every step includes those before it, takes a number of hours, and can wait for somebody to approve it. A device keeps its place for the whole rollout and has another one in the next.
- **When it pauses by itself:** more than 2 % of the devices went back, and at least three. Or a signal comes too often or too rarely per check-in, compared to devices of the same builds without the update (case 2): `checkout-failed 1.5` is an upper limit, `checkout-done 0.8` a lower one. Nothing counts during a pause, and of each device only one check-in in ten minutes.
- **Enough devices:** no step ends before 20 devices have run it, also not the last one. If your app has fewer, lower the number, or go on by hand.

**It says so.** An app can have one address, such as a webhook of a chat. It gets a message when a rollout has paused by itself or waits for approval.

**Only people take an update back.** Anybody can send a check-in, so a server that did it alone could be made to do it.

**Taking back without the key** (case 5): `overdub publish` signs a second file for every update, with the next number. It holds what was live before (`--before`) or nothing, which is the app as it was shipped. The server can only hand it out. Whoever controls the server cannot run code of their own, but they can take an update back. `--no-undo` leaves the second file out.

## What the review changed

- After an update is taken back, a device first gets the way back, and only then anything newer. Otherwise a later crash could bring the old one back for good.
- `Updates.isUrgent` is gone. `download` returns whether an update waits, and the app decides.
- Undoing alone is gone. A rollout only pauses by itself.
- **A/B tests are left out.** Until now nobody needs them, and they need nothing new in the app: publish the winner again. The server can learn it later.
- Signals are compared only in steps with a share. The members of a group differ from others in more than the update.
- Not taken: hashing the names of groups. Everybody can guess `staff`, so it would only look safe. Use words that say nothing.

## Not planned

Rules with conditions, attributes with values, installing into the running UI, and statistics about people.
