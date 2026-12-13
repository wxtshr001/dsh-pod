package android.content;

import java.io.File;

/** Stand-in for AppStore's only Android dependency in the filesystem tests. */
public record Context(File getFilesDir) { }
