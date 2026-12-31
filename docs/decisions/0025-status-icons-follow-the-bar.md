# ADR 0025: The status icons follow the bar, not the app

- **Status:** accepted
- **Date:** 2026-12-31

## Context

On a phone the bar of the controls is painted below the clock, the battery and the other status icons. The bar follows the theme of the system or `darkTheme`. The color of the icons stayed the one that the app sets for its own background. A light app in a dark system had black icons on a dark bar.

Neither system has a place for a second opinion. Android has one color per window, which the app sets whenever its theme changes. iOS asks one view controller of the app, usually a parent of the one with Compose.

Three ways were possible: the bar takes the theme that fits the icons, the app gets a callback or a parameter and sets the color itself, or the bar decides as long as it is below the icons.

## Decision

- Who paints below the icons decides their color. `darkTheme` says how dark the paint is, so there is no second parameter that could contradict it. An app adds nothing. A callback would need code in every app, on iOS also in Swift.
- This is so for `OverdubDevFrame` in portrait and for `OverdubDevBar`, and only while the bar is at the top of its window. Beside the rail in landscape most icons are over the app, so there the app decides.
- What the app sets meanwhile is not lost. It counts again when the bar leaves.
- Inside, `StatusIcons` is all that a system has to do: hold the icons and give them back. It stays internal, like `WindowHost` in [ADR 0022](0022-windows-of-other-toolkits.md).
- On Android we look before each frame whether the app has set another color. We use `WindowCompat` like the apps do. Before Android 15 it sets another flag than the system's own controller, and after one call of that controller the app's flag would have no effect any more.
- On iOS we replace `preferredStatusBarStyle` in the class of the controller that UIKit asks. It answers for this one controller while the bar holds the icons, and otherwise calls the original. The supported ways all need code in the app. This is only acceptable because the controls are never in a released app.

## Consequences

- On Android nobody can see that an app sets the color that the icons have already. If its theme changes to that of the bar and the phone is then rotated without a new activity, the icons keep the app's earlier color until the app sets it again.
- An app that hides the status bar, or shows a dialog or another controller above the bar, is not affected.
- On iOS we look for the controller once, when the bar takes the icons. If the app lets another one decide while the bar stays, that one sets the color.
