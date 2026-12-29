package com.promptscanner.backend.service;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class SeeThroughImageTest {

    /** An image 30 by 10 whose every row repeats {@code pixels}. */
    private static BufferedImage striped(int... pixels) {
        BufferedImage image = new BufferedImage(30, 10, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 10; y++) {
            for (int x = 0; x < 30; x++) {
                image.setRGB(x, y, pixels[x % pixels.length]);
            }
        }
        return image;
    }

    /** The grey levels at the start of each view. */
    private static List<List<Integer>> views(int count, BufferedImage image) {
        return SeeThroughImage.views(image).stream()
                .map(view -> IntStream.range(0, count).mapToObj(x -> view.getRaster().getSample(x, 0, 0)).toList())
                .toList();
    }

    @Test
    void anImageThatIsSolidIsReadAsItIs() {
        for (int type : new int[] {BufferedImage.TYPE_INT_RGB, BufferedImage.TYPE_BYTE_BINARY}) {
            BufferedImage image = new BufferedImage(4, 4, type);
            assertEquals(List.of(image), SeeThroughImage.views(image));
        }
        BufferedImage solid = striped(0xFF123456, 0xFFFFFFFF);
        assertEquals(List.of(solid), SeeThroughImage.views(solid));
    }

    @Test
    void darkLettersOnNothingAreReadOnWhite() {
        assertEquals(List.of(List.of(255, 0)), views(2, striped(0x00000000, 0xFF000000)));
        // Empty parts are stored as white by some software
        assertEquals(List.of(List.of(255, 0)), views(2, striped(0x00FFFFFF, 0xFF000000)));
    }

    @Test
    void lightLettersOnNothingAreReadOnBlack() {
        assertEquals(List.of(List.of(0, 255)), views(2, striped(0x00000000, 0xFFFFFFFF)));
    }

    @Test
    void lettersOfBothKindsAreReadOnBoth() {
        assertEquals(List.of(List.of(255, 0, 255, 255), List.of(0, 0, 0, 255)),
                views(4, striped(0x00000000, 0xFF000000, 0x00000000, 0xFFFFFFFF)));
    }

    /** Nobody sees them on the page, but software that takes the image out of the file may. */
    @Test
    void lettersInTheSeeThroughPartAreRead() {
        assertEquals(List.of(List.of(255, 0)), views(2, striped(0x00FFFFFF, 0x00000000)));
        // Faintly there: 10 of 255
        assertEquals(List.of(List.of(255, 245), List.of(255, 0)), views(2, striped(0x0AFFFFFF, 0x0A000000)));
    }

    @Test
    void faintLettersAreRead() {
        assertEquals(List.of(List.of(255, 225)), views(2, striped(0x00000000, 0x1E000000)));
        // And in full, as their own white tells them from the black around them
        assertEquals(List.of(List.of(0, 30), List.of(0, 255)), views(2, striped(0x00000000, 0x1EFFFFFF)));
    }

    /** Most see-through images in real documents, and it would read the same each way. */
    @Test
    void aSolidPictureWithAClearMarginIsReadOnce() {
        BufferedImage picture = new BufferedImage(60, 40, BufferedImage.TYPE_INT_ARGB);
        for (int y = 5; y < 35; y++) {
            for (int x = 5; x < 55; x++) {
                picture.setRGB(x, y, x % 2 == 0 ? 0xFFFFFFFF : 0xFF000000);
            }
        }
        assertEquals(1, SeeThroughImage.views(picture).size());
    }

    @Test
    void anImageWithNothingInItIsNotRead() {
        assertEquals(List.of(), SeeThroughImage.views(striped(0x00000000)));
    }
}
