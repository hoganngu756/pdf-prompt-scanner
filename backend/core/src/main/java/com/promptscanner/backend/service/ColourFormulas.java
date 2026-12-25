package com.promptscanner.backend.service;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSFloat;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.color.PDColorSpace;
import org.apache.pdfbox.pdmodel.graphics.color.PDDeviceN;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Takes the formulas a document computes its colours with out of use when one
 * would cost too much to work out.
 *
 * A PDF can define a colour by a small program, a sampled table, or a chain of
 * either, and PDFBox works it out in one call that nothing can interrupt. A
 * hundred bytes can ask for years: a program that doubles a procedure on its
 * stack sixty times, or a table with thirty inputs, whose every lookup blends
 * 2^30 samples. Such a call is made wherever a colour is needed, text
 * extraction included, so the cost is worked out here first, without running
 * anything, and a formula over the limit is replaced by a constant.
 *
 * What remains is cheap enough that looking at the clock between calls, which
 * {@link TimedColorSpace} does, keeps drawing within its time.
 */
final class ColourFormulas {

    /**
     * Steps one colour may take. The longest formula in the benchmark's real
     * documents takes 75; ten thousand take well under a millisecond.
     */
    static final long MAX_STEPS = 10_000;

    /**
     * Steps for a soft mask's transfer function. PDFBox works out up to 256 of
     * these for every small tile of a page, with no chance to look at the clock.
     */
    static final long MAX_TRANSFER_STEPS = 500;

    /** Never a real cost: endless, or not worth working out. */
    private static final long TOO_MANY = Long.MAX_VALUE / 4;

    /** Levels of formulas or colour spaces within each other. Real ones have two or three. */
    private static final int MAX_DEPTH = 16;

    /** Colour components, as many as any colour space may have. */
    private static final int MAX_COMPONENTS = 32;

    private static final int MAX_PROGRAM_BYTES = 1 << 20;

    private static final COSName FUNCTIONS = COSName.getPDFName("Functions");
    private static final COSName TR2 = COSName.getPDFName("TR2");

    private final BooleanSupplier outOfTime;
    private final Map<COSBase, Long> costs = new IdentityHashMap<>();
    private int removed;

    private ColourFormulas(BooleanSupplier outOfTime) {
        this.outOfTime = outOfTime;
    }

    /**
     * Replaces every formula in the document that is over the limit.
     *
     * @param outOfTime ends the search; nothing may be drawn or read once it is true
     * @return how many were replaced. The colours they gave are then unknown.
     */
    static int removeCostly(PDDocument document, BooleanSupplier outOfTime) {
        ColourFormulas formulas = new ColourFormulas(outOfTime);
        formulas.searchPages(document);
        return formulas.removed;
    }

    /** Everything drawn is reached from a page's resources, its annotations or the form's defaults. */
    private void searchPages(PDDocument document) {
        Set<COSBase> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<COSBase> pending = new ArrayDeque<>();
        COSDictionary form = document.getDocumentCatalog().getCOSObject().getCOSDictionary(COSName.ACRO_FORM);
        if (form != null) {
            push(pending, form.getItem(COSName.DR));
        }
        search(seen, pending);
        for (PDPage page : document.getPages()) {
            if (outOfTime.getAsBoolean()) {
                return;
            }
            PDResources resources = page.getResources();
            if (resources != null) {
                push(pending, resources.getCOSObject());
            }
            push(pending, page.getCOSObject().getItem(COSName.GROUP));
            push(pending, page.getCOSObject().getItem(COSName.ANNOTS));
            search(seen, pending);
        }
    }

    private void search(Set<COSBase> seen, Deque<COSBase> pending) {
        while (!pending.isEmpty() && !outOfTime.getAsBoolean()) {
            COSBase item = pending.pop();
            if (!seen.add(item)) {
                continue;
            }
            if (item instanceof COSArray array) {
                if (isColourSpace(array)) {
                    costOfColourSpace(array, 0);
                }
                array.forEach(child -> push(pending, child));
            } else if (item instanceof COSDictionary dictionary) {
                check(dictionary);
                dictionary.getValues().forEach(child -> push(pending, child));
            }
        }
        pending.clear();
    }

