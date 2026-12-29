package com.promptscanner.backend.service;

import com.promptscanner.backend.util.BoundedStreams;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The second copy of a form that Adobe LiveCycle puts in its PDFs: an XML
 * description (XFA) with its own text, values, pictures and scripts, which Acrobat shows in
 * place of the pages. Most IRS and USCIS forms have one.
 */
final class XfaForm {

    /** The largest of the real forms this was tried on, the W-2, is 5 MB. */
    static final int MAX_BYTES = 8 * 1024 * 1024;
    /**
     * Characters of text, and of script, kept. The N-400, the longest of them, has
     * 264,000 and 201,000. Kept in pieces they take many times their size in memory.
     */
    private static final int MAX_TEXT_CHARS = 512 * 1024;
    private static final int MAX_SCRIPT_CHARS = 512 * 1024;

    /** An image written out as text: long unbroken lines of base64. */
    private static final Pattern IMAGE_LINE = Pattern.compile("[A-Za-z0-9+/]++={0,2}");
    private static final int MIN_IMAGE_LINE_CHARS = 60;
    private static final int MIN_IMAGE_CHARS = 200;

    /** Actions that send the form's data somewhere or fetch from it. */
    private static final Set<String> CONNECTIONS =
            Set.of("submit", "execute", "wsdlConnection", "xmlConnection", "xsdConnection");

    private static final String SETTINGS = "http://www.xfa.org/schema/xci/";

    /** Fewer words than this in an attribute are a name or a setting, not a sentence. */
    private static final int MIN_ATTRIBUTE_WORDS = 3;

    private final Set<String> texts = new LinkedHashSet<>();
    private final Set<ByteBuffer> pictures = new LinkedHashSet<>();
    private final List<FormScript> scripts = new ArrayList<>();
    private final Set<String> scriptObjects = new LinkedHashSet<>();
    private final Set<String> objectFunctions = new LinkedHashSet<>();
    private int textChars;
    private int scriptChars;
    private boolean connects;
    private boolean picturesElsewhere;
    private boolean partlyRead;

    private XfaForm() {}

    /** Null when the document has no XFA form. */
    static XfaForm in(PDDocument document) {
        COSBase form = document.getDocumentCatalog().getCOSObject().getDictionaryObject(COSName.ACRO_FORM);
        COSBase xfa = form instanceof COSDictionary fields ? fields.getDictionaryObject(COSName.getPDFName("XFA")) : null;
        if (xfa == null) {
            return null;
        }
        XfaForm found = new XfaForm();
        found.read(found.bytes(xfa));
        return found;
    }

    /** Text of the form's labels, help and values, each once. */
    Set<String> texts() {
        return texts;
    }

    /** Files of the form's pictures, each once. One that could not be made out is there too, as it was found. */
    List<byte[]> pictures() {
        return pictures.stream().map(ByteBuffer::array).toList();
    }

    /** Whether it shows pictures that it names but does not hold. */
    boolean hasPicturesElsewhere() {
        return picturesElsewhere;
    }

    List<FormScript> scripts() {
        return scripts;
    }

    Set<String> scriptObjects() {
        return scriptObjects;
    }

    Set<String> objectFunctions() {
        return objectFunctions;
    }

    boolean connects() {
        return connects;
    }

    /** Whether some of the form is too large or too damaged to read. */
    boolean isPartlyRead() {
        return partlyRead;
    }

