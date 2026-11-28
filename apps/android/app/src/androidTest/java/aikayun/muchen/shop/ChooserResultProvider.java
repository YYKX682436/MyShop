package aikayun.muchen.shop;

/** Standalone external test APK: no target-APK Kotlin runtime is available in this process. */
public final class ChooserResultProvider extends android.content.ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public String getType(android.net.Uri uri) { return "text/plain"; }
    @Override public android.database.Cursor query(android.net.Uri uri, String[] projection, String selection, String[] args, String order) {
        if ("/share".equals(uri.getPath())) {
            android.content.SharedPreferences prefs = getContext().getSharedPreferences("share-result", 0);
            android.database.MatrixCursor cursor = new android.database.MatrixCursor(new String[]{"hash","size","mime","at"});
            cursor.addRow(new Object[]{prefs.getString("hash",null),prefs.getInt("size",0),prefs.getString("mime",null),prefs.getLong("at",0)});
            return cursor;
        }
        if (!"/selected".equals(uri.getPath())) throw new IllegalArgumentException();
        android.database.MatrixCursor cursor = new android.database.MatrixCursor(new String[]{"_display_name","_size"});
        cursor.addRow(new Object[]{"p3-controlled.txt",16}); return cursor;
    }
    @Override public android.os.ParcelFileDescriptor openFile(android.net.Uri uri, String mode) throws java.io.FileNotFoundException {
        if (!"/selected".equals(uri.getPath()) || !"r".equals(mode)) throw new java.io.FileNotFoundException();
        try {
            android.os.ParcelFileDescriptor[] pipe = android.os.ParcelFileDescriptor.createPipe();
            new Thread(() -> { try (java.io.OutputStream output = new android.os.ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                output.write("controlled bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (java.io.IOException ignored) { } }).start();
            return pipe[0];
        } catch (java.io.IOException error) { throw new java.io.FileNotFoundException(error.getMessage()); }
    }
    @Override public android.net.Uri insert(android.net.Uri uri, android.content.ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(android.net.Uri uri, android.content.ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int delete(android.net.Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
