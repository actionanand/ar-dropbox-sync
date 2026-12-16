package com.actionanand.ar.dropboxsync.sample;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Runs in the standalone test APK process, where the target app's runtime is unavailable. */
public class ManualBackupTestProvider extends ContentProvider {
    @Override public boolean onCreate() {
        return true;
    }

    @Override public Bundle call(String method, String targetPackage, Bundle extras) {
        Context context = getContext();
        Uri uri = Uri.parse("content://com.actionanand.ar.dropboxsync.sample.test.documents/private");
        if ("grant".equals(method)) {
            context.grantUriPermission(targetPackage, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } else if ("revoke".equals(method)) {
            context.revokeUriPermission(targetPackage, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } else {
            throw new IllegalArgumentException("Unexpected provider call");
        }
        return null;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if ("read-only".equals(name) && !"r".equals(mode)) {
            throw new SecurityException("Write access denied");
        }
        if (!"private".equals(name) && !"read-only".equals(name)
                && !"readable".equals(name) && !"writable".equals(name)) {
            throw new FileNotFoundException();
        }
        File file = new File(getContext().getCacheDir(), "document-" + name);
        if ("r".equals(mode)) {
            if (!"writable".equals(name)) {
                try (FileOutputStream output = new FileOutputStream(file)) {
                    output.write("[\"A synthetic note\"]".getBytes(StandardCharsets.UTF_8));
                } catch (IOException failure) {
                    FileNotFoundException missing = new FileNotFoundException("Unable to prepare fixture");
                    missing.initCause(failure);
                    throw missing;
                }
            }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY
                | ParcelFileDescriptor.MODE_TRUNCATE | ParcelFileDescriptor.MODE_CREATE);
    }

    @Override public String getType(Uri uri) { return "application/octet-stream"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
