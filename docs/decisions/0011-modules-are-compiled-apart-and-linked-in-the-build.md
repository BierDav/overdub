# ADR 0011: Modules are compiled apart and linked in the build

- **Status:** accepted
- **Date:** 2026-12-24
- **Changed** 2026-12-30. JVM development builds reuse the last comparison.

## Context

An update could only change one Gradle module. Everything else counted as a library, and a change in it was refused. Many apps have a module for the data, one for the design and one for every feature, so for them that was most of the code.

Three things make several modules harder than one:

- Kotlin compiles a module **without the code of the others**. It sees their declarations, but not what is inside of their functions, not their default values, and nothing of what an update makes of their classes.
- Yet that code can depend on the inside. A caller contains the body of an inline function, the value of a constant, and the default values that it leaves out.
- A module can be used by several others, and by more than one app.

## Decision

**Every module is compiled on its own, exactly as Gradle does it, and writes a part of the update. The module that starts the app links all parts into one `update.ovd`.** It is the same as with object files in C.

- A module with the plugin and without `overdub { release = … }` is a part of the app. Its store build has entry checks, entry points and a manifest of its own. Its host object leads to those of the modules it uses, so the app still passes only `OverdubApp`.
- The manifest also says what others have to know about the module: for every public function and class whether callers depend on its inside, with a hash of that, and whether an initializer may call it.
- An update build writes a **part file**: bytecode in which everything of another module is a name, not a number. The next module reads what changed from it. If a function depends on something that changed, it changes as well.
- The last step knows all of them. It replaces names by numbers, finds the versions of new overridable members in all modules, and refuses if anything is missing. **The device gets one update with numbers only**, as before. The upper bits of a number say which module it belongs to.
- The ID of a build is the hash of its whole manifest, and that has the IDs of the modules it uses. So nobody can add something to the manifest and forget it in the ID. The module that starts the app has the list of libraries ([ADR 0006](0006-releases-are-kept-on-purpose.md)) for all of them, and a module with the plugin is not in it. That module has its own Java sources and resources in its manifest and compares them itself.
- If a module cannot be updated, its part file contains the reasons instead of code. The last step collects them, so `refused.txt` has those of all modules, each with the name of its module.

What a module without the plugin contains cannot change, also if it uses one that has it. So an update is refused if such a module would keep an old constant, default value or inline function, or if a function that it calls has moved to another module. **Java code is the same:** no update can change it, and it contains the values of Kotlin's constants. That goes for Java code in another module and in the module itself.

**A compiled call has to mean the same function as before.** If `price(a)` gets a second parameter and `@JvmOverloads`, Kotlin calls the new function, and Java still finds a `price(a)`, but only the old one in the installed app. So on the JVM the manifest says for every call that compiled code can make (class, name, types of the parameters) which function it leads to. If one of them leads to another function in the new version, the update is refused. Java sources are also compiled anew for a store build, and could then take a function that fits better. So there a new or removed function with the same name and number of parameters counts as well.

**Java does not know `internal`.** It can use such a class, constant or function in every module. No module knows who will use it, so each of them writes down what only Java can see, also if it has no Java code itself.

**A module can use another one without bringing it into the app** (`compileOnly`). If it has the plugin, its manifest says so. Gradle does not say it about one without the plugin. But its classes do: they contain the name of every class that they use, so the update build looks there if a module has changed. A call of something inherited only names the class below, so a class counts for all above it as well.

### What counts as a change

**One place in the code says what a module contains: `ModuleState`.** The store build writes it into the manifest as a hash for every class, every file with functions, and every resource. The update build makes the same from the new source and compares. Everything that asks whether a module has changed gets its answer from there: the linker, the check for two things with one name, and the report. At first each of them had a list of its own, and what one list did not have was lost without a word.

**The linker drops no part with something in it.** The installed app can reach a module only if every module on the way has the plugin. The linker leaves out the part of one that it cannot reach, and refuses the update if there is anything in this part: code, a text, a file, or a class that is not the same any more.

### How a name gets its module

Parts refer to each other by name, so a name must never fit two things. Kotlin allows two modules to have the same function in the same package, and a library can have one with that name, too. The package and the signature are not enough.

- **Outside of classes, a name contains its place.** This is what the module that is being compiled calls a function `price()` in the package `shop`:

  | The function belongs to | Name |
  | --- | --- |
  | this module | `shop/price()` |
  | the module `:core` with the plugin | `shop/':core'/price()` |
  | a library or a module without the plugin | `shop/PricesKt/price()` on the JVM, with the class of its file; `shop/app:prices/price()` on iOS and macOS, with the name of the KLIB |
  | nobody that the compiler knows | `kotlin/_/arrayOf()`: Kotlin itself makes such functions |

