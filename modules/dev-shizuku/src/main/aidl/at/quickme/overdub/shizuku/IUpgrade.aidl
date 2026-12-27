package at.quickme.overdub.shizuku;

import android.os.ParcelFileDescriptor;

interface IUpgrade {
    boolean install(in ParcelFileDescriptor apk, long size, int user) = 1;
    void destroy() = 16777114;
}
