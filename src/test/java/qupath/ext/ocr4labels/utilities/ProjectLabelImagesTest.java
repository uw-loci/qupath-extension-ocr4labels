package qupath.ext.ocr4labels.utilities;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import qupath.ext.ocr4labels.model.LabelExtractionConfig;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.WrappedBufferedImageServer;

class ProjectLabelImagesTest {

    private final AtomicInteger opened = new AtomicInteger();
    private final AtomicInteger closed = new AtomicInteger();
    private final Map<String, List<String>> associatedByEntry = new HashMap<>();

    /** A server whose associated images are the given names and whose close() is counted. */
    @SuppressWarnings("unchecked")
    private ImageServer<BufferedImage> server(List<String> associated) {
        var delegate = new WrappedBufferedImageServer("test", new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB));
        return (ImageServer<BufferedImage>) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ImageServer.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getAssociatedImageList":
                            return associated;
                        case "getAssociatedImage":
                            return new BufferedImage(20, 10, BufferedImage.TYPE_INT_RGB);
                        case "close":
                            closed.incrementAndGet();
                            return null;
                        default:
                            try {
                                return method.invoke(delegate, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                    }
                });
    }

    private ImageData<?> open(String entry) throws IOException {
        if (entry.startsWith("broken")) {
            throw new IOException("cannot read " + entry);
        }
        opened.incrementAndGet();
        return new ImageData<>(server(associatedByEntry.get(entry)));
    }

    private ProjectLabelImages.Scan<String> scan(List<String> entries, LabelExtractionConfig extraction) {
        return ProjectLabelImages.findEntriesWithLabels(entries, this::open, extraction, e -> e, () -> false);
    }

    @Test
    void scanFindsLabelsAndClosesEveryServerItOpened() {
        associatedByEntry.put("a", List.of("label", "macro"));
        associatedByEntry.put("b", List.of("macro"));
        associatedByEntry.put("c", List.of());
        var scan = scan(List.of("a", "b", "c"), null);
        assertEquals(List.of("a"), scan.withLabels());
        assertEquals(3, opened.get());
        assertEquals(3, closed.get(), "every opened server must be closed");
    }

    @Test
    void scanCountsTheExtractionSource() {
        associatedByEntry.put("a", List.of("label"));
        associatedByEntry.put("b", List.of("Macro"));
        var scan = scan(List.of("a", "b"), new LabelExtractionConfig("macro", 0, 0, 0, 0, 0, false, false));
        assertEquals(List.of("a", "b"), scan.withLabels());
        assertEquals(2, closed.get());
    }

    @Test
    void scanReportsEntriesThatCouldNotBeRead() {
        associatedByEntry.put("a", List.of("label"));
        var scan = scan(List.of("broken1", "a", "broken2"), null);
        assertEquals(List.of("a"), scan.withLabels());
        assertEquals(List.of("broken1", "broken2"), scan.unreadable());
    }

    @Test
    void scanStopsWhenCancelled() {
        associatedByEntry.put("a", List.of("label"));
        associatedByEntry.put("b", List.of("label"));
        var scan = ProjectLabelImages.findEntriesWithLabels(
                List.of("a", "b"), this::open, null, e -> e, () -> opened.get() >= 1);
        assertEquals(List.of("a"), scan.withLabels());
        assertEquals(1, opened.get());
    }

    @Test
    void loadReturnsTheLabelAndClosesTheServer() throws Exception {
        associatedByEntry.put("a", List.of("label"));
        BufferedImage label = ProjectLabelImages.loadLabelImage("a", this::open, null);
        assertNotNull(label);
        assertEquals(20, label.getWidth());
        assertEquals(1, closed.get(), "the opened server must be closed");
    }

    @Test
    void loadWithoutALabelReturnsNullAndClosesTheServer() throws Exception {
        associatedByEntry.put("a", List.of());
        assertNull(ProjectLabelImages.loadLabelImage("a", this::open, null));
        assertEquals(1, closed.get());
    }
}
