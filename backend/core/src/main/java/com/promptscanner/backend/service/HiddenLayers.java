package com.promptscanner.backend.service;

import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.documentinterchange.markedcontent.PDPropertyList;
import org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup;
import org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentMembershipDictionary;
import org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentProperties;
import org.apache.pdfbox.rendering.RenderDestination;

import java.util.ArrayDeque;
import java.util.List;
import java.util.function.Supplier;

/** Knows when the page is drawing on a layer (optional content group) that is switched off. */
final class HiddenLayers {

    private final PDFStreamEngine engine;
    private final Supplier<PDDocument> document;

    /** One entry per open marked-content sequence: true where it puts its content on a layer that is off. */
    private final ArrayDeque<Boolean> markedContent = new ArrayDeque<>();

    /** How many layers that are off enclose the content being drawn. */
    private int hiddenLayersOpen;

    HiddenLayers(PDFStreamEngine engine, Supplier<PDDocument> document) {
        this.engine = engine;
        this.document = document;
    }

    void startPage() {
        markedContent.clear();
        hiddenLayersOpen = 0;
    }

    /** Whether what is being drawn now is on a layer a viewer doesn't show. */
    boolean isDrawingHidden() {
        return hiddenLayersOpen > 0;
    }

    /**
     * Starts a form drawn on the given layer, if any; run the result when it ends.
     * A form's marked content ends with the form, even if the form never closes it.
     */
    Runnable enterForm(PDPropertyList layer) {
        int openSequences = markedContent.size();
        int openHiddenLayers = hiddenLayersOpen;
        if (isHiddenLayer(layer)) {
            hiddenLayersOpen++;
        }
        return () -> {
            while (markedContent.size() > openSequences) {
                markedContent.pop();
            }
            hiddenLayersOpen = openHiddenLayers;
        };
    }

    /**
     * Follows the marked-content operators, which PDFTextStripper ignores, to
     * know when text is drawn on a layer that is switched off. A viewer doesn't
     * show such a layer, but its text is extracted like any other.
     */
    void track(String operator, List<COSBase> operands) {
        switch (operator) {
            case "BDC" -> {
                boolean hidden = operands.size() >= 2
                        && COSName.OC.equals(operands.get(0))
                        && isHiddenLayer(propertiesOf(operands.get(1)));
                markedContent.push(hidden);
                if (hidden) {
                    hiddenLayersOpen++;
                }
            }
            case "BMC" -> markedContent.push(false);
            case "EMC" -> {
                if (!markedContent.isEmpty() && markedContent.pop()) {
                    hiddenLayersOpen--;
                }
            }
            default -> {
                // not marked content
            }
        }
    }

    /** The property list a BDC names in the resources, or gives inline. */
    private PDPropertyList propertiesOf(COSBase operand) {
        try {
            if (operand instanceof COSName name && engine.getResources() != null) {
                return engine.getResources().getProperties(name);
            }
            if (operand instanceof COSDictionary inline) {
                return PDPropertyList.create(inline);
            }
        } catch (RuntimeException e) {
            // a malformed property list can't be judged
        }
        return null;
    }

    /** True for a layer, or a membership of layers, that a viewer doesn't show. */
    private boolean isHiddenLayer(PDPropertyList properties) {
        try {
            if (properties instanceof PDOptionalContentGroup layer) {
                return isOff(layer);
            }
            if (properties instanceof PDOptionalContentMembershipDictionary membership) {
                List<Boolean> shown = membership.getOCGs().stream()
                        .filter(PDOptionalContentGroup.class::isInstance)
                        .map(layer -> !isOff((PDOptionalContentGroup) layer))
                        .toList();
                if (shown.isEmpty()) {
                    return false;
                }
                // The visibility expression (/VE) is approximated by the policy, as PDFBox's renderer does
                COSName policy = membership.getVisibilityPolicy();
                boolean visible;
                if (COSName.ALL_ON.equals(policy)) {
                    visible = !shown.contains(false);
                } else if (COSName.ANY_OFF.equals(policy)) {
                    visible = shown.contains(false);
                } else if (COSName.ALL_OFF.equals(policy)) {
                    visible = !shown.contains(true);
                } else {
                    visible = shown.contains(true);
                }
                return !visible;
            }
        } catch (RuntimeException e) {
            // a malformed layer can't be judged
        }
        return false;
    }

    /**
     * Off in the default view, or marked as hidden on screen. Either one is
     * enough, as viewers differ in which they follow.
     */
    private boolean isOff(PDOptionalContentGroup layer) {
        if (layer.getRenderState(RenderDestination.VIEW)
                == PDOptionalContentGroup.RenderState.OFF) {
            return true;
        }
        PDOptionalContentProperties layers =
                document.get() == null ? null : document.get().getDocumentCatalog().getOCProperties();
        return layers != null && !layers.isGroupEnabled(layer);
    }
}
