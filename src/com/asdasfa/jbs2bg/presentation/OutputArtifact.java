package com.asdasfa.jbs2bg.presentation;

/**
 * One immutable generated Output document whose preview and publication share the same owned UTF-8 bytes.
 */
public interface OutputArtifact {

    /** @return destination filename for this artifact */
    String getFileName();

    /** @return concise user-facing source label suitable for Activity and reporting */
    String getDisplayLabel();

    /**
     * Returns an immutable artifact carrying the same owned UTF-8 bytes targeted at {@code fileName}.
     * Rejects {@code null} immediately; raw Windows filename validation is deferred to publication preflight.
     *
     * @param fileName destination filename to target
     * @return this artifact when {@code fileName} is unchanged, or a retargeted artifact sharing the owned bytes
     * @throws NullPointerException when {@code fileName} is null
     */
    OutputArtifact withFileName(String fileName);

    /** @return a defensive copy of the accepted UTF-8 bytes */
    byte[] getBytes();

    /** @return preview text decoded from the same accepted bytes */
    String getText();
}
