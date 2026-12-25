package com.promptscanner.backend.service;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Finds every object that drawing a document can use, so that ones PDFBox could
 * not cope with are dealt with before it meets them.
 */
final class DrawnObjects {

    private final BooleanSupplier outOfTime;
    private final Consumer<COSBase> visitor;
    private final Set<COSBase> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Deque<COSBase> pending = new ArrayDeque<>();

    private DrawnObjects(BooleanSupplier outOfTime, Consumer<COSBase> visitor) {
        this.outOfTime = outOfTime;
        this.visitor = visitor;
    }

    /**
     * Hands over each array and dictionary once. All of them are reached from a
     * page's resources, its annotations or the form's defaults.
     *
     * @param outOfTime ends the search; nothing may be drawn or read once it is true
     */
    static void forEach(PDDocument document, BooleanSupplier outOfTime, Consumer<COSBase> visitor) {
        new DrawnObjects(outOfTime, visitor).search(document);
    }

    private void search(PDDocument document) {
        COSDictionary form = document.getDocumentCatalog().getCOSObject().getCOSDictionary(COSName.ACRO_FORM);
        if (form != null) {
            push(form.getItem(COSName.DR));
        }
        search();
        for (PDPage page : document.getPages()) {
            if (outOfTime.getAsBoolean()) {
                return;
            }
            PDResources resources = page.getResources();
            if (resources != null) {
                push(resources.getCOSObject());
            }
            push(page.getCOSObject().getItem(COSName.GROUP));
            push(page.getCOSObject().getItem(COSName.ANNOTS));
            search();
        }
    }

    private void search() {
        while (!pending.isEmpty() && !outOfTime.getAsBoolean()) {
            COSBase item = pending.pop();
            if (!seen.add(item)) {
                continue;
            }
            visitor.accept(item);
            if (item instanceof COSArray array) {
                array.forEach(this::push);
            } else if (item instanceof COSDictionary dictionary) {
                dictionary.getValues().forEach(this::push);
            }
        }
        pending.clear();
    }

    private void push(COSBase item) {
        COSBase resolved = item instanceof COSObject reference ? reference.getObject() : item;
        if (resolved instanceof COSArray || resolved instanceof COSDictionary) {
            pending.push(resolved);
        }
    }
}
