# ADR 0011: Modules are compiled apart and linked in the build

- **Status:** accepted
- **Date:** 2026-12-24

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
- The ID of the app's build contains the IDs of all its modules. The module that starts the app has the list of libraries ([ADR 0006](0006-releases-are-kept-on-purpose.md)) for all of them, and a module with the plugin is not in it. That module has its own Java sources and resources in its manifest and compares them itself.
- If a module cannot be updated, its part file contains the reasons instead of code. The last step collects them, so `refused.txt` has those of all modules, each with the name of its module.

What a module without the plugin contains cannot change, also if it uses one that has it. So an update is refused if such a module would keep an old constant, default value or inline function.

## Rejected

- **Compile the sources of all modules together, once more.** One compilation sees everything, and nothing would have to be linked. But it would not be the same program: `internal` functions of other modules become visible and can win against the public one that the app really calls. Two modules can have an internal function with the same name. Modules have their own compiler arguments, plugins and libraries, and Compose decides differently about classes of its own module. Every one of these would make an update that is wrong without a word. It would also compile the whole app twice for every store build and every reload.
- **One update file or section for each module, put together on the device.** Then the device would find out that something does not fit. We refuse in the build, never on the device.
- **Share the code of the compiler between modules.** For machine code Kotlin has files with the code of a module, for the JVM and Android it does not.

## Consequences

- A change in one module compiles all modules that use it once more. Gradle does that for parts that do not depend on each other at the same time.
- Entry points for the libraries that every app gets are only in the module that starts the app. Another module adds those for packages that it uses and that no module below it has yet. So three modules are as large as one: the APK of a small app has 3.5 MB both ways, and the start takes the same time ([Benchmarks](../benchmarks.md#what-overdub-adds-to-the-app)).
- Two modules with the same public function in the same package are allowed, but a third one that calls it cannot be updated.
- An update calls the inline functions of other modules, it does not copy them. For lambdas that suspend, the module of the function adds a second version of it. With a `reified` type there is nothing to call. So if such a function has changed and another module calls it, the update is refused.
- Updates of releases that were made before a module got the plugin stay refused. That module has no entry points in the installed app.
