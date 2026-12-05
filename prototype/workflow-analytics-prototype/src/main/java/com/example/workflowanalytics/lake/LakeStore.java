package com.example.workflowanalytics.lake;

import java.util.List;

/**
 * The storage operations the routes need. The prototype uses a local folder;
 * an ADLS Gen2 implementation would map these onto the Data Lake SDK
 * (writeAtomic = upload to a temporary path, then rename).
 */
public interface LakeStore {

    /** All files under the prefix, as lake-relative paths with forward slashes, sorted. */
    List<String> list(String prefix);

    /** The same files as {@link #list}, with their sizes. */
    List<LakeFile> files(String prefix);

    byte[] read(String path);

    /** Writes the whole file so that readers see either the old content or the new, never a partial file. */
    void writeAtomic(String path, byte[] content);

    boolean exists(String path);

    void delete(String path);

    /** Removes everything. Used by tests and the demo. */
    void deleteAll();
}
