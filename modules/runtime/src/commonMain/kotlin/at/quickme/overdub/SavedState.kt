package at.quickme.overdub

/** An entry of an enum of an update. On Android it can be saved like one of `java.lang.Enum`. */
internal expect fun newEntry(c: ICls, m: Module): IO

/**
 * Android keeps what `rememberSaveable` and the like have saved when it ends an app in the
 * background, and gives it to the next process. If that runs another version, an object can be of a
 * class that it knows only in another way, such as an entry of an enum that one of the two updates
 * has changed. Android itself drops all of that when it installs a new version of an app.
 *
 * @param version the same for all updates that have such classes in the same way, empty for the
 *   shipped app and for an update without one
 */
internal expect fun dropStateOfOtherVersions(version: String)
