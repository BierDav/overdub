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

## Hot reload: from saving a file to the new picture

Middle of all changes, with the fastest and the slowest:

| Where | App | Seconds | Load |
| --- | --- | --- | --- |
| iPhone over Wi-Fi, built on the laptop | `samples/counter` | 1.7 (1.3 to 3.7) | 63 to 72 |
| iPhone over Wi-Fi, built on the mini | one with [native views](proposals/hot-reload.md#native-views-on-ios) | 1.2 (0.7 to 1.8) | 5 to 50 |
| desktop, mini | 1 screen | 0.57 | 13 |
| desktop, mini | 100 screens | 4.5 (3.9 to 7.3) | 16 |

Almost all of it is the Kotlin compiler, which looks at the whole module every time. On the iPhone, sending the update and drawing the new picture took 0.06 to 0.25 seconds. Gradle notices a saved file after about 0.1 seconds.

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
| `Updates.start` without an update | 0.9 | 0.4 to 0.5 | 0.4 | 13 |
| `Updates.start` with an update | 2.8 to 6.6 | 1.2 to 5.6 | 1.5 | 109 |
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

**Several modules do not make the app larger.** Every entry point is there only once: the app with three screens has 23,538 of them as one module and 23,535 as three. The start takes the same time, too: `Updates.start` without an update takes 75 ms with one module and 75 to 84 with three, on the desktop of a Linux computer (medians of 80 starts, load 9 to 14).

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
