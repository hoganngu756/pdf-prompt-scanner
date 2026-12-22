package com.promptscanner.backend.service;

/**
 * A piece of the scanned text and where it came from, so a rule match can be
 * reported with its place in the document.
 *
 * @param location where the text was found: a page, a bookmark, an attachment.
 *                 Can contain names taken from the document, so it is untrusted.
 * @param text     the text itself, as extracted
 */
public record TextSection(String location, String text) {}
