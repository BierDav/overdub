# What the generated entry points cost

An update can call library functions the original app never used. The store build generates small functions called thunks to make those calls, grouped into dispatchers. The [library packages](decisions/0003-packages-instead-of-a-function-list.md) determine which calls are available.

On the JVM and Android, [the compiler](../modules/compiler/src/main/kotlin/at/quickme/overdub/compiler/host/Thunks.kt) now generates the equivalent of `value!! as T` for ordinary non-null object arguments. Kotlin can then use one standard null check. Previously it loaded a string naming `T` at each check and stored a message for each distinct type in the class. The cast still rejects a value of the wrong type. A null in a required slot still throws `NullPointerException`, but its message no longer names the type.

This happens automatically in new store builds. Nullable arguments, special casts for functions and mutable collections, and Kotlin/Native keep their previous behavior. No entry points are removed. Overdub still checks [the toolchain and build ID](decisions/0006-releases-are-kept-on-purpose.md). Build updates for a shipped app with its original toolchain and kept manifest.

## Counter on the JVM

We compared [the counter](../samples/counter) at `13ddc10` with the same sample after changing the thunks. Both builds used Kotlin 2.5.0 and JDK 21 on macOS arm64, with the sample's default embedded inventory.

| All 116 application classes | Before | After | Saved |
| --- | ---: | ---: | ---: |
| Class files, bytes | 3,335,943 | 3,117,483 | 218,460 (6.5%) |
| ZIP, bytes | 1,012,885 | 984,614 | 28,271 (2.8%) |

Both manifests had the same 20,624 entry points and 48 bridge members, including their numbers. The counts include entries private to the module. The sizes exclude dependency JARs, resources and the JVM.

Run this in the repository root on each revision. ZIP size can vary slightly with the toolchain fingerprint, the checkout’s dev key and the zlib version.

```sh
./gradlew -p samples/counter compileKotlinDesktop
python3 - <<'PY'
from io import BytesIO
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

build = Path("samples/counter/build")
root = build / "classes/kotlin/desktop/main"
classes = sorted(root.rglob("*.class"))
archive = BytesIO()
with ZipFile(archive, "w", compression=ZIP_DEFLATED, compresslevel=6) as out:
    for file in classes:
        out.write(file, file.relative_to(root))
print(len(classes), "classes,", sum(f.stat().st_size for f in classes), "bytes")
print(len(archive.getvalue()), "bytes zipped")
manifest = build / "overdub/installed/desktop.manifest"
entries = [line for line in manifest.read_text().splitlines() if line.startswith(("N\t", "n\t", "B\t"))]
(build / "counter-entries.txt").write_text("\n".join(entries))
PY
```

Save the first copy of `samples/counter/build/counter-entries.txt` and compare it with the second using `diff`. The build ID and the toolchain fingerprint change when the compiler changes.

## Counter on Android

The same comparison used the sample's unsigned release APK with an [external inventory](decisions/0016-link-for-the-installed-build.md) in both builds. The sample includes the development libraries and has shrinking disabled. A production build with R8 can give different results.

| Bytes | Before | After | Saved |
| --- | ---: | ---: | ---: |
| Both DEX files, uncompressed | 22,609,640 | 22,463,720 | 145,920 |
| Both DEX files, compressed | 7,499,321 | 7,443,733 | 55,588 |
| Whole APK | 72,199,828 | 72,150,676 | 49,152 |

All 19,554 entry points and 48 bridge members kept their numbers in `android.manifest`. APK alignment and the bundled baseline profile also affect the final file size.

```sh
./gradlew -p samples/counter :androidApp:assembleRelease -Poverdub.embedInventory=false
python3 - <<'PY'
from pathlib import Path
from zipfile import ZipFile

apk = Path("samples/counter/androidApp/build/outputs/apk/release/androidApp-release-unsigned.apk")
with ZipFile(apk) as archive:
    dex = [entry for entry in archive.infolist() if entry.filename.endswith(".dex")]
    print(sum(entry.file_size for entry in dex), "bytes of DEX")
    print(sum(entry.compress_size for entry in dex), "compressed bytes of DEX")
print(apk.stat().st_size, "bytes in the APK")
PY
```
