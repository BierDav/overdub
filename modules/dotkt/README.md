# Overdub for DotKt

Experimental support for a single DotKt application targeting .NET 10. The SDK version is pinned to 0.9.42 in [global.json](global.json).

## Build and test

Run these commands from the repository root with JDK 21, Python 3 and the .NET 10 SDK on your path.

```sh
./gradlew :overdub-compiler:jar :overdub-cli:installDist
cd modules/dotkt
dotnet run --project tests/platform/PlatformTests.csproj
dotnet pack runtime/Overdub.csproj -c Debug -p:PackageVersion=0.1.0-dev.1 -o ../../build/dotkt/feed
OVERDUB_CHECK_JIT=1 python3 tests/integration.py
```

The last command uses CoreCLR diagnostics. Omit the environment variable on hosts without those diagnostics. The test builds an app, a patch and a reference app, then serves a signed patch over loopback HTTP. Each execution mode gets a separate storage directory.

## Use the local package

Copy [global.json](global.json) and the package sources in [NuGet.Config](NuGet.Config) into your project setup. Add the absolute path of the local feed from the pack command to your NuGet sources. Add the following to the executable project using DotKt.Sdk.

```xml
<PropertyGroup>
  <OverdubMode Condition="'$(OverdubMode)' == ''">host</OverdubMode>
</PropertyGroup>
<ItemGroup>
  <PackageReference Include="Overdub.DotKt" Version="0.1.0-dev.1" />
</ItemGroup>
```

Generate a key with the [Overdub CLI](../../README.md#bring-it-to-the-app). Keep the private key outside your app. Use the printed public key and a writable application data directory at startup.

```kotlin
import at.quickme.overdub.Updates
import at.quickme.overdub.dotkt.Host

fun startUpdates(directory: String, publicKey: String) {
    Updates.start(directory, publicKey, Host)
}
```

Call `Updates.worked()` after startup succeeds. Call `Updates.download(server)` on a background thread with your HTTPS endpoint. A downloaded update takes effect at the next start.

Build with `dotnet build -c Release` and preserve the shipped binaries and the manifest in `overdub/net10.0/Release/`. After editing the Kotlin source, run `dotnet build -c Release -p:OverdubMode=patch` in a separate checkout with that manifest. Publish the resulting `update.ovd` with `overdub publish`. The patch build also emits an assembly. Keep shipping the original host assembly. Use `OverdubDirectory` to select a different release directory. Archive each release separately because a new host build writes a new manifest.

## Execution and limits

The CLR checks both `RuntimeFeature.IsDynamicCodeSupported` and `RuntimeFeature.IsDynamicCodeCompiled`. Eligible functions entered from native code compile on first use. The current subset covers primitive register moves, integer constants, addition, subtraction and multiplication for Int and Long, immediate Int addition and primitive returns. The compiler limits input to 1,024 words. Other functions use the shared interpreter. To force interpreter mode, call `System.AppContext.SetSwitch("Overdub.DisableJit", true)` before startup.

The host offers calls already used by the app and a small collection and exception API. Add individual declarations with an item such as `<OverdubApi Include="kotlin.collections/first" />` before building the host. Direct backing field access through generic star projections is unavailable. Reflection on interpreted classes and callable references is limited. Compose, multi-module updates, NativeAOT and Tizen remain unverified. Use MSBuild for patch creation and the CLI for signing and publishing.
