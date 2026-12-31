package com.asdasfa.jbs2bg.presentation;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Immutable UTF-8 Output artifact used for the Templates and Morphs INI documents, whose filename can be retargeted
 * via {@link #withFileName(String)}.
 */
final class Utf8OutputArtifact implements OutputArtifact {
    private final String fileName;
    private final byte[] bytes;

    /**
     * Encodes and defensively owns one complete accepted UTF-8 document.
     *
     * @param fileName canonical export filename
     * @param text     exact preview and publication text
     */
    Utf8OutputArtifact(String fileName, String text) {
        this.fileName = Objects.requireNonNull(fileName, "fileName");
        bytes = Objects.requireNonNull(text, "text").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Shares already-owned immutable UTF-8 bytes when retargeting an existing artifact's filename.
     */
    private Utf8OutputArtifact(String fileName, byte[] ownedBytes) {
        this.fileName = Objects.requireNonNull(fileName, "fileName");
        bytes = Objects.requireNonNull(ownedBytes, "ownedBytes");
    }

    /** {@inheritDoc} */
    @Override
    public String getFileName() {
        return fileName;
    }

    /** {@inheritDoc} */
    @Override
    public String getDisplayLabel() {
        return fileName;
    }

    /** {@inheritDoc} */
    @Override
    public OutputArtifact withFileName(String fileName) {
        Objects.requireNonNull(fileName, "fileName");
        return fileName.equals(this.fileName) ? this : new Utf8OutputArtifact(fileName, bytes);
    }

    /** {@inheritDoc} */
    @Override
    public byte[] getBytes() {
        return bytes.clone();
    }

    /** {@inheritDoc} */
    @Override
    public String getText() {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
