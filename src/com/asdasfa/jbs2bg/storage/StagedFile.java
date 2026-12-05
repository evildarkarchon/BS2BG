package com.asdasfa.jbs2bg.storage;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Describes one file to be staged and atomically installed by {@link DirectoryTransactionLock}.
 *
 * @param fileName destination leaf filename within the locked directory
 * @param content  lazy supplier of file bytes, invoked only during staging after preflight passes
 */
public record StagedFile(String fileName, Supplier<byte[]> content) {
    /** Validates non-null filename and content supplier without eagerly reading bytes. */
    public StagedFile {
        Objects.requireNonNull(fileName, "fileName");
        Objects.requireNonNull(content, "content");
    }
}
