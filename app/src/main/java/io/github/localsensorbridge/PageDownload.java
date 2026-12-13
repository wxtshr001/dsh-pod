package io.github.localsensorbridge;

import java.io.IOException;
import java.io.OutputStream;

/** Publish a download only after its entire contents have been written. */
final class PageDownload {
    interface Store<T> {
        T create() throws Exception;
        OutputStream open(T item) throws Exception;
        void publish(T item) throws Exception;
        void delete(T item) throws Exception;
    }
    interface Writer { void write(OutputStream output) throws Exception; }

    static <T> void save(Store<T> store, Writer writer) throws Exception {
        T item = store.create();
        if (item == null) throw new IOException("download unavailable");
        boolean published = false;
        try {
            try (OutputStream out = store.open(item)) {
                if (out == null) throw new IOException("download unavailable");
                writer.write(out);
            }
            store.publish(item);
            published = true;
        } finally {
            if (!published) try { store.delete(item); } catch (Exception ignored) { }
        }
    }
}
