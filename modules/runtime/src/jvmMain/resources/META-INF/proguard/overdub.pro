# Java serialization looks for these by name. Android saves the state of an app with it.
-keepclassmembers class * implements at.quickme.overdub.IObj { java.lang.Object writeReplace(); }
-keep class at.quickme.overdub.SavedEntry {
    java.lang.String type;
    java.lang.String name;
    static final long serialVersionUID;
    java.lang.Object readResolve();
}

# Android 9 delivers the activity callback after FragmentManager has restored its fragments.
-keepnames class androidx.fragment.app.FragmentActivity
-keepnames class androidx.fragment.app.FragmentManager
-keepnames class androidx.fragment.app.Fragment
-keepclassmembers class androidx.fragment.app.FragmentActivity {
    androidx.fragment.app.FragmentManager getSupportFragmentManager();
}
-keepclassmembers class androidx.fragment.app.FragmentManager {
    java.util.List getActiveFragments();
}
-keepclassmembers class androidx.fragment.app.Fragment {
    android.os.Bundle mSavedFragmentState;
    android.os.Bundle mSavedViewRegistryState;
    android.util.SparseArray mSavedViewState;
}
