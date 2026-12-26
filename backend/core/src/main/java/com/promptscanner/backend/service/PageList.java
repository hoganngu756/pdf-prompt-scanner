package com.promptscanner.backend.service;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Replaces a document's page list with a plain one of every page a reader could
 * be shown.
 *
 * A PDF keeps its pages in a tree, and PDFBox believes what the tree says about
 * itself. It passes over a page that is not labelled as one, which viewers show
 * all the same, and takes the number of pages from the file, so text or images
 * could be kept from the scan by a wrong label or number. Lists that contain
 * themselves, or go very deep, made it fail.
 */
final class PageList {

    /** What a page takes from the lists it is in when it has none of its own. */
    private static final List<COSName> INHERITED =
            List.of(COSName.RESOURCES, COSName.MEDIA_BOX, COSName.CROP_BOX, COSName.ROTATE);

    /** Lists above a page to look through when it names one it is not in. Real ones have a few. */
    private static final int MAX_PARENTS = 100;

    /** An entry of the tree, and what the lists above it have for its pages. */
    private record Node(COSDictionary dictionary, Map<COSName, COSBase> inherited) {}

    private final COSDictionary list = new COSDictionary();
    private final COSArray pages = new COSArray();
    private final Set<COSDictionary> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Deque<Node> pending = new ArrayDeque<>();

    private PageList() {}

    /** @return how many pages there are, which {@link PDDocument#getNumberOfPages()} then agrees with */
    static int rebuild(PDDocument document) {
        COSDictionary catalog = document.getDocumentCatalog().getCOSObject();
        PageList result = new PageList();
        COSDictionary root = catalog.getCOSDictionary(COSName.PAGES);
        if (root != null) {
            result.collect(root);
        }
        result.list.setItem(COSName.TYPE, COSName.PAGES);
        result.list.setItem(COSName.KIDS, result.pages);
        result.list.setInt(COSName.COUNT, result.pages.size());
        catalog.setItem(COSName.PAGES, result.list);
        return result.pages.size();
    }

    private void collect(COSDictionary root) {
        pending.push(new Node(root, Map.of()));
        while (!pending.isEmpty()) {
            Node node = pending.pop();
            COSDictionary dictionary = node.dictionary();
            COSArray kids = dictionary.getCOSArray(COSName.KIDS);
            COSName type = dictionary.getCOSName(COSName.TYPE);
            // Viewers disagree on one that is both, so it is taken as both
            boolean isPage = COSName.PAGE.equals(type) || dictionary.containsKey(COSName.CONTENTS)
                    || kids == null && !COSName.PAGES.equals(type);
            if (kids != null && seen.add(dictionary)) {
                addKids(kids, node);
            }
            if (isPage) {
                addPage(node);
            }
        }
    }

    private void addKids(COSArray kids, Node node) {
        Map<COSName, COSBase> inherited = new HashMap<>(node.inherited());
        for (COSName key : INHERITED) {
            COSBase value = node.dictionary().getItem(key);
            if (value != null) {
                inherited.put(key, value);
            }
        }
        // The last goes in first, to come out last
        for (int i = kids.size() - 1; i >= 0; i--) {
            COSBase kid = kids.getObject(i);
            if (kid instanceof COSDictionary dictionary) {
                pending.push(new Node(dictionary, inherited));
            } else if (kid == null) {
                // A page that is missing from the file still has a number
                pending.push(new Node(new COSDictionary(), inherited));
            }
        }
    }

    private void addPage(Node node) {
        COSDictionary page = node.dictionary();
        for (COSName key : INHERITED) {
            if (page.getDictionaryObject(key) == null) {
                COSBase value = node.inherited().get(key);
                page.setItem(key, value != null ? value : fromParents(page, key));
            }
        }
        page.setItem(COSName.TYPE, COSName.PAGE);
        page.removeItem(COSName.KIDS);
        page.setItem(COSName.PARENT, list);
        pages.add(page);
    }

    private static COSBase fromParents(COSDictionary page, COSName key) {
        COSDictionary parent = page.getCOSDictionary(COSName.PARENT, COSName.P);
        for (int i = 0; i < MAX_PARENTS && parent != null; i++) {
            if (parent.getDictionaryObject(key) != null) {
                return parent.getItem(key);
            }
            parent = parent.getCOSDictionary(COSName.PARENT, COSName.P);
        }
        return null;
    }
}