    private static void push(Deque<COSBase> pending, COSBase item) {
        COSBase resolved = resolve(item);
        if (resolved instanceof COSArray || resolved instanceof COSDictionary) {
            pending.push(resolved);
        }
    }

    private static COSBase resolve(COSBase item) {
        return item instanceof COSObject reference ? reference.getObject() : item;
    }

    private void check(COSDictionary dictionary) {
        if (isFunction(dictionary)) {
            costOfFunction(dictionary, 0);
        }
        // A shading may have one function for each colour component
        if (dictionary.getDictionaryObject(COSName.FUNCTION) instanceof COSArray functions) {
            long total = functions.size() > MAX_COMPONENTS ? TOO_MANY : 0;
            for (int i = 0; i < functions.size() && total <= MAX_STEPS; i++) {
                total = add(total, costOfFunction(functions.getObject(i), 0));
            }
            if (total > MAX_STEPS) {
                dictionary.setItem(COSName.FUNCTION, makeConstant(new COSDictionary()));
                removed++;
            }
        }
        limitTransfer(dictionary, COSName.TR);
        limitTransfer(dictionary, TR2);
    }

    private void limitTransfer(COSDictionary dictionary, COSName key) {
        if (dictionary.getDictionaryObject(key) instanceof COSDictionary function
                && costOfFunction(function, 0) > MAX_TRANSFER_STEPS) {
            replace(function);
        }
    }

    // ---- Colour spaces ----

    private static boolean isColourSpace(COSArray array) {
        return array.size() > 1 && array.getObject(0) instanceof COSName name
                && (name.equals(COSName.SEPARATION) || name.equals(COSName.DEVICEN)
                || name.equals(COSName.INDEXED) || name.equals(COSName.I)
                || name.equals(COSName.ICCBASED) || name.equals(COSName.PATTERN));
    }

    /**
     * Steps to set up a colour space and turn one colour into RGB. PDFBox sets up
     * the spaces it is built on anew each time it meets them, so ones that share
     * their parts cost as much as if they did not.
     */
    private long costOfColourSpace(COSBase item, int depth) {
        COSBase space = resolve(item);
        // PDFBox also takes a dictionary with the colour space inside
        for (int i = 0; i < MAX_DEPTH && space instanceof COSDictionary holder; i++) {
            space = holder.getDictionaryObject(COSName.COLORSPACE);
        }
        if (!(space instanceof COSArray array) || !isColourSpace(array)) {
            return 1;
        }
        Long known = known(array, depth);
        if (known != null) {
            return known;
        }
        COSName name = (COSName) array.getObject(0);
        long cost = 1;
        if (name.equals(COSName.ICCBASED)) {
            if (array.getObject(1) instanceof COSStream profile) {
                cost = add(cost, costOfColourSpace(profile.getItem(COSName.ALTERNATE), depth + 1));
            }
        } else if (name.equals(COSName.SEPARATION) || name.equals(COSName.DEVICEN)) {
            if (array.getObject(1) instanceof COSArray colorants) {
                cost = add(cost, colorants.size());
            }
            cost = add(cost, costOfColourSpace(item(array, 2), depth + 1));
            cost = add(cost, costOfFunction(item(array, 3), depth + 1));
            if (resolve(item(array, 4)) instanceof COSDictionary attributes) {
                cost = add(cost, costOfAttributes(attributes, depth + 1));
            }
        } else {
            cost = add(cost, costOfColourSpace(array.get(1), depth + 1));
        }
        if (cost > MAX_STEPS) {
            array.clear();
            array.add(COSName.DEVICEGRAY);
            removed++;
            cost = 1;
        }
        costs.put(array, cost);
        return cost;
    }

    private long costOfAttributes(COSDictionary attributes, int depth) {
        long cost = 0;
        COSDictionary colorants = attributes.getCOSDictionary(COSName.COLORANTS);
        if (colorants != null) {
            for (COSBase colorant : colorants.getValues()) {
                cost = add(cost, costOfColourSpace(colorant, depth));
                if (cost > MAX_STEPS) {
                    return cost;
                }
            }
        }
        COSDictionary process = attributes.getCOSDictionary(COSName.PROCESS);
        return process == null ? cost : add(cost, costOfColourSpace(process.getItem(COSName.COLORSPACE), depth));
    }

