# Benchmarks

Later measurements cover [smaller JVM and Android builds](binary-size.md) and [the interpreter's range loop](android-interpreter.md).

How large updates are, how long they take, and how slow interpreted code is. Measured on 2026-12-24 with Kotlin 2.5.0 and Compose Multiplatform 1.13.

**Read the times as an order of magnitude.** Other builds ran on the same computers, so every table says how busy they were (*load*: the number of processes that wanted to run). Sizes do not depend on that.

| Name | What it is |
| --- | --- |
| iPhone | iPhone 15 with iOS 27.2.1, release build |
| Pixel | Pixel 11 Pro with Android 17, release build shrunk with R8 |
| mini | Mac mini, M4, 10 cores, 16 GB |
| laptop | MacBook Pro, 18 cores |

The test app is a shop made of screens with 180 lines each: 1 screen (180 lines), 20 (3,600) or 100 (18,000). `everything` is an update that replaces every function of the app.

## Size of an update

Desktop, 1 screen:

| Change | Bytes | Zipped |
| --- | --- | --- |
| logic of one function | 635 | 444 |
| a text on a screen | 2,300 | 1,400 |
| a new field in a data class | 5,100 | 2,500 |
| a new screen | 16,000 | 6,800 |
| everything, 1 screen | 15,000 | 6,500 |
| everything, 100 screens (8,202 functions) | 1,470,000 | 157,000 |

An update for the iPhone has about the same size: from 98 bytes for a function that returns another number to 20 KB for everything.

**The file and line of every call**, which [format 6](decisions/0020-format-6.md) added for crash reports, cost 2.4 to 2.6 % (3.6 to 4.0 % zipped). Measured on 2026-12-31 with archives that every phone can link, which always hold all functions that could differ:

| Change | Format 5 | Format 6 | Zipped | Zipped |
| --- | --- | --- | --- | --- |
| a text on a screen | 62,589 | 64,102 | 26,344 | 27,297 |
| a new field in a data class | 64,015 | 65,544 | 26,970 | 27,936 |
| a new screen | 87,977 | 90,250 | 31,084 | 32,210 |

## Hot reload: from saving a file to the new picture

Middle of all changes, with the fastest and the slowest:

| Where | App | Seconds | Load |
| --- | --- | --- | --- |
| iPhone over Wi-Fi, built on the laptop | `samples/counter` | 1.7 (1.3 to 3.7) | 63 to 72 |
| iPhone over Wi-Fi, built on the mini | one with [native views](proposals/hot-reload.md#native-views-on-ios) | 1.2 (0.7 to 1.8) | 5 to 50 |
| desktop, mini | 1 screen | 0.57 | 13 |
| desktop, mini | 100 screens | 4.5 (3.9 to 7.3) | 16 |

Those measurements used the original full comparison. Almost all the time went to the Kotlin compiler. On the iPhone, sending the update and drawing the new picture took 0.06 to 0.25 seconds. Gradle notices a saved file after about 0.1 seconds.

## JVM hot reload across three modules

On 2026-12-30 the shared M4 Mac mini (10 cores, 16 GB, JDK 21) built 778 copies of the Compose shop screen. The app (19,980 lines) uses `:ui` (50,040 lines), which uses `:ds` (70,020 lines). Each module has the plugin. Each save changes a string inside a composable in the first screen of that module. The edits accumulate, starting in `:ds`.

Seconds from starting a save to the modification time of `update.ovd`, with the one-minute system load at the save in parentheses. This includes Gradle noticing the edit and writing the complete update. It excludes transfer and rendering. The first run used `13ddc10` and the second used `0d8218b`. The builds shared the machine with other jobs and ran at different loads.

| Module | Build | Median | Save 1 | Save 2 | Save 3 | Save 4 | Save 5 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `:ds` | Full | 37.684 | 46.821 (15.82) | 37.473 (12.48) | 37.684 (8.15) | 37.170 (5.47) | 42.132 (4.49) |
| `:ds` | Incremental | 2.391 | 3.231 (11.08) | 2.566 (10.51) | 2.391 (10.07) | 2.253 (10.07) | 2.345 (9.74) |
| `:ui` | Full | 18.361 | 18.953 (5.49) | 18.080 (5.08) | 18.361 (4.32) | 19.099 (4.18) | 17.700 (4.13) |
| `:ui` | Incremental | 2.039 | 2.196 (9.74) | 1.765 (9.36) | 2.280 (9.36) | 2.029 (9.09) | 2.039 (9.09) |
| `:app` | Full | 3.445 | 3.338 (3.64) | 3.550 (3.43) | 3.592 (3.40) | 3.426 (3.36) | 3.445 (3.25) |
| `:app` | Incremental | 1.427 | 1.418 (8.69) | 1.425 (8.69) | 1.521 (8.47) | 1.747 (8.47) | 1.427 (8.11) |

The first development build took 79 seconds before and 109 seconds after. That build fills the cache and is excluded from the five saves. Kotlin skipped both modules above `:ds` on all five saves there. The first changed the set of affected functions, so `:ui` checked its inputs once. The remaining four skipped that check too. The app still has to read and link the parts and write its universal update.

A second run on the same machine after adding checks for inferred types and upstream declarations took 49 seconds for the first development build. Five saves in `:ds` took 3.009, 2.510, 2.366, 2.346 and 2.203 seconds (median 2.366, load 4.49 to 4.73). Kotlin skipped `:ui` and `:app` on all five. A separate run with `--info` showed that the first save compared 6 of 395 sources in `:ds`.

Run `python3 -B benchmarks/reload-chain.py` from the checkout. Add `--full` for the original comparison. Each run creates a temporary Gradle project, builds its installed version, then uses a continuous build with the configuration cache and the same 30 ms quiet period as `overdub dev`.

## Building an update

| Target | App | Seconds | Load |
| --- | --- | --- | --- |
| desktop, laptop | 1 screen | 1.4 to 3.3 | 16 |
| desktop, laptop | 100 screens | 13 to 15 | 56 to 65 |
| native, laptop | 1 screen | 4 to 9 | 24 to 103 |

## In the app

Milliseconds:

| | iPhone | Pixel | macOS, native | JVM, new process |
| --- | --- | --- | --- | --- |
| `OverdubApp.start` without an update | 0.9 | 0.4 to 0.5 | 0.4 | 13 |
| `OverdubApp.start` with an update | 2.8 to 6.6 | 1.2 to 5.6 | 1.5 | 109 |
| check the signature, read and install | 0.4 to 0.7 | | under 1 | 47 to 66 |
| `Updates.accept` | | 0.2 to 1.4 | | |
| download from the same computer | | | 17 | 106 |

On the JVM nearly all of it is loading the classes for cryptography for the first time. An app usually has them already.

## Interpreted code

Best time in microseconds. *Store build* is machine code with Overdub's check at the start of every function, *interpreted* is the same code from an update.

| | iPhone: store build | interpreted | | JVM: without Overdub | store build | interpreted | |
| --- | --- | --- | --- | --- | --- | --- | --- |
| a function that only calls itself | 351 | 6,603 | **19 ×** | 65 | 80 | 3,099 | **39 ×** |
| arithmetic in loops | 289 | 3,948 | **14 ×** | 156 | 157 | 2,679 | **17 ×** |
| lists with lambdas | 215 | 1,263 | **5.9 ×** | 43 | 40 | 611 | **15 ×** |
| building texts | 266 | 509 | **1.9 ×** | 29 | 28 | 298 | **11 ×** |
| 100 rows in Compose, first time | 213 | 294 | **1.4 ×** | 47 | 47 | 133 | **2.8 ×** |
| 100 rows in Compose, again | 151 | 221 | **1.5 ×** | 32 | 30 | 106 | **3.5 ×** |
| a whole new screen, layout and drawing | 9,799 | 9,910 | **1.0 ×** | 13,343 | 12,625 | 25,692 | **2.0 ×** |
| the same screen after a change | – | – | – | 2,735 | 3,047 | 3,850 | **1.3 ×** |

The JVM is the one of the mini at a load of 4 to 7. A new screen is mostly work of Compose, which stays machine code. That is why a slow interpreter is hard to see in a UI and easy to see in a calculation.

**Format 6 did not make it slower.** It clears variables that nobody reads any more, so that the app can free their objects. Six runs of the old and the new version in turns, on the mini at a load of 14 to 37, had best times between 14 % less and 5 % more, which is within what two runs of the same version differ.

**The check costs** about 0.1 nanoseconds per call on the JVM and 2 as machine code. Only the function that does nothing but call itself notices: on macOS it takes 5 times as long as without Overdub.

## What Overdub adds to the app

| | Without | With |
| --- | --- | --- |
| iPhone, program | 21.5 MB | 42.7 MB |
| iPhone, program, zipped | 7.6 MB | 14.5 MB |
| Android, APK of `samples/counter`, shrunk with R8 | 0.9 MB | 2.3 MB |
| desktop, zipped classes, 1 screen | 0.1 MB | 0.9 MB |
| desktop, zipped classes, 100 screens | 3.6 MB | 4.8 MB |
| Android, APK of an app with 3 screens in one module, shrunk with R8 | 1.2 MB | 3.5 MB |
| the same app as three modules with the plugin | 1.2 MB | 3.5 MB |
| desktop, zipped classes, 3 screens in one module | 0.12 MB | 0.95 MB |
| the same app as three modules with the plugin | 0.12 MB | 1.00 MB |
| time to compile everything, desktop, 1 screen | 1.7 s | 5.5 s |
| time to compile everything, desktop, 100 screens | 10 s | 15 s |
| time to link the release for macOS | 96 s | 284 s |

These are the entry points for functions of libraries that an update may want to call. The test app uses Material 3, and an app with fewer libraries gets fewer of them.

**Several modules do not make the app larger.** Every entry point is there only once: the app with three screens has 23,538 of them as one module and 23,535 as three. The start takes the same time, too: `OverdubApp.start` without an update takes 75 ms with one module and 75 to 84 with three, on the desktop of a Linux computer (medians of 80 starts, load 9 to 14).

## Repeat it

```sh
cd benchmarks
python3 run.py speed --native      # the interpreter; without --native on the JVM
python3 run.py updates --screens 100
python3 run.py start
python3 run.py reload
python3 run.py builds
python3 run.py iphone --phone <UDID> --identity <name> --profile <file>
```

`python3 run.py --help` explains the options. The hot reload of the iPhone was measured with the log of `overdub dev --verbose`, which says how long the app took to show a change.

## Not measured

- Interpreted screens and full workloads on Android. A [range loop](android-interpreter.md) has since been timed on ART.
- The last row of the table on the iPhone. iOS ends the app at this point every time, and we do not know why yet. On a Mac, as machine code, it is 2,328 and 3,812, or 1.6 ×.
- A download over a mobile network. For the usual update, the time to reach the server counts more than its size.
- Battery and memory.
- An app with several hundred thousand lines.
