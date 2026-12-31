# ADR 0020: Format 6 drops dead objects, keeps `@Volatile` and names lines

- **Status:** accepted
- **Date:** 2026-12-31

## Context

Three ways in which an update did not behave like a native build need something that format 5 could not say.

**Memory.** The registers of an interpreted function kept every object until it returned. Native code lets go of an object after its last use. A screen that waits in `delay` or `collect` for as long as the app runs held whatever its function had touched before, such as a decoded image.

**`@Volatile`.** The interpreter keeps the fields of a class that exists only in an update in ordinary arrays. The annotation had no effect there, and the build did not say so. The same happened if an update added it to a field of the app.

**Crash reports.** A crash in an update named the interpreted functions, without a file or a line. The stack trace only showed the interpreter.

A format costs users something: an app reads only its own, so a new one needs a new store build. That is why the three come together.

## Decision

**The compiler says what is dead, not the interpreter.** It knows which registers are still read, also behind loops and exceptions. `CLR first count` clears a range of registers in front of a call that can suspend and in front of a loop. The arguments of a call that can suspend move out of the frame. Everywhere else, objects stay until their register is used again: a function without a loop or suspension is over soon, and looking after it would cost time in every call.

We also thought of clearing registers in the interpreter after each instruction, which needs the same knowledge at run time, and of weak references, which would change what a program does.

**A `@Volatile` property of an update is in a cell of its own.** The class lists these fields, a new object gets a cell for each, and four instructions read and write what is inside. Kotlin's own `@Volatile` is on the two fields of the cell, so the meaning is exactly that of the platform. Other fields cost nothing. If an update adds or removes the annotation on a field of the app, the field moves to the update like one whose type has changed.

**Each function has its lines, each update the files.** A function lists where the line changes, as pairs of small differences. The files and the first lines are in a section of their own behind the content, so a universal update stays the same for functions that only moved. An update without names (`names=false`) and hot reload leave all of it out. `Overdub.describeFailure` and the crash reports of the [deployment server](0010-optional-deployment-server.md) show `shop/total (Cart.kt:12)`. The code of an inline function counts as the line of its call, because it may come from another file.

## Consequences

- An app that was built with format 5 needs a new store build before it can get updates from this version.
- The table that says what each instruction reads and writes (`Liveness.kt`) has to know every opcode. An unknown one ends the build. So does a register that is read after its object was given away.
- A local variable in the debugger, or a `WeakReference` in a test, can lose its object earlier than before. That is what native code does.
- Lines cost space, see the [benchmarks](../benchmarks.md#size-of-an-update).
- `AtomicReferenceFieldUpdater` and `VarHandle` look for a field of a Java class. A class that exists only in an update has none, so an update that asks for it is refused. For a field that an update adds to a class of the app they throw, as the Java class does not have it. The atomic classes work.