    private static COSBase item(COSArray array, int index) {
        return index < array.size() ? array.get(index) : null;
    }

    /** The cost worked out before; the parts of one that contains itself, or goes too deep, never end. */
    private Long known(COSBase item, int depth) {
        if (depth > MAX_DEPTH) {
            return TOO_MANY;
        }
        // Until it is worked out, which is how it meets itself
        return costs.putIfAbsent(item, TOO_MANY);
    }

    // ---- Functions ----

    private static boolean isFunction(COSDictionary dictionary) {
        return dictionary.containsKey(COSName.FUNCTION_TYPE);
    }

    private long costOfFunction(COSBase item, int depth) {
        if (!(resolve(item) instanceof COSDictionary function) || !isFunction(function)) {
            return 1;
        }
        Long known = known(function, depth);
        if (known != null) {
            return known;
        }
        // Its arrays are read again for every input and output
        long lists = 1;
        for (COSBase value : function.getValues()) {
            if (resolve(value) instanceof COSArray list) {
                lists += list.size();
            }
        }
        long inputs = pairs(function, COSName.DOMAIN);
        long outputs = pairs(function, COSName.RANGE);
        long cost = switch (function.getInt(COSName.FUNCTION_TYPE)) {
            case 0 -> inputs > 30 ? TOO_MANY : add((inputs + outputs) * lists, (1L << inputs) * (inputs + lists));
            case 3 -> add(3 * lists, costOfParts(function, depth + 1));
            case 4 -> add((inputs + outputs) * lists, costOfProgram(function, (int) Math.min(inputs, MAX_STEPS)));
            default -> lists;
        };
        costs.put(function, cost);
        if (cost > MAX_STEPS) {
            replace(function);
            return 1;
        }
        return cost;
    }

    private long costOfParts(COSDictionary function, int depth) {
        COSArray parts = function.getCOSArray(FUNCTIONS);
        long cost = 0;
        for (int i = 0; parts != null && i < parts.size() && cost <= MAX_STEPS; i++) {
            cost = add(cost, costOfFunction(parts.get(i), depth));
        }
        return cost;
    }

    private static long costOfProgram(COSDictionary function, int inputs) {
        if (!(function instanceof COSStream stream)) {
            return 1;
        }
        try (InputStream in = stream.createInputStream()) {
            byte[] program = in.readNBytes(MAX_PROGRAM_BYTES + 1);
            return program.length > MAX_PROGRAM_BYTES ? TOO_MANY
                    : CalculatorCost.of(new String(program, StandardCharsets.ISO_8859_1), inputs)
                            .orElse(TOO_MANY);
        } catch (IOException e) {
            return TOO_MANY;
        }
    }

    private static long pairs(COSDictionary function, COSName key) {
        COSArray list = function.getCOSArray(key);
        return list == null ? 0 : list.size() / 2;
    }

    private void replace(COSDictionary function) {
        makeConstant(function);
        costs.put(function, 1L);
        removed++;
    }

    /** Turns it, in place, into a function whose every output is zero. */
    private static COSDictionary makeConstant(COSDictionary function) {
        int outputs = (int) Math.min(MAX_COMPONENTS, pairs(function, COSName.RANGE));
        COSArray zeros = new COSArray();
        for (int i = 0; i < (outputs == 0 ? MAX_COMPONENTS : outputs); i++) {
            zeros.add(new COSFloat(0));
        }
        COSArray domain = new COSArray();
        domain.add(COSInteger.ZERO);
        domain.add(COSInteger.ONE);
        function.setInt(COSName.FUNCTION_TYPE, 2);
        function.setItem(COSName.DOMAIN, domain);
        function.removeItem(COSName.RANGE);
        function.setItem(COSName.C0, zeros);
        function.setItem(COSName.C1, zeros);
        function.setInt(COSName.N, 1);
        return function;
    }

    /**
     * Steps to turn one colour in this space into RGB, or 0 for the spaces that
     * have so few colours that PDFBox keeps each once it is worked out.
     */
    static long stepsPerColour(PDColorSpace space) {
        return space instanceof PDDeviceN
                ? new ColourFormulas(() -> false).costOfColourSpace(space.getCOSObject(), 0) : 0;
    }

    private static long add(long a, long b) {
        return Math.min(TOO_MANY, a + b);
    }
}
