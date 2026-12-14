package qupath.ext.ocr4labels.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.awt.image.BufferedImage;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.sourceforge.tess4j.ITesseract;
import org.junit.jupiter.api.Test;
import qupath.ext.ocr4labels.model.OCRConfiguration;

class OCREngineConcurrencyTest {

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();
    private final AtomicInteger settingsChangedDuringRead = new AtomicInteger();
    private volatile int pageSegMode;

    /** Stands in for the shared Tesseract instance: one page segmentation mode, slow reads. */
    private ITesseract sharedInstance() {
        return (ITesseract) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ITesseract.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "setPageSegMode":
                            pageSegMode = (Integer) args[0];
                            return null;
                        case "getWords":
                            int now = inFlight.incrementAndGet();
                            maxInFlight.accumulateAndGet(now, Math::max);
                            int modeAtStart = pageSegMode;
                            Thread.sleep(15);
                            if (pageSegMode != modeAtStart) {
                                settingsChangedDuringRead.incrementAndGet();
                            }
                            inFlight.decrementAndGet();
                            return new ArrayList<>();
                        case "doOCR":
                            return "";
                        default:
                            return null;
                    }
                });
    }

    @Test
    void callsFromTwoThreadsDoNotOverlapOnTheSharedInstance() throws Exception {
        OCREngine engine = new OCREngine(sharedInstance());
        BufferedImage image = new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB);
        List<OCRConfiguration> configs = List.of(
                config(OCRConfiguration.PageSegMode.SINGLE_LINE), config(OCRConfiguration.PageSegMode.SINGLE_BLOCK));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (OCRConfiguration config : configs) {
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < 10; i++) {
                    engine.processImage(image, config);
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> future : futures) {
            future.get(60, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertEquals(1, maxInFlight.get(), "calls into the shared Tesseract instance at the same time");
        assertEquals(0, settingsChangedDuringRead.get(), "page segmentation mode changed by another call mid-read");
    }

    private static OCRConfiguration config(OCRConfiguration.PageSegMode mode) {
        return OCRConfiguration.builder()
                .pageSegMode(mode)
                .enablePreprocessing(false)
                .detectOrientation(false)
                .literalText(false)
                .build();
    }
}