- **The place comes from the compiler, never from the name.** For every declaration it knows the JAR, the folder or the KLIB in which it found it. A module with the plugin is the place that has its generated host object. If the compiler does not say it and a module with the plugin has a function with that name, code that uses it cannot be in an update.
- **Each module writes its own things without its name.** Whoever reads them adds it, in one place in the code: `Keys.of`. The linker looks for `shop/':core'/price()` only in `:core`.
- **The hash of a function contains the names of what it calls.** So its callers change if a function moves to another module, and also if another module gets into the place of one with the same function.
- **Classes and their members have no module in their name.** An app can have only one class with a name, on every platform. If two modules have the same class and anything in it changes in one of them, also something private or the start value of an `object`, the update is refused. That includes the module that starts the app. If the class did not change, code that uses it can: every module keeps its own entry points for its own class, because only one of the two classes is in the running app.
- **On the JVM a file is a class, too.** Two modules that both have a `Utils.kt` in one package have the class `UtilsKt` twice, and so do two of which one has an `object UtilsKt`. It is treated like every other class: if anything in it changes, the update is refused. The same goes for an update that needs an entry point in such a file, because the app may have loaded the file of the other module. `@file:JvmName` gives a file another name.
- **A function that another module hands on to a library.** The build follows a function through the modules, but not what a library does with it there. If the library calls it at once, and it reads a start value that has changed its place, the order can be wrong and nobody says so. In the module that starts the app, the build assumes that the library calls it.
- **On iOS and macOS the same goes for public functions.** There Kotlin takes only one of two that have the same name and signature, for all callers, and the order of the libraries decides which one. An update that knows better would not be the same as a new version.
- **An internal member of a class has the module in its name.** Nobody in another module can see it, so a member with the same name in a subclass there does not override it.
- Names that are only compared inside of one module, such as private functions with their file, stay as they are.

### Images, fonts, texts and files

Every module with the plugin can have a class `Res` with files of its own ([ADR 0012](0012-files-through-composes-own-reader.md)).

- **Each module compares its own files** with those in its own manifest, and its part of the update has what is different. The app gets one list with the files of all modules, because it replaces the whole list when it installs an update.
- **Only the module that starts the app decides what is refused.** The changed file can be in one module and the code that goes past the update, such as `Res.getUri`, in another one that has not changed. So every module writes down each such place, whether or not a file has changed. The last module compares these places with the files of all, and a message names the file, the place and both modules.
- **A function of another module with the plugin is no library.** It may get an image, as its own calls of Compose ask the update, too. What it gives to a real library is in the list of its own module.
- **A module finds the library of Compose in its resolved dependencies.** Often only a design module declares it, with `api`. All targets have to see it: for iOS and macOS, Kotlin also shows what the other module has with `implementation`, and code for the JVM could not use that. A module that shows images, but was built without the functions that ask the update, counts as a library: then a changed image that it shows is refused.
- **Two modules with the same place for their files are refused** if one of these files changes. The finished app has only one file with that path.
- **A module without the plugin would still show the old file** if it uses a public `Res` of a module with the plugin. The build cannot tell whether it really does, so the update is refused, and the message names both modules and the file. Only for the module that starts the app there is a note in the report instead: Gradle does not tell it who uses it.
- **A module that shows images without the library of Compose UI** has no functions that ask the update for one. It says so in its manifest, and the modules that use it do not count on it.

## Rejected

- **Compile the sources of all modules together, once more.** One compilation sees everything, and nothing would have to be linked. But it would not be the same program: `internal` functions of other modules become visible and can win against the public one that the app really calls. Two modules can have an internal function with the same name. Modules have their own compiler arguments, plugins and libraries, and Compose decides differently about classes of its own module. Every one of these would make an update that is wrong without a word. It would also compile the whole app twice for every store build and every reload.
- **One update file or section for each module, put together on the device.** Then the device would find out that something does not fit. We refuse in the build, never on the device.
- **Share the code of the compiler between modules.** For machine code Kotlin has files with the code of a module, for the JVM and Android it does not.

## Consequences

- JVM development builds give callers a hash of each module's source outlines. The hash includes the resolved types of functions and properties and the source outside ordinary bodies, including annotations, constants, defaults, inline bodies, supertypes and sealed subclasses. A change to that hash makes callers compare the whole module, even when the update uses the same keys. Without an index, every source edit counts. Changes to the initializer graph alone still use the dependency check.
- Outside [JVM hot reload](0008-hot-reload-sends-updates.md), a change in one module compiles all modules that use it once more. Gradle does that for parts that do not depend on each other at the same time.
- Entry points for the libraries that every app gets are only in the module that starts the app. Another module adds those for packages that it uses and that no module below it has yet. So three modules are as large as one: the APK of a small app has 3.5 MB both ways, and the start takes the same time ([Benchmarks](../benchmarks.md#what-overdub-adds-to-the-app)).
- `-Poverdub.app=:shop` says for which app an update is, if two apps of a build share a module. `overdub update` starts Gradle once for each of them.
- An app can have up to 127 modules with the plugin besides the one that starts it. That is what fits into a number next to 16 million entry points. More are refused in the store build.
- An update calls the inline functions of other modules, it does not copy them. For lambdas that suspend, the module of the function adds a second version of it. With a `reified` type there is nothing to call. So if such a function has changed and another module calls it, the update is refused.
- Inline functions of other modules exist twice: for ordinary lambdas, and for those that suspend. The second one cannot call an ordinary function value. So an update is refused if a call has a lambda that suspends next to `::show`, a stored lambda or a default value.
- Updates of releases that were made before a module got the plugin stay refused. That module has no entry points in the installed app.

## Known limits

What compiled code has copied from another module, or calls in it, is in the manifest: constants, default values, inline functions, and which function a call leads to. These cases are not, and an update gets them wrong without a word. All but one are about compiled Java code: to find them, the build would have to compile that code once more against the new version and compare the result. We accept them because they are rare, and that would make every update build longer.

- Java code in a module without the plugin calls an `internal` function of another module, and leaves out an argument or would get another function now. For a constant this is no problem, because then the compiled class changes.
- A module without the plugin has a class with the same full name as one with the plugin. Android refuses to build such an app.
- A Java class extends a Kotlin class and already has a member with the name of one that the update adds.
- A Kotlin class extends a class of a library, and Java code calls an inherited function for which the update adds one that fits better.
