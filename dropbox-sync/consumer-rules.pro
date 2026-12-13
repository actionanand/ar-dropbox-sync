-keep,allowoptimization class com.actionanand.ar.dropboxsync.DropboxSyncWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# WorkManager's Room database is instantiated by its no-argument constructor via reflection.
-keep,allowoptimization class androidx.work.impl.WorkDatabase_Impl {
    public <init>();
}
