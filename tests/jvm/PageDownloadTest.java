package io.github.localsensorbridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

public final class PageDownloadTest {
    static final class Store implements PageDownload.Store<String> {
        boolean deleted, published, closed, failPublish, nullOutput;
        public String create() { return "pending"; }
        public OutputStream open(String item) {
            if (nullOutput) return null;
            return new ByteArrayOutputStream() {
                @Override public void close() throws IOException { closed = true; super.close(); }
            };
        }
        public void publish(String item) throws IOException {
            if (!closed) throw new AssertionError("published before close");
            if (failPublish) throw new IOException("publish failed");
            published = true;
        }
        public void delete(String item) { deleted = true; }
    }
    public static void main(String[] args) throws Exception {
        Store ok = new Store();
        PageDownload.save(ok, out -> out.write(42));
        assert ok.closed && ok.published && !ok.deleted;
        Store write = new Store();
        try { PageDownload.save(write, out -> { throw new IOException("write failed"); }); throw new AssertionError(); }
        catch (IOException expected) { assert write.closed && write.deleted && !write.published; }
        Store publish = new Store(); publish.failPublish = true;
        try { PageDownload.save(publish, out -> out.write(42)); throw new AssertionError(); }
        catch (IOException expected) { assert publish.deleted && !publish.published; }
        Store missing = new Store(); missing.nullOutput = true;
        try { PageDownload.save(missing, out -> {}); throw new AssertionError(); }
        catch (IOException expected) { assert missing.deleted && !missing.published; }
        System.out.println("PageDownloadTest passed");
    }
}
