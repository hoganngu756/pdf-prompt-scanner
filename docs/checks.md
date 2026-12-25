# What each check looks for

The scanner first extracts everything an AI could read from the PDF: page text, metadata, annotations, bookmarks, form fields (including Adobe's XFA forms), the text in scripts, attached text files, and text in images (via OCR). It then runs up to four checks.

## Visual obfuscation

Text a person can't see because it is:

- invisible, transparent, near-white, or the same color as its background
- under 3pt, or squashed to a sliver
- placed off the page, clipped out of view, or on a hidden layer
- covered by a shape, image, stamp or other text, including failed redactions
- written in invisible Unicode characters

## Document structure

- Instructions in metadata, annotations, bookmarks, form fields or attachments
- Any text in annotations that are hidden from view
- Obfuscated JavaScript, actions that launch programs or send data out, and hidden links

## Heuristic rules (optional)

Known injection phrases from [`heuristic-rules.yml`](../backend/core/src/main/resources/heuristic-rules.yml), even when disguised with spacing or lookalike letters.

## AI analysis (optional)

Reworded or new attacks that no rule covers, judged by Gemini. This sends the document's text to Google.

## Known gaps

Some hiding isn't caught yet, such as dark text that matches a gradient or image. The benchmark lists all the [known gaps](../benchmark/README.md#known-gaps).
