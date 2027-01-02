package dev.translate.installer.privileged;

import android.os.ParcelFileDescriptor;

// Only the Fate Café process opens files in its internal storage.
interface IVoiceBackups {
    String originalHash(String name, long size, String installedHash);
    int save(String name, long size, String installedHash, String originalHash,
             in ParcelFileDescriptor source);
    ParcelFileDescriptor open(String name, long size, String installedHash, String originalHash);
}
