#!/usr/bin/env python3
"""Compare every JVM dev update with the full compiler in a separate Gradle project."""

import hashlib
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# Another supported version, such as 2.4.21. That one always compiles the whole module.
KOTLIN = sys.argv[1] if len(sys.argv) > 1 else "2.5.0"
# What a build says that couldn't use its cache. Kotlin 2.4 has just compiled the module anyway.
WHOLE = "full module comparison" if KOTLIN == "2.5.0" else "reused full Kotlin compilation"
TASK = ":app:overdubUpdateJvm"
UPDATE = "app/build/overdub/dev/jvm/update.ovd"
CACHE = "core/build/overdub/incremental/jvm"
CORE = "core/src/commonMain/kotlin/"
UI = "ui/src/commonMain/kotlin/"
APP = "app/src/commonMain/kotlin/"
RESOURCE = "app/src/commonMain/composeResources/values/strings.xml"
BASE = {
    CORE + "Price.kt": """package shop
fun price(n: Int = 3): Int = n + 1
inline fun twice(n: Int): Int = n * 2
const val TAX = 4
fun more(): List<Int> = listOf(1)
fun nullable(): List<Int> = listOf(1)
fun option(n: Int) = "number"
fun option(n: Any?) = "anything"
sealed interface Category
class Food : Category
val extra: List<Int> get() = listOf(1)
fun items() = listOf(1)
""",
    CORE + "Known.kt": """package shop
import kotlin.contracts.*
@OptIn(ExperimentalContracts::class)
fun known(x: Any?) { contract { returns() implies (x is Int) } }
""",
    CORE + "Other.kt": """package shop
fun knownLabel(x: Any?): String { known(x); return option(x) }
fun total() = twice(price()) + TAX
fun initial() = 7
fun label(n: Int) = "number"
fun label(s: String) = "text"
fun same() = label(items().first())
val values get() = items()
fun valueLabel() = label(values.first())
interface First
interface Second
class Product : First
""",
    UI + "Card.kt": """package card
import shop.*
fun show() = total() + twice(price()) + TAX
fun title() = "title"
fun label() = "label"
@androidx.compose.runtime.Composable fun rememberLabel(): String = androidx.compose.runtime.remember { label() }
fun read() = initial()
fun other() = label(more().first())
fun optionLabel() = option(1)
fun knownCardLabel(x: Any?): String { known(x); return option(x) }
fun nullableLabel() = option(nullable().first())
fun extraLabel() = label(extra.first())
""",
    APP + "Screen.kt": """package client
import androidx.compose.runtime.*
import card.*
val top = read()
@Composable fun screen(): String {
    val count = remember { 1 }
    return title() + (show() + count + top)
}
""",
    # What hot reload makes again when a function behind it changes, without the function itself.
    APP + "Kept.kt": """package client
import androidx.compose.runtime.*
import card.*
@Composable fun keptHere(): String = remember { hint() }
@Composable fun keptFromAfar(): String = remember { label() }
@Composable fun Frame(content: @Composable () -> Unit) { content() }
@Composable fun Moved() { Frame { val text = remember { movedHint() }; SideEffect { println(text) } } }
""",
    # Functions without a group of their own: what they keep belongs to the caller.
    APP + "Caller.kt": """package client
import androidx.compose.runtime.*
import card.*
@Composable fun Near() { println(keptHere()) }
@Composable fun Far() { println(rememberLabel()) }
""",
    # Rows run again on their own, so the list does not have to be looked at again.
    APP + "Rows.kt": """package client
import androidx.compose.runtime.*
class Rows { fun item(row: @Composable () -> Unit) { println(row) } }
@Composable fun Rows(content: Rows.() -> Unit) { Rows().content() }
@Composable fun Listing() { Rows { item { Row() } } }
""",
    APP + "Row.kt": """package client
import androidx.compose.runtime.*
@Composable fun Row() { println("row") }
""",
    APP + "Hint.kt": 'package client\nfun hint() = "hint"\nfun movedHint() = "moved"\n',
    APP + "Badge.kt": 'package client\nfun badge() = "new"\n',
    RESOURCE: '<resources><string name="hello">Hello</string></resources>',
}


