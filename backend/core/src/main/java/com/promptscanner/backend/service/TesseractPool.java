package com.promptscanner.backend.service;

import com.sun.jna.Pointer;
import net.sourceforge.tess4j.ITessAPI;
import net.sourceforge.tess4j.TessAPI;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.TesseractException;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.IntBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;

/**
 * Tesseract engines that stay loaded between calls, shared by all request threads.
 *
 * <p>Tess4J's {@link Tesseract} loads the language model at the start of every
 * call and frees it at the end. On a 0.1-CPU host that took seconds per call, and
 * comparing invisible text makes hundreds of calls, so a scan ran for minutes. An
 * engine here loads the model once and keeps it.
 *
 * <p>Engines used to be one per request thread, which kept a loaded model alive
 * for every thread Tomcat had ever used, so memory grew with each new thread
 * until the 512 MB host was killed. Here an engine is created only when none is
 * free, so there are only as many as scans run at once.
 *
 * <p>A read is also given the time it may take. Tesseract cannot be stopped from
 * outside, so a time limit checked between calls was overrun by a whole call: one
 * scanned page took 70 seconds on the host. Tesseract's own deadline stops it.
 */
final class TesseractPool implements AutoCloseable {

    private static final AtomicBoolean unavailableReported = new AtomicBoolean();

    /**
     * Logs that the native library could not be loaded: once, briefly, with how
     * to fix it. It fails the same way for every image of every file, and the
     * loader's own message lists every path it tried.
     */
    static void reportUnavailable(Logger log, LinkageError e) {
        if (unavailableReported.compareAndSet(false, true)) {
            String reason = e.getMessage() == null ? ""
                    : e.getMessage().lines().findFirst().orElse("").strip().replaceAll(":$", "");
            log.warn("OCR is unavailable, so text in images will not be read ({}: {}). Install Tesseract to "
                    + "turn it on: brew install tesseract, or apt install tesseract-ocr.",
                    e.getClass().getSimpleName(), reason.length() > 200 ? reason.substring(0, 200) + "…" : reason);
        } else {
            log.debug("OCR unavailable: {}", e.toString());
        }
    }

    /** The library's own default: reads the image as one block of text. */
    static final int SINGLE_BLOCK = net.sourceforge.tess4j.ITessAPI.TessPageSegMode.PSM_SINGLE_BLOCK;

    /** Tesseract stopped at its deadline before it finished the image. */
    static final class OutOfTime extends Exception {
        OutOfTime() {
            super("OCR ran out of time", null, false, false);
        }
    }

    /** A word and its box in pixels. */
    record Word(String text, Rectangle box) {}

    @FunctionalInterface
    interface Work<T> {
        T run(Engine engine) throws TesseractException, OutOfTime;
    }

    private final String dataPath;
    private final ConcurrentLinkedDeque<Engine> idle = new ConcurrentLinkedDeque<>();

    TesseractPool(String dataPath) {
        this.dataPath = dataPath;
    }

    /** Runs {@code work} on a free engine set to {@code pageSegMode}. */
    <T> T with(int pageSegMode, Work<T> work) throws TesseractException, OutOfTime {
        Engine engine = idle.pollFirst();
        if (engine == null) {
            engine = new Engine(dataPath);
        }
        boolean healthy = false;
        try {
            engine.setPageSegMode(pageSegMode);
            T result = work.run(engine);
            healthy = true;
            return result;
        } catch (OutOfTime e) {
            healthy = true;
            throw e;
        } finally {
            if (healthy) {
                idle.offerFirst(engine);
            } else {
                // A failed call may leave the engine half set up; start afresh next time
                engine.close();
            }
        }
    }

    /** How many engines are loaded and free, for tests. */
    int idleCount() {
        return idle.size();
    }

    @Override
    public void close() {
        Engine engine;
        while ((engine = idle.pollFirst()) != null) {
            engine.close();
        }
    }

    static final class Engine extends Tesseract {
        private boolean loaded;
        private int pageSegMode = SINGLE_BLOCK;

