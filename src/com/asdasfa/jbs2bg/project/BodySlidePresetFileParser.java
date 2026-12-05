package com.asdasfa.jbs2bg.project;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import com.asdasfa.jbs2bg.data.Settings;

/**
 * Parses one BodySlide XML file into detached immutable Slider Preset values.
 * No Project state is changed until the caller accepts the complete result.
 */
final class BodySlidePresetFileParser {
    private static final long MAXIMUM_DOCUMENT_BYTES = 8L * 1024L * 1024L;

    private BodySlidePresetFileParser() {
    }

    /**
     * Parses a complete BodySlide source using a hardened, per-call DOM builder.
     *
     * @param source   XML file to parse
     * @param settings Settings generation pinned for synthesizing every preset's default choices
     * @return detached Slider Presets and name locations in canonical name order
     * @throws IOException                     when the source cannot be read
     * @throws SAXException                    when XML syntax is malformed
     * @throws ParserConfigurationException    when secure XML parsing is unavailable
     * @throws InvalidBodySlidePresetException when input exceeds resource limits or parsed XML violates import rules
     */
    static List<ParsedPreset> parse(Path source, Settings.Snapshot settings)
            throws IOException, SAXException, ParserConfigurationException {
        return parse(source, settings, ProjectOperationContext.nonCancellable());
    }

