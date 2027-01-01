# Java serialization looks for these by name. Android saves the state of an app with it.
-keepclassmembers class * implements at.quickme.overdub.IObj { java.lang.Object writeReplace(); }
-keepclassmembers class at.quickme.overdub.SavedEntry {
    static final long serialVersionUID;
    java.lang.Object readResolve();
}
