package io.github.localsensorbridge;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;

/** Run with assertions enabled against ResourceRange.java. */
public final class ResourceRangeTest {
    public static void main(String[] args) throws Exception {
        Path file = Files.createTempFile("phonehw-range", ".bin");
        try {
            Files.writeString(file, "0123456789");
            ResourceRange middle = ResourceRange.parse("bytes=2-5", 10);
            assert middle.start == 2 && middle.end == 5 && middle.length() == 4;
            try (var in = middle.open(file)) {
                assert new String(in.readAllBytes(), StandardCharsets.UTF_8).equals("2345");
            }
            assert ResourceRange.parse("bytes=8-", 10).end == 9;
            assert ResourceRange.parse("bytes=-3", 10).start == 7;
            assert ResourceRange.parse("bytes=0-999", 10).length() == 10;
            for (String invalid : new String[]{"bytes=10-", "bytes=5-4", "bytes=-0", "bytes=-",
                    "bytes=0-1,3-4", "bytes=999999999999999999999-", "items=0-1"})
                assert ResourceRange.parse(invalid, 10) == null : invalid;
            assert ResourceRange.parse("bytes=0-", 0) == null;
        } finally { Files.deleteIfExists(file); }
    }
}