    /**
     * Parses a complete BodySlide source while checking cancellation during byte consumption and DOM traversal.
     *
     * @param source   XML file to parse
     * @param settings Settings generation pinned for synthesizing every preset's default choices
     * @param context  owning Project operation context
     * @return detached Slider Presets and name locations in canonical name order
     * @throws IOException                     when the source cannot be read
     * @throws SAXException                    when XML syntax is malformed
     * @throws ParserConfigurationException    when secure XML parsing is unavailable
     * @throws InvalidBodySlidePresetException when input exceeds resource limits or parsed XML violates import rules
     */
    static List<ParsedPreset> parse(Path source, Settings.Snapshot settings, ProjectOperationContext context)
            throws IOException, SAXException, ParserConfigurationException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(settings, "settings");
        ProjectOperationContext operation = Objects.requireNonNull(context, "context");
        long sourceSize = Files.size(source);
        // DOM expansion costs substantially more memory than the source bytes, so
        // reject oversized metadata before the parser can begin building nodes.
        if (sourceSize > MAXIMUM_DOCUMENT_BYTES)
            throw documentLimitFailure();
        DocumentBuilderFactory factory = secureDocumentBuilderFactory();
        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new DefaultHandler() {
            /** Keeps parser diagnostics structured instead of printing them to stderr. */
            @Override
            public void error(SAXParseException exception) throws SAXException {
                throw exception;
            }

            /** Keeps fatal parser diagnostics structured instead of printing them to stderr. */
            @Override
            public void fatalError(SAXParseException exception) throws SAXException {
                throw exception;
            }
        });
        Document document;
        try (InputStream input = new CancellationInputStream(Files.newInputStream(source), operation)) {
            document = builder.parse(input);
        }
        operation.checkCancellation();
        document.getDocumentElement().normalize();
        Element root = document.getDocumentElement();
        if (root == null || !"SliderPresets".equalsIgnoreCase(root.getNodeName()))
            throw new InvalidBodySlidePresetException(ProjectDiagnosticCodes.SLIDER_PRESET_XML_STRUCTURE_INVALID,
                    "/", "The BodySlide XML root must be SliderPresets.");

        Map<String, ParsedPreset> presets = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        NodeList presetNodes = root.getElementsByTagName("Preset");
        for (int index = 0; index < presetNodes.getLength(); index++) {
            operation.checkCancellation();
            Node node = presetNodes.item(index);
            if (node.getNodeType() != Node.ELEMENT_NODE)
                continue;
            String presetElement = "/SliderPresets/Preset[" + (index + 1) + "]";
            ParsedPreset candidate = parsePreset((Element) node, presetElement, settings, operation);
            ParsedPreset previous = presets.get(candidate.getPreset().getName());
            if (previous != null) {
                // Legacy import treats repeated logical names as later payloads for the
                // same preset, retaining the first display identity.
                SliderPresetSnapshot candidateValue = candidate.getPreset();
                candidate = new ParsedPreset(new SliderPresetSnapshot(previous.getPreset().getName(),
                        candidateValue.isUunp(), candidateValue.getSliderChoices()), candidate.getNameElement());
            }
            presets.put(candidate.getPreset().getName(), candidate);
        }
        return Collections.unmodifiableList(new ArrayList<>(presets.values()));
    }

    /**
     * Creates a parser configuration that cannot resolve document-controlled
     * external entities or DTDs.
     *
     * @return hardened DOM factory
     * @throws ParserConfigurationException when the runtime lacks a required safety feature
     */
    private static DocumentBuilderFactory secureDocumentBuilderFactory() throws ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory;
    }

    /**
     * Converts one XML Preset into the complete standard-profile snapshot used by
     * Project persistence and edits.
     *
     * @param element       Preset element
     * @param presetElement stable diagnostic element path
     * @param settings      Settings generation pinned for the whole parse
     * @param context       owning operation context checked between Slider elements
     * @return detached, canonically ordered Slider Preset with its name location
     * @throws InvalidBodySlidePresetException when a slider choice is invalid
     * @throws java.util.concurrent.CancellationException when cancellation is accepted during traversal
     */
    private static ParsedPreset parsePreset(Element element, String presetElement, Settings.Snapshot settings,
                                            ProjectOperationContext context) {
        String name = ProjectValueRules.normalizeImportedSliderPresetName(element.getAttribute("name"));

        Map<String, MutableChoice> choices = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        NodeList sliderNodes = element.getElementsByTagName("SetSlider");
        for (int index = 0; index < sliderNodes.getLength(); index++) {
            context.checkCancellation();
            Node node = sliderNodes.item(index);
            if (node.getNodeType() != Node.ELEMENT_NODE)
                continue;
            String choiceElement = presetElement + "/SetSlider[" + (index + 1) + "]";
            parseChoice((Element) node, choiceElement, choices);
        }
        return new ParsedPreset(new SliderPresetSnapshot(name, false, completeChoices(choices, settings)),
                presetElement + "/@name");
    }

    /**
     * Creates the stable typed rejection used by metadata and streaming byte-limit checks.
     *
     * @return resource-limit failure at the XML document root
     */
    private static InvalidBodySlidePresetException documentLimitFailure() {
        return new InvalidBodySlidePresetException(ProjectDiagnosticCodes.SLIDER_PRESET_XML_RESOURCE_LIMIT,
                "/", "BodySlide XML input exceeds the 8 MiB document limit.");
    }

    /** Input adapter that bounds bytes and turns accepted cancellation into a parser-safe runtime unwind. */
    private static final class CancellationInputStream extends FilterInputStream {
        private final ProjectOperationContext context;
        private long consumed;

        /** Binds one source stream to its owning operation context. */
        private CancellationInputStream(InputStream input, ProjectOperationContext context) {
            super(Objects.requireNonNull(input, "input"));
            this.context = Objects.requireNonNull(context, "context");
        }

        /** Checks cancellation around one scalar parser read. */
        @Override
        public int read() throws IOException {
            context.checkCancellation();
            int value = super.read();
            if (value >= 0)
                recordBytes(1);
            context.checkCancellation();
            return value;
        }

        /** Checks cancellation around one buffered parser read. */
        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            context.checkCancellation();
            int count = super.read(buffer, offset, length);
            if (count > 0)
                recordBytes(count);
            context.checkCancellation();
            return count;
        }

        /** Rejects file growth that crosses the limit after the metadata precheck. */
        private void recordBytes(int count) {
            consumed += count;
            if (consumed > MAXIMUM_DOCUMENT_BYTES)
                throw documentLimitFailure();
        }
    }

    /**
     * Applies one small or big endpoint to a case-insensitive explicit choice.
     * Repeated endpoints remain later-wins for legacy BodySlide compatibility.
     *
     * @param element       SetSlider element
     * @param choiceElement stable diagnostic element path
     * @param choices       accumulated explicit choices
     * @throws InvalidBodySlidePresetException when the slider name or value is invalid
     */
    private static void parseChoice(Element element, String choiceElement, Map<String, MutableChoice> choices) {
        String name = element.getAttribute("name");
        if (ProjectValueRules.validateSliderChoiceName(name).isPresent())
            throw new InvalidBodySlidePresetException(ProjectDiagnosticCodes.SLIDER_PRESET_XML_STRUCTURE_INVALID,
                    choiceElement + "/@name", "A BodySlide slider name must not be empty.");

        int value;
        try {
            value = Integer.parseInt(element.getAttribute("value"));
        } catch (NumberFormatException exception) {
            throw new InvalidBodySlidePresetException(ProjectDiagnosticCodes.SLIDER_PRESET_XML_VALUE_INVALID,
                    choiceElement + "/@value", "A BodySlide slider value must be an integer.");
        }

        MutableChoice choice = choices.get(name);
        if (choice == null) {
            choice = new MutableChoice(name);
            choices.put(name, choice);
        }
        String size = element.getAttribute("size");
        if ("small".equalsIgnoreCase(size))
            choice.small = Integer.valueOf(value);
        else if (size.isEmpty() || "big".equalsIgnoreCase(size))
            choice.big = Integer.valueOf(value);
        else
            throw new InvalidBodySlidePresetException(ProjectDiagnosticCodes.SLIDER_PRESET_XML_SIZE_INVALID,
                    choiceElement + "/@size",
                    "A BodySlide slider size must be small or big when it is explicitly present.");
    }

    /**
     * Builds explicit choices and configured missing defaults with persistence-
     * compatible effective values and canonical ordering.
     *
     * @param explicit parsed explicit endpoints keyed by logical slider identity
     * @param settings Settings generation pinned for the whole parse
     * @return complete immutable choice list
     */
    private static List<SliderChoiceSnapshot> completeChoices(Map<String, MutableChoice> explicit,
                                                              Settings.Snapshot settings) {
        // BodySlide XML has no UUNP marker, so imported presets always start in the
        // non-UUNP mode; a later UUNP edit rebuilds the synthesized defaults.
        Map<String, SliderChoiceSnapshot> choices = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (MutableChoice choice : explicit.values()) {
            choices.put(choice.name, new SliderChoiceSnapshot(choice.name, true, choice.small, choice.big,
                    SliderChoiceDefaults.effectiveSmall(choice.name, choice.small, false, settings),
                    SliderChoiceDefaults.effectiveBig(choice.name, choice.big, false, settings),
                    100, 100, false));
        }
        for (SliderChoiceSnapshot synthesized : SliderChoiceDefaults.synthesizeMissing(choices.keySet(), false,
                settings))
            choices.put(synthesized.getName(), synthesized);
        return new ArrayList<>(choices.values());
    }

    /**
     * Mutable parse-only holder for the two endpoints of one slider choice.
     */
    private static final class MutableChoice {
        private final String name;
        private Integer small;
        private Integer big;

        private MutableChoice(String name) {
            this.name = name;
        }
    }

    /**
     * Detached imported value paired with its stable XML name location.
     */
    static final class ParsedPreset {
        private final SliderPresetSnapshot preset;
        private final String nameElement;

        /**
         * Creates one parsed value for later Project validation and publication.
         */
        private ParsedPreset(SliderPresetSnapshot preset, String nameElement) {
            this.preset = preset;
            this.nameElement = nameElement;
        }

        /**
         * @return detached Slider Preset value
         */
        SliderPresetSnapshot getPreset() {
            return preset;
        }

        /**
         * @return stable XML location of the imported name
         */
        String getNameElement() {
            return nameElement;
        }
    }

    /** Stable resource, schema, or value rejection for one BodySlide source. */
    static final class InvalidBodySlidePresetException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String code;
        private final String element;

        /**
         * Creates a structured validation failure for one XML element.
         */
        InvalidBodySlidePresetException(String code, String element, String message) {
            super(message);
            this.code = code;
            this.element = element;
        }

        /**
         * @return stable diagnostic code
         */
        String getCode() {
            return code;
        }

        /**
         * @return stable XML element path
         */
        String getElement() {
            return element;
        }
    }
}
