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

**A file gets a new name from its content.** Compose keeps what it has read under its path, so the image of an update must not have the path of the installed one there. The functions of ours look up which file belongs to the language, the theme and the density. If the update has it, they give Compose a resource with the path `overdub/<hash>/…`. It can never meet the image of the installed app or of another update, and going back needs nothing.

**The accessor of a changed image keeps its path.** At first it had the new one. But code that goes past our functions, such as a library, then found nothing there, and the app crashed, though only if nobody had shown the image before. Now such code shows the image of the installed app. Only a new file has the new path in its accessor, as the installed app has no such file.

An accessor such as `Res.drawable.icon` computes its value once and keeps it. If an update arrives while the app runs, the old value would stay, so the update replaces the getter and brings a value of its own. The functions that call it stay native. The value also gets another ID, made from the content of its files, because Compose takes two resources with the same ID for equal and would not draw again.

**Android gets fonts as files.** Compose for Android can make a font from a file, which is public API. The store build notes in the manifest that this app needs it, and the update marks its fonts. `Updates` writes them next to the update before the app starts with it, and deletes them together. If that fails, the app starts without the update: a full disk must not become an exception while the app draws. The cache folder would be wrong, because the system may empty it at any time. Only hot reload uses it, and apps that keep updates in their own way.

**Every file of Compose is in the manifest, with a hash.** An update contains exactly the files that differ, and the names of those that are gone: `Res.readBytes` does not find them any more, as in a new store build. This also notices a change in `files/`, which the generated code does not show.

**What goes past these functions refuses the update.** Showing the old image is better than a crash, but nobody would notice it. So the build looks for these, and names the file and the place in the code:

- `Res.getUri` for a changed file. A web page can lead to every other file in `files/`, so there each of them counts. An SVG could as well, but whoever shows it as an image does not load them.
- a `ResourceReader` of the app's own
- an image or a font that the app gives to a function of a library, also as `Any`, as image loaders take it. There the build looks at every value that the expression can have, as in `load(url ?: Res.drawable.avatar)`. A parameter that the app leaves out, or `null`, is no image
- a member of a library that the app overrides and that returns one, such as `override val icon get() = Res.drawable.home`, and a lambda in the place of such an interface

Libraries that do not know the resources of Compose, such as Kotlin's own and those of Android, may get images: a list or a `remember` shows nothing itself. The build also does not refuse a type parameter, as in `fun <T> show(model: T)`, or a `vararg` of `Any`, because nearly every use of them is harmless. Of variables of the type `Any` it only follows a local `val` with an initial value. If `Res` is public, the report of the update names the images that code without the plugin still shows as before, and the new variants that end in an error there.

In an app with several modules, the file and the code can be in different ones. [ADR 0011](0011-modules-are-compiled-apart-and-linked-in-the-build.md#images-fonts-texts-and-files) says how the build brings them together.

## Consequences

- One internal function of Compose is needed: `getResourceItemByEnvironment` tells which file belongs to a language and a theme. The compiler plugin looks for it in the store build. If it is not there, the app takes no files, and updates that need them are refused. Compose can also get a new function that reads files. The update build treats it like one of a library and refuses.
- The files stay in memory with the update, once. Whoever reads one gets a copy, as from Compose. They are not compressed, so a large font makes a large update.
- `Res.getUri` for a file of an update is refused, although a file in the cache would have an address, too. The address in the installed app is one that players and web views may open. For another one the app needs settings that the build cannot see.
- Code without Overdub that uses `Res` of a module with Overdub would still show the old image. If the image has got its first file for the dark theme, a language or a density, it is an error there, because the installed app has no such file. The build of the update cannot see what that code does with the image. So if a module without the plugin can use it, the update is refused. Nobody tells the module that starts the app who uses it, for example an Android app module. This is a known limit, and there the report has a note.
- The store build is needed once more: apps that were built before cannot take files.