        private Engine(String dataPath) {
            setDatapath(dataPath);
            // Tesseract prints notes such as "Estimating resolution as 342" to
            // stderr, which would land in the middle of the command-line report
            setVariable("debug_file", System.getProperty("os.name", "").startsWith("Windows") ? "NUL" : "/dev/null");
        }

        /** The image's text, or {@link OutOfTime} if reading it takes longer than {@code timeLeft}. */
        String readText(BufferedImage image, Duration timeLeft) throws TesseractException, OutOfTime {
            try {
                recognize(image, timeLeft);
                Pointer text = getAPI().TessBaseAPIGetUTF8Text(getHandle());
                if (text == null) {
                    return "";
                }
                try {
                    return text.getString(0, "UTF-8");
                } finally {
                    getAPI().TessDeleteText(text);
                }
            } finally {
                dispose();
            }
        }

        /** The image's words and their boxes, or {@link OutOfTime} as for {@link #readText}. */
        List<Word> readWords(BufferedImage image, Duration timeLeft) throws TesseractException, OutOfTime {
            try {
                recognize(image, timeLeft);
                TessAPI api = getAPI();
                int level = ITessAPI.TessPageIteratorLevel.RIL_WORD;
                List<Word> words = new ArrayList<>();
                ITessAPI.TessResultIterator results = api.TessBaseAPIGetIterator(getHandle());
                if (results == null) {
                    return words;
                }
                try {
                    ITessAPI.TessPageIterator page = api.TessResultIteratorGetPageIterator(results);
                    api.TessPageIteratorBegin(page);
                    do {
                        Pointer text = api.TessResultIteratorGetUTF8Text(results, level);
                        if (text == null) {
                            continue;
                        }
                        String word;
                        try {
                            word = text.getString(0, "UTF-8");
                        } finally {
                            api.TessDeleteText(text);
                        }
                        IntBuffer left = IntBuffer.allocate(1);
                        IntBuffer top = IntBuffer.allocate(1);
                        IntBuffer right = IntBuffer.allocate(1);
                        IntBuffer bottom = IntBuffer.allocate(1);
                        api.TessPageIteratorBoundingBox(page, level, left, top, right, bottom);
                        words.add(new Word(word, new Rectangle(left.get(0), top.get(0),
                                right.get(0) - left.get(0), bottom.get(0) - top.get(0))));
                    } while (api.TessPageIteratorNext(page, level) == ITessAPI.TRUE);
                } finally {
                    api.TessResultIteratorDelete(results);
                }
                return words;
            } finally {
                dispose();
            }
        }

        private void recognize(BufferedImage image, Duration timeLeft) throws TesseractException, OutOfTime {
            long millis = timeLeft.toMillis();
            if (millis <= 0) {
                throw new OutOfTime();
            }
            init();
            setVariables();
            try {
                setImage(image);
            } catch (IOException e) {
                throw new TesseractException(e);
            }
            TessAPI api = getAPI();
            ITessAPI.ETEXT_DESC monitor = api.TessMonitorCreate();
            try {
                api.TessMonitorSetDeadlineMSecs(monitor, (int) Math.min(millis, Integer.MAX_VALUE));
                if (api.TessBaseAPIRecognize(getHandle(), monitor) != 0) {
                    throw new OutOfTime();
                }
            } finally {
                api.TessMonitorDelete(monitor);
            }
        }

        @Override
        public void setPageSegMode(int mode) {
            super.setPageSegMode(mode);
            pageSegMode = mode;
        }

        @Override
        protected void init() {
            if (!loaded) {
                super.init();
                loaded = true;
            }
            // init() applies the mode only when the model loads, so a mode set
            // for this call has to be applied here
            getAPI().TessBaseAPISetPageSegMode(getHandle(), pageSegMode);
        }

        @Override
        protected void dispose() {
            // Called after every recognition: free that page's results, keep the model
            if (loaded) {
                getAPI().TessBaseAPIClear(getHandle());
            }
        }

        void close() {
            if (loaded) {
                loaded = false;
                super.dispose();
            }
        }
    }
}
