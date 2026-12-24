# ADR 0012: Compose reads the files of an update through its own reader

- **Status:** accepted
- **Date:** 2026-12-24

## Context

An update could bring new texts, but no images, fonts or other files. Even a new icon needed a release in the store.

Texts work with a trick: Compose keeps every text it has loaded, and an internal function of Compose puts those of the update there before anyone asks. Images have such a memory as well, but it is private, and it holds decoded images for one screen density. There is nothing to put a file into.

What reads a file in Compose 1.13:

| | Reads with |
| --- | --- |
| `painterResource`, `imageResource`, `vectorResource`, `Font` on the desktop, iOS and macOS | the `ResourceReader` in `LocalResourceReader`, which an app can replace |
| `Font` on Android | the assets of the app, directly |
| `getDrawableResourceBytes`, `getFontResourceBytes`, `Res.readBytes` | the reader of the platform, directly |

We looked at these other ways:

- **Put the files where the platform looks for them.** On iOS a path with enough `../` leaves the app's folder. On the desktop it takes reflection on a private field, on Android hidden functions of `AssetManager`, which every version of Android may block. That is one trick per platform.
- **Interpret every function that shows a changed image.** It costs nothing in the store build, but slows down code that has not changed, and refuses the update if one of these functions cannot be translated.

## Decision

**The store build puts a small function between the app and each of these seven functions of Compose.** They are in the template `ResourceFiles.kt`, and the compiler plugin leads the calls there: those of native code and those of updates, as both go through the same entry points. Without an update they look at one field and call Compose.

If an update with files is there, they give Compose a `ResourceReader` that knows these files and passes everything else on. This is public API of Compose, and Compose still decides about language, theme and density, decodes, and keeps the result.

**A file gets a new name from its content.** Compose keeps what it has read under its path. The accessor of a changed image in the update has the path `overdub/<hash>/…`, so it can never meet the image of the installed app or of another update there. Going back needs nothing: the old accessor has the old path. `Res.readBytes` takes a path from the app, so for it the update also knows the old name.

An accessor such as `Res.drawable.icon` computes its value once and keeps it. If an update arrives while the app runs, the old value would stay, so the update replaces the getter and brings a value of its own. The functions that call it stay native. The value also gets another ID, because Compose takes two resources with the same ID for equal and would not draw again.

**Android gets fonts as files.** There the font of an update is written to the cache of the app, and Compose makes a font from that file. This is public API of Compose for Android.

**Every file of Compose is in the manifest, with a hash.** An update contains exactly the files that differ, and the names of those that are gone: `Res.readBytes` does not find them any more, as in a new store build. This also notices a change in `files/`, which the generated code does not show.

**What goes past these functions refuses the update.** The build looks for `Res.getUri`, for a `ResourceReader` of the app's own, and for functions of libraries that take a `DrawableResource` or a `FontResource`. It names the file and the place in the code.

## Consequences

- One internal function of Compose is needed: `getResourceItemByEnvironment` tells which file belongs to a language and a theme. The compiler plugin looks for it in the store build. If it is not there, the app takes no files, and updates that need them are refused. Compose can also get a new function that reads files. The update build treats it like one of a library and refuses.
- The files stay in memory with the update, once. Whoever reads one gets a copy, as from Compose. They are not compressed, so a large font makes a large update.
- `Res.getUri` for a file of an update is refused, although a file in the cache would have an address, too. The address in the installed app is one that players and web views may open. For another one the app needs settings that the build cannot see.
- A module without Overdub that uses `Res` of a module with Overdub gets the new name, but reads past the update: Compose reports that the image is missing. The build of the update cannot see that module. This is a known limit.
- The store build is needed once more: apps that were built before cannot take files.
