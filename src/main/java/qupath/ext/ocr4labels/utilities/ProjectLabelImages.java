package qupath.ext.ocr4labels.utilities;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.ext.ocr4labels.model.LabelExtractionConfig;
import qupath.lib.images.ImageData;

/**
 * Reads label images from project entries. Each entry's image data is opened, used and
 * closed here; call from a background thread.
 */
public final class ProjectLabelImages {

    private static final Logger logger = LoggerFactory.getLogger(ProjectLabelImages.class);

    private ProjectLabelImages() {}

    /**
     * Opens the image data of an entry.
     *
     * @param <E> the entry type
     */
    @FunctionalInterface
    public interface Opener<E> {
        /**
         * @param entry the entry to open
         * @return its image data, or null if it has none
         * @throws Exception if the entry cannot be read
         */
        ImageData<?> open(E entry) throws Exception;
    }

    /**
     * Result of scanning entries for label images.
     *
     * @param <E> the entry type
     * @param withLabels entries that have a label image, in scan order
     * @param unreadable entries whose image data could not be read
     */
    public record Scan<E>(List<E> withLabels, List<E> unreadable) {}

    /**
     * Finds the entries that have a label image.
     *
     * @param <E> the entry type
     * @param entries the entries to check
     * @param opener opens an entry's image data
     * @param extraction when not null, entries holding its source image also count
     * @param nameOf the entry name used in log messages
     * @param cancelled polled before each entry; the scan stops early when it returns true
     * @return the entries with a label image and the entries that could not be read
     */
    public static <E> Scan<E> findEntriesWithLabels(
            Collection<? extends E> entries,
            Opener<E> opener,
            LabelExtractionConfig extraction,
            Function<? super E, String> nameOf,
            BooleanSupplier cancelled) {
        List<E> withLabels = new ArrayList<>();
        List<E> unreadable = new ArrayList<>();
        String extractionSource = extraction != null ? extraction.getSourceImageName() : null;
        for (E entry : entries) {
            if (cancelled.getAsBoolean()) {
                break;
            }
            try (ImageData<?> imageData = opener.open(entry)) {
                if (imageData == null) continue;
                if (LabelImageUtility.isLabelImageAvailable(imageData)) {
                    withLabels.add(entry);
                } else if (extractionSource != null) {
                    var names = imageData.getServer().getAssociatedImageList();
                    if (names != null && names.stream().anyMatch(n -> n.equalsIgnoreCase(extractionSource))) {
                        withLabels.add(entry);
                    }
                }
            } catch (Exception e) {
                unreadable.add(entry);
                logger.warn("Could not read image '{}' to look for a label image", nameOf.apply(entry), e);
            }
        }
        return new Scan<>(withLabels, unreadable);
    }

    /**
     * Loads the label image of one entry.
     *
     * @param <E> the entry type
     * @param entry the entry to read
     * @param opener opens the entry's image data
     * @param extraction when not null, tried first to build the label from its source image
     * @return the label image, or null if the entry has none
     * @throws Exception if the entry cannot be read
     */
    public static <E> BufferedImage loadLabelImage(E entry, Opener<E> opener, LabelExtractionConfig extraction)
            throws Exception {
        try (ImageData<?> imageData = opener.open(entry)) {
            if (imageData == null) {
                return null;
            }
            if (extraction != null) {
                BufferedImage extracted = LabelImageUtility.retrieveImageWithExtraction(imageData, extraction);
                if (extracted != null) {
                    return extracted;
                }
            }
            if (LabelImageUtility.isLabelImageAvailable(imageData)) {
                return LabelImageUtility.retrieveLabelImage(imageData);
            }
            return null;
        }
    }
}
