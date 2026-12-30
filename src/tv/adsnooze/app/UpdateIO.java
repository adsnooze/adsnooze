package tv.adsnooze.app;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

import javax.net.ssl.HttpsURLConnection;

/** Bounded HTTPS transfers with platform trust and hostname checks, including every redirect. */
final class UpdateIO {
    static final class IntegrityException extends IOException {
        IntegrityException(String reason) { super(reason); }
    }

    private final BooleanSupplier allowed, configured;
    private final long start = System.nanoTime();

    UpdateIO(BooleanSupplier allowed) {
        this(allowed, () -> true);
    }

    UpdateIO(BooleanSupplier allowed, BooleanSupplier configured) {
        this.allowed = allowed;
        this.configured = configured;
    }

    void check() throws InterruptedIOException {
        if (!configured.getAsBoolean()) throw new InterruptedIOException("Update source changed");
        checkActivity();
    }

    private void checkActivity() throws InterruptedIOException {
        if (!allowed.getAsBoolean() || Thread.currentThread().isInterrupted()
                || System.nanoTime() - start > TimeUnit.MINUTES.toNanos(5))
            throw new InterruptedIOException("Update interrupted");
    }

    String manifest(String url) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        fetch(url, null, out, null);
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(out.toByteArray())).toString();
    }

    void download(UpdateManifest.Asset asset, File file, IntConsumer progress) throws IOException {
        check();
        if (!file.createNewFile()) throw new IOException("Update file already exists");
        boolean complete = false;
        try {
            try (FileOutputStream out = new FileOutputStream(file)) {
                fetch(asset.url, asset, out, progress);
                out.getFD().sync();
            }
            complete = true;
        } finally {
            if (!complete) file.delete();
        }
    }

    private void fetch(String url, UpdateManifest.Asset asset, OutputStream out, IntConsumer progress)
            throws IOException {
        for (int redirects = 0; redirects <= 5; redirects++) {
            check();
            HttpsURLConnection conn = (HttpsURLConnection) new URL(UpdateManifest.https(url)).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("Accept-Encoding", "identity");
            try {
                int status = conn.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null) throw new IOException("Missing redirect");
                    url = URI.create(url).resolve(location).toString();
                    continue;
                }
                if (status != 200) throw new IOException("Unexpected HTTP status " + status);
                long length = conn.getContentLengthLong();
                if (length >= 0 && (asset == null ? length > UpdateManifest.MAX_JSON : length != asset.size))
                    throw new IntegrityException("Unexpected content length");
                try (InputStream in = conn.getInputStream()) {
                    copy(in, out, asset, progress);
                }
                return;
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Too many redirects");
    }

    /** Also verifies the bytes actually written to a PackageInstaller session. */
    void copy(InputStream in, OutputStream out, UpdateManifest.Asset asset, IntConsumer progress)
            throws IOException {
        int max = asset == null ? UpdateManifest.MAX_JSON : asset.size;
        int count = 0;
        MessageDigest digest = sha256();
        byte[] buf = new byte[32768];
        while (true) {
            check();
            int n = in.read(buf, 0, Math.min(buf.length, max - count + 1));
            if (n < 0) break;
            checkActivity();
            count += n;
            if (count > max) throw new IntegrityException("Update too long");
            out.write(buf, 0, n);
            digest.update(buf, 0, n);
            if (progress != null) progress.accept(count);
        }
        check();
        if (asset != null && (count != max || !asset.sha256.equalsIgnoreCase(hex(digest.digest()))))
            throw new IntegrityException("Update length or digest mismatch");
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(Integer.toHexString(0x100 | (b & 255)), 1, 3);
        return out.toString();
    }
}