def generate(root, full):
    root.mkdir()
    settings = (ROOT / "benchmarks/settings.gradle.kts").read_text()
    settings = settings.replace('".."', f'"{ROOT.as_posix()}"')
    (root / "settings.gradle.kts").write_text(settings + '\ninclude(":core", ":ui", ":app")\n')
    (root / "gradle.properties").write_text(
        "org.gradle.jvmargs=-Xmx2g\norg.gradle.workers.max=2\norg.gradle.configuration-cache=true\n"
        "kotlin.jvm.enableIncrementalCompilationOfCommonSources=true\n"
        f"overdub.incremental={str(not full).lower()}\n"
    )
    (root / "build.gradle.kts").write_text("""
plugins {
    kotlin("multiplatform") version "KOTLIN" apply false
    kotlin("plugin.compose") version "KOTLIN" apply false
    id("org.jetbrains.compose") version "1.13.0" apply false
    id("at.quickme.overdub") apply false
}
""".replace("KOTLIN", KOTLIN))
    for module, previous in [("core", None), ("ui", "core"), ("app", "ui")]:
        directory = root / module
        directory.mkdir()
        compose = 'id("org.jetbrains.compose")' if module == "app" else ""
        release = 'overdub { release = "test" }' if module == "app" else ""
        dependency = f'api(project(":{previous}"))' if previous else ""
        resources = 'implementation("org.jetbrains.compose.components:components-resources:1.13.0")' if compose else ""
        (directory / "build.gradle.kts").write_text(f"""
plugins {{
    kotlin("multiplatform")
    kotlin("plugin.compose")
    {compose}
    id("at.quickme.overdub")
}}
{release}
kotlin {{
    jvm()
    sourceSets.commonMain.dependencies {{
        implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
        {resources}
        {dependency}
    }}
}}
""")


