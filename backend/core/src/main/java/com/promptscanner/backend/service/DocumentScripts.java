package com.promptscanner.backend.service;

import com.promptscanner.backend.dto.Finding;
import com.promptscanner.backend.util.BoundedStreams;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.cos.COSString;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The JavaScript found across one document, and what the report says about it.
 *
 * Obfuscated code is a finding. Scripts that only do what fillable forms need
 * ({@link FormScript}) are fine, as is Adobe's own update check, which nearly
 * every form made with LiveCycle carries. Any other script is a limitation:
 * nothing is run, so what it does isn't known.
 */
final class DocumentScripts {

    /** Script text read across the document; past it, scripts are counted but not read. */
    private static final int MAX_SCRIPT_CHARS = 512 * 1024;
    /** Fewer words than this in a script's text are a field name or a format, not a sentence. */
    private static final int MIN_TEXT_WORDS = 3;

    /**
     * What malicious PDFs use to hide their code, and fillable forms have no
     * use for: eval and its relatives, and long runs of escaped characters.
     */
    private static final Pattern OBFUSCATION = Pattern.compile(
            "\\beval\\s*\\(|\\bunescape\\s*\\(|\\bfromCharCode\\b|\\bFunction\\s*\\(|\\batob\\s*\\("
                    + "|(?:%u[0-9a-fA-F]{4}){8}|(?:\\\\x[0-9a-fA-F]{2}){16}|(?:\\\\u[0-9a-fA-F]{4}){16}");

    /**
     * The two scripts that offer a newer Reader. They open Adobe's website, which
     * no other script may do, so they are recognised whole.
     */
    private static final Set<String> ADOBE_UPDATE_CHECK = Stream.of("adobe-version.js", "adobe-update-check.js")
            .map(name -> new FormScript(resource("/form-scripts/" + name), FormScript.Kind.AUTOMATIC).shape())
            .collect(Collectors.toUnmodifiableSet());

    private final Set<COSDictionary> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<String> obfuscatedIn = new LinkedHashSet<>();
    private final List<FormScript> scripts = new ArrayList<>();
    private final Set<String> scriptObjects = new HashSet<>();
    private final Set<String> objectFunctions = new HashSet<>();
    private int charsRead = 0;
    private boolean partlyRead = false;

    /** Takes the action if it carries JavaScript, and says whether that is all it does. */
    boolean add(COSDictionary action, String where, FormScript.Kind kind) {
        boolean isScript = "JavaScript".equals(action.getNameAsString(COSName.S));
        // An action that plays media can carry a script as well
        if (!isScript && !action.containsKey(COSName.JS)) {
            return false;
        }
        if (seen.add(action)) {
            add(new FormScript(read(action.getDictionaryObject(COSName.JS)), kind), where);
        }
        return isScript;
    }

    private void add(FormScript script, String where) {
        scripts.add(script);
        if (script.code() != null && OBFUSCATION.matcher(script.code()).find()) {
            obfuscatedIn.add(where);
        }
    }

    void addForm(XfaForm form) {
        form.scripts().forEach(script -> add(script, "XFA form"));
        scriptObjects.addAll(form.scriptObjects());
        objectFunctions.addAll(form.objectFunctions());
    }

    /** The document-level scripts, which run when the document opens. */
    void addNameTree(COSBase root) {
        Set<COSBase> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<COSBase> pending = new ArrayDeque<>();
        if (root != null) {
            pending.push(root);
        }
        while (!pending.isEmpty() && visited.size() < PdfStructureScanner.MAX_NAME_TREE_NODES) {
            COSBase next = pending.pop();
            if (next instanceof COSObject ref) {
                next = ref.getObject();
            }
            if (!(next instanceof COSDictionary node) || !visited.add(node)) {
                continue;
            }
            if (node.getDictionaryObject(COSName.NAMES) instanceof COSArray leaves) {
                // Alternating name, value: the values are the actions
                for (int i = 1; i < leaves.size(); i += 2) {
                    for (COSDictionary action : PdfStructureScanner.actionChain(leaves.getObject(i))) {
                        add(action, "Document", FormScript.Kind.OPENING);
                    }
                }
            }
            if (node.getDictionaryObject(COSName.KIDS) instanceof COSArray kids) {
                kids.forEach(pending::push);
            }
        }
        if (visited.size() >= PdfStructureScanner.MAX_NAME_TREE_NODES) {
            partlyRead = true;
        }
    }

    /** Null when the script is missing, or not read in full. */
    private String read(COSBase value) {
        int allowed = MAX_SCRIPT_CHARS - charsRead;
        try {
            String code = null;
            if (value instanceof COSString string) {
                code = string.getString();
            } else if (value instanceof COSStream stream) {
                byte[] bytes = BoundedStreams.readDecoded(stream, allowed + 1);
                code = bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF
                        ? new String(bytes, StandardCharsets.UTF_16)
                        : new String(bytes, StandardCharsets.ISO_8859_1);
            }
            if (code == null) {
                return null;
            }
            charsRead = Math.min(MAX_SCRIPT_CHARS, charsRead + code.length());
            if (code.length() > allowed) {
                partlyRead = true;
                if (OBFUSCATION.matcher(code.substring(0, allowed)).find()) {
                    obfuscatedIn.add("Document");
                }
                return null;
            }
            return code;
        } catch (Exception e) {
            partlyRead = true;
            return null;
        }
    }

    /** The sentences in the scripts' messages, values and comments, for the text checks. */
    Set<String> texts() {
        Set<String> texts = new LinkedHashSet<>();
        for (FormScript script : scripts) {
            for (String text : script.texts()) {
                if (text.strip().split("\\s+").length >= MIN_TEXT_WORDS) {
                    texts.add(text.strip());
                }
            }
        }
        return texts;
    }

    void report(List<Finding> findings, List<String> limitations) {
        for (String where : obfuscatedIn) {
            findings.add(Finding.of(where + " runs obfuscated JavaScript (code hidden with eval, "
                    + "unescape or character codes), a common trait of malicious PDFs."));
        }
        if (!obfuscatedIn.isEmpty()) {
            return;
        }
        long unrecognised = countUnrecognised();
        if (unrecognised > 0) {
            limitations.add(String.format("The document contains JavaScript (%,d %s) that does more than format and "
                            + "check form entries, or could not be recognised as doing only that. It was not run, so "
                            + "what it does was not checked.",
                    unrecognised, unrecognised == 1 ? "script" : "scripts")
                    + (partlyRead ? " Some of it was too long to read in full." : ""));
        } else if (partlyRead) {
            limitations.add("The document contains JavaScript that could not all be read.");
        }
    }

    private long countUnrecognised() {
        // Only what runs on opening is sure to be there when a field's script runs
        Set<String> shared = scripts.stream().filter(script -> script.kind() == FormScript.Kind.OPENING)
                .flatMap(script -> script.functions().stream()).collect(Collectors.toSet());
        Set<String> counters = FormScript.counters(scripts);
        return scripts.stream()
                .filter(script -> !ADOBE_UPDATE_CHECK.contains(String.valueOf(script.shape())))
                .filter(script -> !script.isOrdinary(shared, scriptObjects, objectFunctions, counters)).count();
    }

    private static String resource(String path) {
        try (InputStream in = DocumentScripts.class.getResourceAsStream(path)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
