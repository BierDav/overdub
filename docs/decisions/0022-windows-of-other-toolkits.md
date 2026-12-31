# ADR 0022: The controls support window toolkits by themselves

- **Status:** accepted
- **Date:** 2026-12-31

## Context

On the desktop the controls are in a window of their own next to the app. They took the app's window from AWT. Nucleus opens windows without AWT, and AWT must not start next to it on macOS. There the controls fell back to the bar inside the app, which moves the content.

Three ways were possible: a public interface that apps or toolkits implement, a module of its own for Nucleus, or support inside `overdub-dev-ui`.

## Decision

- `overdub-dev-ui` supports Nucleus itself. It is compiled against Nucleus but does not depend on it, and uses it only if the app has it. An app adds nothing, and an app without Nucleus gets nothing.
- Inside, `WindowHost` is all that a toolkit has to do: say whether the composition is in one of its windows, and open one for the bubble. AWT is one of them. Placement, size, keys and content are the same for all.
- `WindowHost` stays internal until a toolkit needs it that we do not support ourselves. A public interface could not change any more.
- The bubble belongs to the app's window, so it is above that one but not above other apps. Nucleus does this only for its own dialogs and has no public function for it. We call the internal one from Java, where the compiler checks it. If another version of Nucleus does not have it, the bubble is above all windows while the app has the keyboard.

## Consequences

- An update of Nucleus can break the bubble without a change in the app. The version we compile against is in the version catalog, and a test opens real windows with it.
- On native Wayland an app cannot place its windows. There the bar stays inside the app.
- Nucleus does not say when an app hides its window. The bubble stays then, unlike with AWT.
