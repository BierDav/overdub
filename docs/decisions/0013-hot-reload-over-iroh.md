# ADR 0013: Hot reload finds the computer by its key, over iroh

- **Status:** accepted
- **Date:** 2026-12-25
- **Changed:** 2026-12-26 by [ADR 0015](0015-universal-updates.md) for apps that opt into universal updates.

## Context

Until now an app asked `overdub dev` over plain HTTP at an address. Whoever tried hot reload on a phone had to know how it reaches the computer: `adb reverse` after every time the cable was out, or `--lan` and an app that was built with the address of the computer. A phone in another network could not be used at all. And everybody in the network could read the updates, or answer in the name of the computer and run code in the app.

Nobody should have to think about that. Pull out the cable, change the Wi-Fi, go somewhere else: hot reload goes on.

## Decision

**The app knows a public key instead of an address.** [iroh](https://www.iroh.computer) connects to a key, wherever its owner is: in the same network, through a router, or through a relay if there is no direct way. It changes the way without losing the connection. We use the official libraries for the JVM, for Android and for Swift, in the same version.

**One key pair for each checkout, not for each run.** The first build with `overdub-dev` makes it in `.gradle/overdub/dev.key`, and the public half goes into `OverdubApp`. With a new key for each run, an installed app could not find the next one: only a cable to an Android device could tell it, and an iPhone has nothing like that. The file is not in `build`, so `clean` leaves it there, and two checkouts never answer the app of the other.

**The key also says the port.** An app on the same computer goes to `127.0.0.1` at that port, so the desktop and the iOS Simulator need no internet.

**The cable is one more way, without anything to do.** `overdub dev` watches adb and leads the port of every device to the computer, also after it was plugged in again. `adb reverse` only takes TCP and iroh speaks UDP, so both ends put the datagrams into a TCP connection. The libraries offer no way to add a transport of our own, but for iroh this is just another address. When the cable goes in or out, the app connects anew: a connection that is there would not look for it.

**Asking stays as simple as it was.** The app sends its build and the hash of its last update, and gets the next one or, after two seconds, nothing. So it soon notices when nobody is there any more, and `overdub dev` need not know which apps there are.

## Consequences

- Only the owner of the private key can give the app an update, and nobody on the way can read it. Who has the app can ask for updates, but only for a build whose ID they know.
- `overdub dev` and the app talk to the servers of number 0, the company behind iroh: they pass on the addresses of a key, and what is encrypted if there is no direct way. They see the addresses of both, not the content. Without internet the cable, the desktop and the Simulator still work, but not an iPhone in the same Wi-Fi.
- Every app of a build that has `overdub-dev` anywhere contains the public key, also a store build. Leave the module out of what you ship, as before.
- `overdub dev` needs Java 21, and so does hot reload on the desktop, because iroh is compiled for it. Everything else still runs on 17. There is no library for Macs with an Intel processor.
- The library for Apple is written in Swift, which Kotlin cannot call. A small file in Swift offers functions of C, and both are inside of `overdub-dev`. It is made for iOS 17.5 and macOS 14.5. A debug build for iOS gets about 16 MB larger, one for Android about 60 MB with the machine code for all four kinds of processors, and about 23 MB with only `arm64-v8a`.
- `overdub-dev` has one more variant for Android, because the machine code there is another one. It has the same classes, so building Overdub still needs no Android SDK.
- `--port` and `--lan` are gone. Only one `overdub dev` can run for a checkout. It shows all targets.
