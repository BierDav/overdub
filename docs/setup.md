# Set up a Kotlin Multiplatform app

Use a CLI and Gradle plugin from the same build. For a prerelease, [add the unpacked Maven repository](../README.md#use-it-in-an-app) to both repository lists first. If you build Overdub yourself, `./gradlew releaseFiles :overdub-cli:installDist` writes the repository to `build/static-repository` and the executable to `modules/cli/build/install/overdub/bin/overdub`.

Run these commands in a Gradle project you trust. Both run the project's Gradle configuration, even for a preview. Neither compiles or starts the app. Use `--project path` if you are elsewhere.

```sh
overdub init --dry-run --release 1.4.0
overdub init --release 1.4.0
overdub doctor
```

## What changes

Gradle reports the actual Kotlin Multiplatform modules, including plugins applied through a version catalog. If there are several, choose the module that starts the app with `--module :shared`. An existing single app with a release is selected automatically.

- `--dry-run` prints the proposed build script. Review it locally because it includes the existing contents.
- `init` adds the Overdub plugin to a simple `plugins { }` block in the module's Kotlin build script and appends the release setting. A new app defaults to `1.0.0`. Use the version you will ship. A repeat run keeps an existing release. To change it, edit the build script.
- Gradle checks the result. If configuration fails, the CLI restores the original file unless it has changed in the meantime. For Groovy, extra braces inside the plugins block (even in a comment) or modules outside the project, follow the [manual setup](../README.md#use-it-in-an-app).
- Apply the plugin without a release to [other modules](../README.md#use-it-in-an-app) that you want to update together. The CLI leaves other modules, repositories, signing keys and application code alone.

## What the checks mean

`doctor` shows Java, the selected Kotlin compiler, named targets, the Compose runtime version when declared directly in common code, and the plugin and release versions. It exits unsuccessfully when Gradle fails, no app declares a release, the CLI and plugin differ or an Overdub module uses an unsupported [compiler](kotlin-versions.md) or target.

A missing manifest is normal before the first release. **Release recorded** means at least one target has a manifest. Check `overdub/<release>/<target>.manifest` for each target you ship. The target list includes configured Apple targets even on Linux. Build them on a Mac.

For [hot reload](../README.md#hot-reload), add the development dependency to the debug build only, wrap your UI and launch the app. For [signed updates](../README.md#bring-it-to-the-app), create the keys, set `publicKeys` and `server`, and confirm startup in the app. Run `overdub release` for the build you ship, commit the manifests and try `overdub update --check` after an edit. Only that build can tell you whether the change fits.
