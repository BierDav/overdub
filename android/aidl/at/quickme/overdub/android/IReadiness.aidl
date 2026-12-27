package at.quickme.overdub.android;

// Queried by the companion after verification and service startup, right before replacement.
interface IReadiness {
    boolean ready();
}
