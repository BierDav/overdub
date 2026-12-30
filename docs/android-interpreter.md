# Inclusive range loops in the Android interpreter

[`work.arithmetic`](../benchmarks/src/commonMain/kotlin/work/Work.kt) runs 200,000
iterations of an integer calculation. The compiler emits the same four
instructions on nearly every trip around its loop. In the generated update
the interpreter visits these word offsets in order.

| Offset | Instruction | Effect |
| --- | --- | --- |
| 41 | `JEQ 1 2 51` | Exit when the counter equals the inclusive end. |
| 45 | `LADD 1 1 3` | Add the step to the counter. |
| 49 | `JMP 16` | Go back to the loop head. |
| 16 | `MOVP 4 1` | Copy the counter to the loop variable. |

[Interp](../modules/runtime/src/commonMain/kotlin/at/quickme/overdub/Interp.kt)
now executes that sequence in one dispatch. That saves 599,997 trips through
the instruction switch per call. The bytecode stays intact, including every
jump target. Android runs the same Kotlin code as the other targets. No DEX
is generated at runtime.

The equality check still happens first, so a range ending at `Long.MAX_VALUE`
or descending to `Long.MIN_VALUE` stops before the step would overflow.
The interpreter reads each instruction's operands in execution order, even
if the registers overlap. Without the adjacent add and jump, a failed equality
test falls through as usual. A jump to anything besides a primitive copy
resumes ordinary dispatch at its target. This also covers matching sequences
outside the [compiler's range loops](../modules/compiler/src/main/kotlin/at/quickme/overdub/compiler/codegen/FnFlow.kt).

## Measurement

On 2026-12-30 the median time for the arithmetic loop fell **23%**, from
11.01 ms to 8.46 ms. The recursive `calls` workload has no range loop and
serves as a control. Each cell below gives the three process medians in
run order, in milliseconds.

| Interpreted workload | Before (13ddc10) | With grouped dispatch |
| --- | --- | --- |
| `arithmetic` | 11.012, 10.766, 11.050 | 9.002, 8.460, 8.324 |
| `calls` | 7.131, 7.458, 7.285 | 7.275, 7.482, 7.175 |

This measures the shared interpreter on Linux x86-64, OpenJDK HotSpot
21.0.13.1, Kotlin 2.5.0, Ryzen 5 4500U, six cores, load 1.9 to 2.5 at
process launch. [Speed.kt](../benchmarks/src/commonMain/kotlin/Speed.kt)
warms each workload for one second, then reports the best and middle of
31 samples of at least 30 ms each. The table uses the `middle` time, then
compares the median across processes.

### Pixel 11 Pro, Android 17

On 2026-12-30 a separate ART microbenchmark summed the integers from 1 to
50,000. The median of the 12 batch medians fell from **2,530 to 1,473 µs**
(42%). This measures a tight loop dominated by dispatch. It does not predict
UI frame times or whole-app speed.

| App process | Before, µs | Grouped dispatch, µs |
| --- | --- | --- |
| 1 | 1956, 2537, 2553, 2523 | 1464, 1482, 1614, 1621 |
| 2 | 3202, 4399, 4641, 2551 | 1355, 2285, 2160, 1692 |
| 3 | 1942, 1930, 1923, 1928 | 1220, 1228, 1220, 1226 |

Both runtimes were compiled with Kotlin 2.5.0 to isolate the interpreter
change. One test APK contained both, with the old runtime in a separate
package, compiled by D8 9.6.3 in release mode. Each process ran four pairs
of batches, alternating which runtime went first. Each batch warmed up for
30 calls and timed 31 calls to `Interp.invokeA` on a worker thread. Every
call had to return 1,250,025,000. The second process had more timing variation.

To repeat the loop, link this function with five primitive registers and one
Int parameter in register 0. Return an Int. The numbers are word offsets.

```text
 0  LDI  1 1
 3  LDI  2 1
 6  LDI  3 0
 9  MOVP 4 1
12  ADD  3 3 4
16  JEQ  1 0 26
20  LADD 1 1 2
24  JMP  9
26  RTP  3
```

## Repeat the desktop comparison

From the repository root with JDK 21, Python 3 and the desktop libraries for
Skiko installed, build the previous runtime in a temporary directory. Build
one store app and one update using the existing [benchmark](benchmarks.md)
and put the selected runtime first on the classpath for each fresh JVM.

```sh
out=$(mktemp -d)
git archive 13ddc10 | tar -x -C "$out"
(cd "$out" && ./gradlew :overdub-runtime:jvmJar)
cp "$out"/modules/runtime/build/libs/overdub-runtime-jvm-0.1.0-SNAPSHOT.jar "$out/before.jar"

cd benchmarks
python3 - <<'PY'
import run
import shutil
run.write_app(1)
target = run.Target(False)
target.build()
target.keep("store")
update, _ = target.update("-Pinterpret=^(work|app)[./]")
shutil.copy(update, run.BUILD / "apps/everything.ovd")
PY
cp ../modules/runtime/build/libs/overdub-runtime-jvm-0.1.0-SNAPSHOT.jar "$out/after.jar"
for version in before after before after before after; do
    echo "$version"
    java -Xms256m -Xmx256m -Djava.awt.headless=true \
        -cp "$out/$version.jar:build/apps/store:$(cat build/classpath.txt)" \
        MainKt speed build/apps/everything.ovd
done
```
