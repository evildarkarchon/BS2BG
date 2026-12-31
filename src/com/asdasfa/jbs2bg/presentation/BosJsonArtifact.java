package com.asdasfa.jbs2bg.presentation;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Immutable BoS JSON artifact that owns its canonical UTF-8 bytes and output mapping.
 */
public final class BosJsonArtifact implements OutputArtifact {
    private final String sliderPresetName;
    private final String fileName;
    private final byte[] bytes;

    /**
     * Captures one generated artifact and defensively clones its canonical UTF-8 bytes.
     *
     * @param sliderPresetName source Slider Preset display name
     * @param fileName         mapped JSON filename
     * @param bytes            canonical UTF-8 JSON bytes
     */
    BosJsonArtifact(String sliderPresetName, String fileName, byte[] bytes) {
        this.sliderPresetName = Objects.requireNonNull(sliderPresetName, "sliderPresetName");
        this.fileName = Objects.requireNonNull(fileName, "fileName");
        this.bytes = Objects.requireNonNull(bytes, "bytes").clone();
    }

    /**
     * Shares already-owned immutable UTF-8 bytes when retargeting an existing artifact's filename.
     */
    private BosJsonArtifact(byte[] ownedBytes, String sliderPresetName, String fileName) {
        this.sliderPresetName = Objects.requireNonNull(sliderPresetName, "sliderPresetName");
        this.fileName = Objects.requireNonNull(fileName, "fileName");
        this.bytes = Objects.requireNonNull(ownedBytes, "ownedBytes");
    }

    /**
     * @return source Slider Preset display name
     */
    public String getSliderPresetName() {
        return sliderPresetName;
    }

    /**
     * @return mapped or retargeted output filename
     */
    @Override
    public String getFileName() {
        return fileName;
    }

    /**
     * Returns the escaped {@code <Slider Preset> -> <fileName>} mapping suitable for Activity and reporting.
     *
     * @return escaped source-to-filename display label
     */
    @Override
    public String getDisplayLabel() {
        return new BosFileNameMapping(sliderPresetName, fileName).formatForDisplay();
    }

    /**
     * Returns an immutable BoS artifact carrying the same owned UTF-8 bytes targeted at {@code fileName}.
     * Raw Windows leaf validation is intentionally deferred to {@link OutputArtifactPublisher} preflight.
     *
     * @param fileName destination filename to target
     * @return this artifact when {@code fileName} is unchanged, or a retargeted artifact sharing the owned bytes
     * @throws NullPointerException when {@code fileName} is null
     */
    @Override
    public BosJsonArtifact withFileName(String fileName) {
        Objects.requireNonNull(fileName, "fileName");
        return fileName.equals(this.fileName) ? this : new BosJsonArtifact(bytes, sliderPresetName, fileName);
    }

    /**
     * @return a defensive copy of the canonical UTF-8 bytes
     */
    @Override
    public byte[] getBytes() {
        return bytes.clone();
    }

    /**
     * @return preview text decoded from the same canonical bytes used for publication
     */
    @Override
    public String getText() {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
