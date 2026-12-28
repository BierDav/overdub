#!/bin/sh
# Makes the APKs in this folder, which are only manifests: ANDROID_HOME=… ./make.sh
# The tests replace the rows of M and T by their own keys of the same length, see TrackTest.
set -eu
cd "$(dirname "$0")"
tools="$ANDROID_HOME/build-tools/37.0.0"
android="$ANDROID_HOME/platforms/android-37.0/android.jar"
main=$(printf 'M%.0s' $(seq 88))
track=$(printf 'T%.0s' $(seq 88))
work=$(mktemp -d)
trap 'rm -r "$work"' EXIT

# name, versionCode, application ID, server, mode, more attributes of the application
make() {
    cat > "$work/AndroidManifest.xml" <<XML
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$3"
    android:versionCode="$2" android:versionName="1.0-$1">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36" />
    <application android:hasCode="false" android:label="shop" $6>
        <meta-data android:name="at.quickme.overdub.apk.key" android:value="value:$main" />
        <meta-data android:name="at.quickme.overdub.apk.trackKey" android:value="value:$track" />
        <meta-data android:name="at.quickme.overdub.apk.server" android:value="value:$4" />
        <meta-data android:name="at.quickme.overdub.apk.mode" android:value="value:$5" />
        <meta-data android:name="at.quickme.overdub.apk.migrations"
            android:value="value:00000000000000aa,00000000000000bb" />
    </application>
</manifest>
XML
    "$tools/aapt2" link -o "$work/$1" --manifest "$work/AndroidManifest.xml" -I "$android"
    "$tools/zipalign" -f 4 "$work/$1" "$1.apk"
}

shop=at.quickme.shop
server=https://overdub.test/shop
make good 2000000000 $shop $server ASK ''
make higher 2000000001 $shop $server ASK ''
make debuggable 2000000000 $shop $server ASK 'android:debuggable="true"'
make package 2000000000 at.quickme.other $server ASK ''
make server 2000000000 $shop https://other.test/shop ASK ''
make shizuku 2000000000 $shop $server SHIZUKU ''