    /** One stream, or an array of alternating names and streams that make one document together. */
    private byte[] bytes(COSBase xfa) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        List<COSBase> parts = new ArrayList<>();
        if (xfa instanceof COSArray array) {
            for (int i = 1; i < array.size(); i += 2) {
                parts.add(array.getObject(i));
            }
        } else {
            parts.add(xfa);
        }
        for (COSBase part : parts) {
            int room = MAX_BYTES - all.size();
            try {
                byte[] read = part instanceof COSStream stream ? BoundedStreams.readDecoded(stream, room + 1) : null;
                if (read == null || read.length > room) {
                    partlyRead = true;
                }
                if (read != null) {
                    all.write(read, 0, Math.min(read.length, room));
                }
            } catch (Exception e) {
                partlyRead = true;
            }
            if (all.size() >= MAX_BYTES) {
                break;
            }
        }
        return all.toByteArray();
    }

    private void read(byte[] xml) {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        // The file is hostile: nothing it declares is expanded or fetched
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_COALESCING, true);
        try {
            XMLStreamReader reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml));
            StringBuilder script = null;
            boolean javaScript = false;
            String object = null;
            // Gathered whole, as a comment or an element inside would split it
            StringBuilder picture = null;
            while (reader.hasNext()) {
                switch (reader.next()) {
                    case XMLStreamConstants.START_ELEMENT -> {
                        String element = reader.getLocalName();
                        connects |= CONNECTIONS.contains(element);
                        // Nothing belongs inside a script, and it would cut the script short
                        partlyRead |= script != null;
                        // The settings have an element of the same name, which holds no code
                        if (element.equals("script") && !String.valueOf(reader.getNamespaceURI()).startsWith(SETTINGS)) {
                            script = new StringBuilder();
                            // Without a type it is FormCalc, another language
                            String type = reader.getAttributeValue(null, "contentType");
                            javaScript = type != null && type.toLowerCase(java.util.Locale.ROOT).endsWith("javascript");
                            object = reader.getAttributeValue(null, "name");
                        }
                        if (element.equals("image") && picture == null) {
                            picture = new StringBuilder();
                            String elsewhere = reader.getAttributeValue(null, "href");
                            picturesElsewhere |= elsewhere != null && !elsewhere.isBlank();
                        }
                        for (int i = 0; i < reader.getAttributeCount(); i++) {
                            String value = reader.getAttributeValue(i);
                            if (value.strip().split("\\s+").length >= MIN_ATTRIBUTE_WORDS) {
                                add(value);
                            }
                        }
                    }
                    case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
                        if (script != null) {
                            script.append(reader.getText());
                        } else if (picture != null) {
                            picture.append(reader.getText());
                        } else {
                            add(reader.getText());
                        }
                    }
                    case XMLStreamConstants.COMMENT -> add(reader.getText());
                    case XMLStreamConstants.ENTITY_REFERENCE, XMLStreamConstants.DTD -> partlyRead = true;
                    case XMLStreamConstants.END_ELEMENT -> {
                        if (script != null && reader.getLocalName().equals("script")) {
                            addScript(script.toString(), javaScript, object);
                            script = null;
                        } else if (picture != null && reader.getLocalName().equals("image")) {
                            addPicture(picture.toString());
                            picture = null;
                        }
                    }
                    default -> { }
                }
            }
        } catch (Exception | javax.xml.stream.FactoryConfigurationError e) {
            partlyRead = true;
        }
    }

    private void add(String text) {
        String trimmed = text.strip();
        if (trimmed.length() >= MIN_IMAGE_CHARS && isImageData(trimmed)) {
            pictures.add(ByteBuffer.wrap(decoded(trimmed)));
            return;
        }
        if (trimmed.chars().noneMatch(Character::isLetter)) {
            return;
        }
        if (textChars + trimmed.length() > MAX_TEXT_CHARS) {
            partlyRead = true;
        } else if (texts.add(trimmed)) {
            textChars += trimmed.length();
        }
    }

    /** What an image element holds, which is kept as text if it is no picture. */
    private void addPicture(String text) {
        byte[] file = decoded(text);
        if (FormPicture.formatOf(file) != null) {
            pictures.add(ByteBuffer.wrap(file));
        } else {
            add(text);
        }
    }

    /** Empty if it is not base64. */
    private static byte[] decoded(String base64) {
        try {
            return Base64.getMimeDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            return new byte[0];
        }
    }

    /** Checked by the line, as one pattern over a megabyte could overflow the stack. */
    static boolean isImageData(String text) {
        String[] lines = text.split("\\s+");
        for (int i = 0; i < lines.length; i++) {
            boolean last = i == lines.length - 1;
            if ((!last && lines[i].length() < MIN_IMAGE_LINE_CHARS) || !IMAGE_LINE.matcher(lines[i]).matches()) {
                return false;
            }
        }
        return true;
    }

    private void addScript(String source, boolean javaScript, String object) {
        if (source.isBlank()) {
            return;
        }
        scriptChars += source.length();
        if (scriptChars > MAX_SCRIPT_CHARS) {
            partlyRead = true;
            return;
        }
        FormScript script = new FormScript(source, javaScript ? FormScript.Kind.XFA : FormScript.Kind.OTHER_LANGUAGE);
        scripts.add(script);
        if (object != null) {
            scriptObjects.add(object);
            objectFunctions.addAll(script.functions());
        }
    }
}
