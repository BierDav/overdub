package at.quickme.overdub

/**
 * Marks the constructor that Overdub adds to the classes of the app: it calls the super constructor
 * and nothing else, so that a patch can fill the object itself. Nobody creates one of these.
 */
@OverdubCompilerApi class OverdubCreated private constructor()