def gradle(root, *args, failure=False):
    result = subprocess.run([ROOT / "gradlew", "--console=plain", "--info", *args], cwd=root,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if (result.returncode != 0) != failure:
        raise AssertionError("\n".join(line for line in result.stdout.splitlines() if len(line) < 800)[-12000:])
    if failure:
        assert "Unresolved reference" in result.stdout, result.stdout[-2000:]
    return result.stdout


def exercise(directory):
    fast, full = directory / "incremental", directory / "reference"
    generate(fast, False)
    generate(full, True)
    roots = (fast, full)

    def put(path, text):
        for root in roots:
            file = root / path
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(text)

    def host(keep=False):
        for root in roots:
            gradle(root, ":app:overdubReleaseJvm" if keep else ":app:compileKotlinJvm")

    def check(label, failure=False, kept=False):
        print(label, flush=True)
        options = ["-Poverdub.mode=dev"]
        if kept:
            options.append("-Poverdub.dev.release=test")
        logs = [gradle(root, TASK, *options, failure=failure) for root in roots]
        if not failure:
            a, b = [(root / UPDATE).read_bytes() for root in roots]
            assert a == b, (label, hashlib.sha256(a).hexdigest(), hashlib.sha256(b).hexdigest())
        return logs[0]

    for path, body in BASE.items():
        put(path, body)
    host(keep=True)
    first = check("base")
    # Kotlin already saw all three modules. Running each frontend a second time can keep a
    # connected app waiting past the first edit, even when later saves take only seconds.
    assert "[overdub] full module comparison" not in first, "first build replayed Kotlin"
    assert first.count("[overdub] reused full Kotlin compilation") == 3
    price = CORE + "Price.kt"
    other = CORE + "Other.kt"
    card = UI + "Card.kt"
    screen = APP + "Screen.kt"
    badge = APP + "Badge.kt"

    def reports():
        """What both updates contain, by name."""
        a, b = [(root / UPDATE).with_name("report.txt").read_text() for root in roots]
        return "\n".join(line for line in a.splitlines() if line in b)

    def edit(path, before, after):
        assert before in BASE[path]
        put(path, BASE[path].replace(before, after))

    edit(price, "n + 1", "n + 2")
    log = check("body in lowest module")
    assert "[overdub] full module comparison" not in log
    for expected in ["Configuration cache entry reused", ":ui:compileKotlinJvm UP-TO-DATE",
                     ":app:compileKotlinJvm UP-TO-DATE",
                     *(["[overdub] comparing "] if KOTLIN == "2.5.0" else []),
                     "linked new parts without compiling the app"]:
        assert expected in log, expected
    edit(card, '"title"', '"new title"')
    check("keep previous edit while changing middle")
    edit(badge, '"new"', '"sale"')
    check("top module")
    edit(badge, '"new"', '"from top: " + top')
    check("introduce a reference to another file")
    edit(badge, '"new"', '"sale"')
    check("remove that reference")
    put(price, BASE[price])
    check("revert lowest only")
    for path in (card, badge):
        put(path, BASE[path])
    check("back to base")
    for label, path, before, after in [
        ("inferred return type", price, "items() = listOf(1)", 'items() = listOf("1")'),
        ("exported return type", price, "more(): List<Int> = listOf(1)", 'more(): List<String> = listOf("1")'),
        ("exported getter", price, "extra: List<Int> get() = listOf(1)", 'extra: List<String> get() = listOf("1")'),
        ("nullability", price, "nullable(): List<Int>", "nullable(): List<Int?>"),
        ("annotation", price, "fun option(n: Int)", '@Deprecated("old", level = DeprecationLevel.HIDDEN) fun option(n: Int)'),
        ("sealed subclass", price, "class Food : Category", "class Food : Category\nclass Drink : Category"),
        ("contract", CORE + "Known.kt", "x is Int", "x != null"),
        ("signature", price, "n: Int = 3", "n: Int = 3, extra: Int = 0"),
        ("default", price, "Int = 3", "Int = 9"),
        ("inline with local and downstream callers", price, "n * 2", "n * 3"),
        ("constant", price, "TAX = 4", "TAX = 8"),
        ("different call in a file using defaults and inline code", other, "twice(price())", "twice(price(4))"),
        ("supertype", other, "Product : First", "Product : Second"),
        ("remember", screen, "remember { 1 }", "remember { 1 } + remember { 2 }"),
        ("top-level value", screen, "top = read()", "top = read() + 1"),
        ("initializer through two modules", other, "initial() = 7", "initial() = 8"),
        ("resource", RESOURCE, "Hello", "Good morning"),
    ]:
        edit(path, before, after)
        check(label)
        put(path, BASE[path])
        check("revert " + label)

    # A remembered value keeps its place in the update, so that undoing the edit shows, too.
    hint = APP + "Hint.kt"
    for label, path, before in [("same module", hint, '"hint"'), ("another module", card, '"label"')]:
        for n, new in enumerate(('"b"', '"c"')):
            edit(path, before, new)
            log = check(f"remembered value, function in {label}, edit {n + 1}")
            # The first edit has to look at functions in files that did not change.
            if KOTLIN == "2.5.0":
                assert ("[overdub] full module comparison" in log) == (n == 0), (label, n)
            for name in ["keptHere", "Near"] if path == hint else ["keptFromAfar", "rememberLabel", "Far"]:
                assert name + "(" in reports(), name
        edit(screen, "count + top", "count + top + 1")
        check("edit next to it")
        put(screen, BASE[screen])
        put(path, BASE[path])
        check("undo")
        assert "keptHere" in reports()
    kept = APP + "Kept.kt"
    edit(kept, "remember { hint() }", "hint()")
    check("a caller is not needed any more")
    assert "Near(" not in reports()
    put(kept, BASE[kept])
    check("and needed again")
    for n, new in enumerate(('"b"', '"c"')):
        edit(APP + "Row.kt", '"row"', new)
        log = check(f"row of a list, edit {n + 1}")
        if KOTLIN == "2.5.0":
            assert "[overdub] full module comparison" not in log
    put(APP + "Row.kt", BASE[APP + "Row.kt"])
    edit(hint, '"hint"', '"lost"')
    shutil.rmtree(fast / "app/build/overdub/incremental")
    assert WHOLE in check("remembered value after a lost cache")
    edit(hint, '"moved"', '"b"')
    check("remembered value in moved content")
    edit(card, '"title"', '"t"')
    check("edit next to moved content")
    for path in (hint, card):
        put(path, BASE[path])
    check("undo in moved content")

    added = UI + "Added.kt"
    put(added, "package card\nfun added() = 42")
    check("new file")
    for label, dest in [("rename", UI + "Other.kt"), ("move", UI + "elsewhere/Other.kt")]:
        for root in roots:
            (root / dest).parent.mkdir(parents=True, exist_ok=True)
            (root / added).rename(root / dest)
        added = dest
        check(label)
    for root in roots:
        (root / added).unlink()
    check("delete")
    edit(price, "n + 1", "doesNotCompile()")
    check("failed build", failure=True)
    edit(price, "n + 1", "n + 5")
    check("repair")
    for name in ("index", "part", None):
        cache = fast / CACHE
        if name:
            (cache / name).write_bytes(b"broken")
        else:
            shutil.rmtree(cache)
        edit(price, "n + 1", "n + " + str({None: 8, "part": 7, "index": 6}[name]))
        assert WHOLE in check(f"missing or corrupt cache {name}")
    host()
    check("new installed base")
    check("old kept release", kept=True)
    edit(price, "n + 1", "n + 9")
    check("edit against kept release", kept=True)
    put(price, BASE[price])
    check("edit against new base")
    print("Every update matched byte for byte.")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="overdub-comparison-") as work:
        exercise(Path(work).resolve())
