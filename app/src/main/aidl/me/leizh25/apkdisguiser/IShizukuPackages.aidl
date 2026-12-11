package me.leizh25.apkdisguiser;

import android.os.ParcelFileDescriptor;

interface IShizukuPackages {
    void uninstall(String packageName) = 0;
    void install(in ParcelFileDescriptor apk) = 1;
    void destroy() = 16777114;
}
