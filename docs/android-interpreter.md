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

Android ART has different compilation and dispatch costs. Device timing
remains unmeasured. Three pairs on a shared machine give an estimate for
this tight loop. They say little about UI frame times, other loop shapes
or whole-app speed.

## Repeat the comparison

From the repository root with JDK 21, Python 3 and the desktop libraries for
Skiko installed, build the previous runtime in a temporary directory. Build
one store app and one update using the existing [benchmark](benchmarks.md)
and put the selected runtime first on the classpath for each fresh JVM.

```sh
out=$(mktemp -d)
git archive 13ddc10 | tar -x -C "$out"
(cd "$out" && ./gradlew :overdub-runtime:jvmJar)
cp "$out"/modules/runtime/build/libs/overdub-runtime-jvm-*.jar "$out/before.jar"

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
cp ../modules/runtime/build/libs/overdub-runtime-jvm-*.jar "$out/after.jar"
for version in before after before after before after; do
    echo "$version"
    java -Xms256m -Xmx256m -Djava.awt.headless=true \
        -cp "$out/$version.jar:build/apps/store:$(cat build/classpath.txt)" \
        MainKt speed build/apps/everything.ovd
done
```
