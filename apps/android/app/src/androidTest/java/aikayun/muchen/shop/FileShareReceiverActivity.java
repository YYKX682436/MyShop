package aikayun.muchen.shop;

/** A different UID must really read the shared file, with the received temporary grant. */
public final class FileShareReceiverActivity extends android.app.Activity {
    @Override public void onCreate(android.os.Bundle state) {
        super.onCreate(state);
        try {
            android.net.Uri uri = getIntent().getParcelableExtra(android.content.Intent.EXTRA_STREAM);
            if (uri == null || !"content".equals(uri.getScheme()) || (getIntent().getFlags() & android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0 || getIntent().getClipData() == null) throw new IllegalStateException("Missing grant");
            byte[] bytes;
            try (java.io.InputStream input = getContentResolver().openInputStream(uri)) { bytes = input.readAllBytes(); }
            StringBuilder hash = new StringBuilder();
            for (byte value : java.security.MessageDigest.getInstance("SHA-256").digest(bytes)) hash.append(String.format(java.util.Locale.ROOT,"%02x",value));
            getSharedPreferences("share-result",0).edit().putString("hash",hash.toString()).putInt("size",bytes.length)
                .putString("mime",getIntent().getType()).putLong("at",System.currentTimeMillis()).commit();
        } catch (Exception error) { getSharedPreferences("share-result",0).edit().putString("error",error.toString()).commit(); }
        finish();
    }
}
