package qupath.ext.ocr4labels.service;

import net.sourceforge.tess4j.ITessAPI;
import net.sourceforge.tess4j.ITesseract;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.TesseractException;
import net.sourceforge.tess4j.Word;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.ext.ocr4labels.model.BoundingBox;
import qupath.ext.ocr4labels.model.OCRConfiguration;
import qupath.ext.ocr4labels.model.OCRResult;
import qupath.ext.ocr4labels.model.TextBlock;

import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.awt.image.RescaleOp;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * OCR engine that wraps Tess4J for text detection on label images.
 * Handles preprocessing, orientation detection, and text extraction.
 */
public class OCREngine {

    private static final Logger logger = LoggerFactory.getLogger(OCREngine.class);

    private final ITesseract tesseract;
    private boolean initialized = false;
    private String tessdataPath;
    private int currentPageSegMode = ITessAPI.TessPageSegMode.PSM_AUTO;
    // Last page segmentation setup written to the log; logged again only when it changes
    private String loggedSegmentationSetup = null;
    private boolean osdAvailable = false;

    // Staged once per JVM; see applyLiteralTextMode(boolean)
    private static File literalTextConfigFile = null;
    private static boolean literalTextConfigFailed = false;

    /**
     * Creates a new OCR engine instance.
     */
    public OCREngine() {
        this.tesseract = new Tesseract();
    }

    /**
     * Creates an engine around the given Tesseract instance, already initialized. For tests.
     *
     * @param tesseract the instance every call goes through
     */
    OCREngine(ITesseract tesseract) {
        this.tesseract = tesseract;
        this.initialized = true;
    }

    /**
     * Initializes the OCR engine with the specified configuration.
     * Must be called before processing images.
     *
     * @param tessdataPath Path to the tessdata directory containing language files
     * @param language     Language code (e.g., "eng" for English)
     * @throws OCRException if initialization fails
     */
    public synchronized void initialize(String tessdataPath, String language) throws OCRException {
        try {
            this.tessdataPath = tessdataPath;

            // Verify tessdata path exists
            File tessdataDir = new File(tessdataPath);
            if (!tessdataDir.exists() || !tessdataDir.isDirectory()) {
                throw new OCRException("Tessdata directory not found: " + tessdataPath);
            }

            // Check for language file
            File langFile = new File(tessdataDir, language + ".traineddata");
            if (!langFile.exists()) {
                throw new OCRException("Language file not found: " + langFile.getAbsolutePath() +
                        ". Please download " + language + ".traineddata from " +
                        "https://github.com/tesseract-ocr/tessdata");
            }

            tesseract.setDatapath(tessdataPath);
            tesseract.setLanguage(language);

            // Check for OSD (orientation/script detection) data file
            File osdFile = new File(tessdataDir, "osd.traineddata");
            osdAvailable = osdFile.exists();
            if (!osdAvailable) {
                logger.warn("osd.traineddata not found - orientation detection will be disabled. " +
                        "Download from https://github.com/tesseract-ocr/tessdata_fast/raw/main/osd.traineddata");
            }

            // Defaults; every call site overrides these from its OCRConfiguration
            tesseract.setOcrEngineMode(ITessAPI.TessOcrEngineMode.OEM_LSTM_ONLY);
            tesseract.setPageSegMode(ITessAPI.TessPageSegMode.PSM_AUTO);

            initialized = true;
            logger.info("OCR engine initialized with tessdata: {}, language: {}, OSD available: {}",
                    tessdataPath, language, osdAvailable);

        } catch (Exception e) {
            initialized = false;
            throw new OCRException("Failed to initialize OCR engine: " + e.getMessage(), e);
        }
    }

    /**
     * Checks if the engine is initialized and ready to process images.
     */
    public boolean isInitialized() {
        return initialized;
    }

    /**
     * Processes an image and extracts text blocks.
     *
     * @param image  The image to process
     * @param config OCR configuration settings
     * @return OCR result containing detected text blocks
     * @throws OCRException if processing fails
     */
    public synchronized OCRResult processImage(BufferedImage image, OCRConfiguration config) throws OCRException {
        if (!initialized) {
            throw new OCRException("OCR engine not initialized. Call initialize() first.");
        }

        if (image == null) {
            throw new OCRException("Image cannot be null");
        }

        long startTime = System.currentTimeMillis();

        try {
            // Apply configuration
            applyConfiguration(config);

            // Crop image if region specified
            // Inspired by zindy/qupath-extension-ocr region-based OCR support
            // See: https://github.com/zindy/qupath-extension-ocr
            BufferedImage processedImage = image;
            int autoCropOffsetX = 0;
            int autoCropOffsetY = 0;
            if (config.hasCropRegion()) {
                processedImage = cropImage(image, config.getCropRegion());
            } else if (config.isEnablePreprocessing()) {
                // Auto-crop to label region to remove dark slide borders
                Rectangle labelBounds = detectLabelRegion(processedImage);
                if (labelBounds != null) {
                    autoCropOffsetX = labelBounds.x;
                    autoCropOffsetY = labelBounds.y;
                    processedImage = cropImage(image, labelBounds);
                }
            }
            int detectedOrientation = 0;

            // Preprocess image if enabled
            if (config.isEnablePreprocessing()) {
                processedImage = preprocessImage(processedImage, config);
            }

            // Detect and correct orientation if enabled
            if (config.isDetectOrientation()) {
                OrientationResult orientation = detectOrientation(processedImage);
                detectedOrientation = orientation.degrees;
                if (orientation.degrees != 0 && config.isAutoRotate()) {
                    processedImage = rotateImage(processedImage, orientation.degrees);
                    logger.info("Image rotated by {} degrees", orientation.degrees);
                }
            }

            // Extract text blocks
            List<TextBlock> textBlocks = extractTextBlocks(processedImage, config);

            // Offset bounding boxes to original image coordinates if auto-crop was applied
            if (autoCropOffsetX != 0 || autoCropOffsetY != 0) {
                final int dx = autoCropOffsetX;
                final int dy = autoCropOffsetY;
                List<TextBlock> offsetBlocks = new ArrayList<>();
                for (TextBlock tb : textBlocks) {
                    BoundingBox adjusted = tb.getBoundingBox().offset(dx, dy);
                    offsetBlocks.add(new TextBlock(tb.getText(), adjusted,
                            tb.getConfidence(), tb.getType()));
                }
                textBlocks = offsetBlocks;
            }

            long processingTime = System.currentTimeMillis() - startTime;

            OCRResult result = new OCRResult(
                    textBlocks,
                    processingTime,
                    image.getWidth(),
                    image.getHeight(),
                    detectedOrientation
            );

            long lineCount = textBlocks.stream()
                    .filter(b -> b.getType() == TextBlock.BlockType.LINE).count();
            long wordCount = textBlocks.stream()
                    .filter(b -> b.getType() == TextBlock.BlockType.WORD).count();
            logger.info("OCR complete in {}ms: {} lines, {} words detected",
                    processingTime, lineCount, wordCount);
            for (TextBlock tb : textBlocks) {
                logger.debug("  {} [{}%]: '{}'", tb.getType(),
                        tb.getConfidencePercent(), tb.getText());
            }
            return result;

        } catch (TesseractException e) {
            throw new OCRException("Tesseract processing failed: " + e.getMessage(), e);
        }
    }

    /**
     * Performs simple OCR and returns only the full text.
     *
     * @param image  The image to process
     * @param config OCR configuration settings
     * @return Extracted text as a string
     * @throws OCRException if processing fails
     */
    public synchronized String extractText(BufferedImage image, OCRConfiguration config) throws OCRException {
        if (!initialized) {
            throw new OCRException("OCR engine not initialized. Call initialize() first.");
        }

        try {
            applyConfiguration(config);

            BufferedImage processedImage = image;
            if (config.isEnablePreprocessing()) {
                processedImage = preprocessImage(image, config);
            }

            if (config.isDetectOrientation() && config.isAutoRotate()) {
                OrientationResult orientation = detectOrientation(processedImage);
                if (orientation.degrees != 0) {
                    processedImage = rotateImage(processedImage, orientation.degrees);
                }
            }

            return tesseract.doOCR(processedImage).trim();

        } catch (TesseractException e) {
            throw new OCRException("Text extraction failed: " + e.getMessage(), e);
        }
    }

    /**
     * Logs the page segmentation mode Tesseract will use and the orientation settings.
     * Logged once, then again only when it changes.
     */
    private void logSegmentationSetup(OCRConfiguration config) {
        String setup = config.getPageSegMode().describe()
                + "; separate orientation pass: " + (config.isDetectOrientation() ? "on" : "off")
                + ", auto-rotate: " + (config.isAutoRotate() ? "on" : "off")
                + (osdAvailable ? "" : " (osd.traineddata missing, orientation pass skipped)");
        if (!setup.equals(loggedSegmentationSetup)) {
            logger.info("OCR page segmentation: {}", setup);
            loggedSegmentationSetup = setup;
        }
    }

    /**
     * Applies configuration settings to the Tesseract instance.
     * Character whitelist support inspired by zindy/qupath-extension-ocr.
     */
    private void applyConfiguration(OCRConfiguration config) {
        currentPageSegMode = config.getPageSegMode().getValue();
        tesseract.setPageSegMode(currentPageSegMode);
        logSegmentationSetup(config);
        tesseract.setOcrEngineMode(config.getEngineMode().getValue());

        if (config.getLanguage() != null && !config.getLanguage().isEmpty()) {
            tesseract.setLanguage(config.getLanguage());
        }

        // Apply character whitelist if specified
        // Inspired by zindy/qupath-extension-ocr character whitelist support
        // See: https://github.com/zindy/qupath-extension-ocr
        if (config.hasCharacterWhitelist()) {
            tesseract.setVariable("tessedit_char_whitelist", config.getCharacterWhitelist());
            logger.debug("Character whitelist set: '{}'", config.getCharacterWhitelist());
        } else {
            // Clear any previously set whitelist
            tesseract.setVariable("tessedit_char_whitelist", "");
        }

        applyLiteralTextMode(config.isLiteralText());
    }

    /**
     * Switches Tesseract's language dictionaries on or off.
     *
     * <p>The LSTM decoder is a beam search that scores candidate character paths
     * against the language's dictionaries, so it prefers readings that look like real
     * words. Slide labels are accession numbers, sample codes and dates -- none of them
     * dictionary words -- so dictionary correction has no legitimate role here.</p>
     *
     * <p>This is a safeguard, NOT a cure for misread labels. It was added on the theory
     * that punc-dawg was what turned "histology@lji.org" into "histoloawalli.org", and
     * measurement on Tesseract 5.3.4 refuted that: across a blur series the output was
     * byte-identical with dictionaries on and off. The actual cause was
     * {@link #applyAdaptiveThreshold(java.awt.image.BufferedImage)}, applied by the
     * Enhance option, which hard-thresholds away the antialiasing the classifier needs.
     * Do not advertise this switch as fixing that.</p>
     *
     * <p>The dictionaries are loaded during Tesseract's Init, which is why this
     * has to go through a config file rather than {@code setVariable}: Tess4J applies
     * {@code setVariable} entries with {@code TessBaseAPISetVariable} <i>after</i>
     * {@code TessBaseAPIInit1} has already loaded them, so setting them that way is a
     * silent no-op. Config files named at Init are read before the dictionaries load.
     * This is the same mechanism as Tesseract's own bundled {@code configs/ambigs.train},
     * which sets these very parameters the same way (verified against Tesseract 5.3.4).</p>
     *
     * @param literal true to disable the dictionaries
     */
    private void applyLiteralTextMode(boolean literal) {
        if (!literal) {
            tesseract.setConfigs(null);
            logger.debug("Language dictionaries enabled (literal text mode off)");
            return;
        }

        File configFile = getLiteralTextConfigFile();
        if (configFile == null) {
            // Could not stage the config file - fall back to dictionary-based decoding
            // rather than silently pretending literal mode is active.
            tesseract.setConfigs(null);
            logger.warn("Literal text mode requested but the Tesseract config file could not be "
                    + "created - decoding WITH dictionaries instead. Text such as e-mail "
                    + "addresses and sample codes may be corrected toward English words.");
            return;
        }

        tesseract.setConfigs(List.of(configFile.getAbsolutePath()));
        logger.debug("Language dictionaries disabled (literal text mode on) via {}", configFile);
    }

    /**
     * Lazily writes the literal-text Tesseract config file and returns it.
     * Created once per JVM in the temp directory and removed on exit.
     *
     * @return the config file, or null if it could not be written
     */
    private static synchronized File getLiteralTextConfigFile() {
        if (literalTextConfigFile != null && literalTextConfigFile.exists()) {
            return literalTextConfigFile;
        }
        if (literalTextConfigFailed) {
            return null;
        }
        try {
            File file = File.createTempFile("ocr4labels-literal", ".config");
            file.deleteOnExit();
            // Tesseract config syntax: one "name value" pair per line, T/F for booleans.
            String contents = String.join(System.lineSeparator(),
                    "# Written by qupath-extension-ocr4labels - literal text mode.",
                    "# Disables the language model so Tesseract reports the characters it",
                    "# actually saw instead of the nearest dictionary-plausible reading.",
                    "load_system_dawg F",
                    "load_freq_dawg F",
                    "load_punc_dawg F",
                    "load_number_dawg F",
                    "load_bigram_dawg F",
                    "");
            Files.writeString(file.toPath(), contents, StandardCharsets.US_ASCII);
            literalTextConfigFile = file;
            logger.debug("Wrote literal text config to {}", file);
            return file;
        } catch (IOException e) {
            literalTextConfigFailed = true;
            logger.warn("Could not write literal text config file: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Crops the image to the specified region.
     * Inspired by zindy/qupath-extension-ocr region-based OCR support.
     *
     * @param image  The source image
     * @param region The region to crop
     * @return The cropped image, or the original if region is invalid
     */
    private BufferedImage cropImage(BufferedImage image, Rectangle region) {
        if (region == null) {
            return image;
        }

        // Clamp region to image bounds
        int x = Math.max(0, region.x);
        int y = Math.max(0, region.y);
        int width = Math.min(region.width, image.getWidth() - x);
        int height = Math.min(region.height, image.getHeight() - y);

        // Validate dimensions
        if (width <= 0 || height <= 0) {
            logger.warn("Invalid crop region: ({}, {}, {}, {}) for image {}x{} - using full image",
                    region.x, region.y, region.width, region.height,
                    image.getWidth(), image.getHeight());
            return image;
        }

        logger.debug("Cropping image to region: ({}, {}, {}, {})", x, y, width, height);
        return image.getSubimage(x, y, width, height);
    }

    /**
     * Detects the bright label region in a slide label image, returning its bounds
     * so the dark slide/scanner border can be cropped out before OCR.
     *
     * <p>Scans inward from each edge to find where the label begins, defined as
     * rows/columns where a majority of pixels exceed a brightness threshold.</p>
     *
     * @param image The full label image (may include dark borders)
     * @return Rectangle of the label region with inward margin, or null if no significant border
     */
    private Rectangle detectLabelRegion(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();

        // Convert to grayscale values for analysis
        int[] gray = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                gray[y * w + x] = (r + g + b) / 3;
            }
        }

        // Brightness threshold: pixels above this are considered "label" (not border)
        int threshold = 80;
        // A row/column is "label" if this fraction of pixels are bright
        double labelFraction = 0.40;

        // Scan from top to find first label row
        int top = 0;
        for (int y = 0; y < h; y++) {
            int brightCount = 0;
            for (int x = 0; x < w; x++) {
                if (gray[y * w + x] > threshold) brightCount++;
            }
            if ((double) brightCount / w >= labelFraction) {
                top = y;
                break;
            }
        }

        // Scan from bottom
        int bottom = h - 1;
        for (int y = h - 1; y >= top; y--) {
            int brightCount = 0;
            for (int x = 0; x < w; x++) {
                if (gray[y * w + x] > threshold) brightCount++;
            }
            if ((double) brightCount / w >= labelFraction) {
                bottom = y;
                break;
            }
        }

        // Scan from left
        int left = 0;
        for (int x = 0; x < w; x++) {
            int brightCount = 0;
            for (int y = top; y <= bottom; y++) {
                if (gray[y * w + x] > threshold) brightCount++;
            }
            int colHeight = bottom - top + 1;
            if ((double) brightCount / colHeight >= labelFraction) {
                left = x;
                break;
            }
        }

        // Scan from right
        int right = w - 1;
        for (int x = w - 1; x >= left; x--) {
            int brightCount = 0;
            for (int y = top; y <= bottom; y++) {
                if (gray[y * w + x] > threshold) brightCount++;
            }
            int colHeight = bottom - top + 1;
            if ((double) brightCount / colHeight >= labelFraction) {
                right = x;
                break;
            }
        }

        // Check if we actually found a meaningful crop (border must be at least 2% of image)
        int cropW = right - left + 1;
        int cropH = bottom - top + 1;
        double removedFraction = 1.0 - ((double)(cropW * cropH) / (w * h));

        if (removedFraction < 0.02) {
            logger.debug("Auto-crop: no significant border detected, using full image");
            return null;
        }

        // Add a small margin inside the label to avoid edge artifacts
        int margin = Math.max(2, Math.min(cropW, cropH) / 100);
        left = Math.min(left + margin, right);
        top = Math.min(top + margin, bottom);
        right = Math.max(right - margin, left);
        bottom = Math.max(bottom - margin, top);

        cropW = right - left + 1;
        cropH = bottom - top + 1;

        logger.info("Auto-crop: removed dark border, label region ({},{}) {}x{} from {}x{} image",
                left, top, cropW, cropH, w, h);

        return new Rectangle(left, top, cropW, cropH);
    }

    /**
     * Preprocesses the image to improve OCR accuracy.
     */
    private BufferedImage preprocessImage(BufferedImage image, OCRConfiguration config) {
        BufferedImage result = image;

        // Convert to grayscale if needed
        if (result.getType() != BufferedImage.TYPE_BYTE_GRAY) {
            BufferedImage grayImage = new BufferedImage(
                    result.getWidth(), result.getHeight(), BufferedImage.TYPE_BYTE_GRAY);
            Graphics2D g = grayImage.createGraphics();
            g.drawImage(result, 0, 0, null);
            g.dispose();
            result = grayImage;
        }

        // Enhance contrast if enabled - use adaptive thresholding
        if (config.isEnhanceContrast()) {
            result = applyAdaptiveThreshold(result);
        }

        return result;
    }

    /**
     * Applies adaptive thresholding to improve text contrast.
     * This is much better than simple contrast enhancement for OCR.
     */
    private BufferedImage applyAdaptiveThreshold(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();

        // Use a block size relative to image size, minimum 15
        int blockSize = Math.max(15, Math.min(width, height) / 20);
        if (blockSize % 2 == 0) blockSize++; // Must be odd

        BufferedImage result = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);

        // Get pixel data
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int rgb = image.getRGB(x, y);
                int gray = (rgb >> 16) & 0xFF; // Already grayscale, just get one channel
                pixels[y * width + x] = gray;
            }
        }

        // Apply adaptive threshold using mean of local neighborhood
        int halfBlock = blockSize / 2;
        int offset = 10; // Threshold offset - adjust sensitivity

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                // Calculate local mean
                int sum = 0;
                int count = 0;

                for (int dy = -halfBlock; dy <= halfBlock; dy++) {
                    for (int dx = -halfBlock; dx <= halfBlock; dx++) {
                        int nx = x + dx;
                        int ny = y + dy;

                        if (nx >= 0 && nx < width && ny >= 0 && ny < height) {
                            sum += pixels[ny * width + nx];
                            count++;
                        }
                    }
                }

                int localMean = sum / count;
                int pixelValue = pixels[y * width + x];

                // Apply threshold: if pixel is darker than local mean minus offset, make it black
                int outputValue = (pixelValue < localMean - offset) ? 0 : 255;
                result.setRGB(x, y, (outputValue << 16) | (outputValue << 8) | outputValue);
            }
        }

        logger.debug("Applied adaptive threshold with block size {}", blockSize);
        return result;
    }

    /**
     * Enhances image contrast using a simple rescale operation.
     * Kept as alternative to adaptive thresholding.
     */
    private BufferedImage enhanceContrast(BufferedImage image) {
        // Scale factor of 1.2 increases contrast, offset of 0 maintains brightness
        RescaleOp rescaleOp = new RescaleOp(1.2f, 0, null);
        return rescaleOp.filter(image, null);
    }

    /**
     * Detects the orientation of text in the image.
     */
    private OrientationResult detectOrientation(BufferedImage image) {
        // Skip if OSD data not available
        if (!osdAvailable) {
            logger.debug("Skipping orientation detection - osd.traineddata not available");
            return new OrientationResult(0, 0.0f);
        }

        try {
            // Use Tesseract's OSD mode to detect orientation
            int originalPsm = currentPageSegMode;
            tesseract.setPageSegMode(ITessAPI.TessPageSegMode.PSM_OSD_ONLY);

            String osdResult = tesseract.doOCR(image);

            // Restore original PSM
            tesseract.setPageSegMode(originalPsm);
            currentPageSegMode = originalPsm;

            // Parse orientation from OSD output
            // Output contains lines like "Orientation in degrees: 90"
            int orientation = 0;
            for (String line : osdResult.split("\n")) {
                if (line.contains("Orientation in degrees:")) {
                    String[] parts = line.split(":");
                    if (parts.length > 1) {
                        orientation = Integer.parseInt(parts[1].trim());
                    }
                    break;
                }
            }

            logger.debug("Detected orientation: {} degrees", orientation);
            return new OrientationResult(orientation, 1.0f);

        } catch (Exception e) {
            logger.warn("Orientation detection failed, assuming upright: {}", e.getMessage());
            return new OrientationResult(0, 0.0f);
        }
    }

    /**
     * Rotates an image by the specified degrees (must be 0, 90, 180, or 270).
     */
    private BufferedImage rotateImage(BufferedImage image, int degrees) {
        // Normalize to 0, 90, 180, 270
        degrees = ((degrees % 360) + 360) % 360;

        if (degrees == 0) {
            return image;
        }

        int width = image.getWidth();
        int height = image.getHeight();

        // For 90 or 270 degree rotation, swap width and height
        int newWidth = (degrees == 90 || degrees == 270) ? height : width;
        int newHeight = (degrees == 90 || degrees == 270) ? width : height;

        BufferedImage rotated = new BufferedImage(newWidth, newHeight, image.getType());
        Graphics2D g2d = rotated.createGraphics();

        // Set up the rotation transform
        AffineTransform transform = new AffineTransform();

        switch (degrees) {
            case 90:
                transform.translate(newWidth, 0);
                transform.rotate(Math.PI / 2);
                break;
            case 180:
                transform.translate(newWidth, newHeight);
                transform.rotate(Math.PI);
                break;
            case 270:
                transform.translate(0, newHeight);
                transform.rotate(-Math.PI / 2);
                break;
        }

        g2d.setTransform(transform);
        g2d.drawImage(image, 0, 0, null);
        g2d.dispose();

        return rotated;
    }

    /**
     * Extracts text blocks with bounding boxes from the image.
     */
    private List<TextBlock> extractTextBlocks(BufferedImage image, OCRConfiguration config)
            throws TesseractException {

        List<TextBlock> blocks = new ArrayList<>();

        // Get words with bounding boxes
        List<Word> words = tesseract.getWords(image, ITessAPI.TessPageIteratorLevel.RIL_WORD);

        for (Word word : words) {
            String text = word.getText();
            if (text == null || text.trim().isEmpty()) {
                continue;
            }

            Rectangle rect = word.getBoundingBox();
            float confidence = word.getConfidence() / 100.0f; // Convert from 0-100 to 0-1

            // Filter by minimum confidence
            if (confidence < config.getMinConfidence()) {
                logger.debug("Skipping low-confidence word: '{}' ({}%)", text, confidence * 100);
                continue;
            }

            BoundingBox bbox = new BoundingBox(rect.x, rect.y, rect.width, rect.height);
            TextBlock block = TextBlock.word(text.trim(), bbox, confidence);
            blocks.add(block);
        }

        // Also try to get lines for better grouping
        try {
            List<TextBlock> lineBlocks = new ArrayList<>();
            List<Word> lines = tesseract.getWords(image, ITessAPI.TessPageIteratorLevel.RIL_TEXTLINE);
            for (Word line : lines) {
                String text = line.getText();
                if (text == null || text.trim().isEmpty()) {
                    continue;
                }

                Rectangle rect = line.getBoundingBox();
                float confidence = line.getConfidence() / 100.0f;

                if (confidence >= config.getMinConfidence()) {
                    BoundingBox bbox = new BoundingBox(rect.x, rect.y, rect.width, rect.height);
                    TextBlock block = TextBlock.line(text.trim(), bbox, confidence);
                    lineBlocks.add(block);
                }
            }

            // Deduplicate LINE blocks: Tesseract can return the same text line
            // multiple times with overlapping bounding boxes from different
            // paragraph/block segmentations. Keep the higher-confidence version.
            List<TextBlock> dedupedLines = deduplicateTextBlocks(lineBlocks);
            if (dedupedLines.size() < lineBlocks.size()) {
                logger.info("Deduplicated LINE blocks: {} -> {}", lineBlocks.size(), dedupedLines.size());
            }
            List<TextBlock> splitLines = LineSplitter.split(dedupedLines, new ArrayList<>(blocks));
            if (splitLines.size() > dedupedLines.size()) {
                logger.info("Split LINE blocks at column gaps: {} -> {}", dedupedLines.size(), splitLines.size());
            }
            blocks.addAll(splitLines);
        } catch (Exception e) {
            logger.debug("Could not extract lines: {}", e.getMessage());
        }

        return blocks;
    }

    /**
     * Removes duplicate text blocks that have substantially overlapping bounding boxes.
     * Two blocks are considered duplicates if their bounding boxes overlap by more than
     * 50% of the smaller block's area. When duplicates are found, the block with higher
     * confidence is kept.
     */
    private List<TextBlock> deduplicateTextBlocks(List<TextBlock> blocks) {
        if (blocks.size() <= 1) {
            return blocks;
        }

        List<TextBlock> result = new ArrayList<>();
        boolean[] merged = new boolean[blocks.size()];

        for (int i = 0; i < blocks.size(); i++) {
            if (merged[i]) continue;

            TextBlock best = blocks.get(i);
            for (int j = i + 1; j < blocks.size(); j++) {
                if (merged[j]) continue;

                TextBlock other = blocks.get(j);
                BoundingBox a = best.getBoundingBox();
                BoundingBox b = other.getBoundingBox();

                if (a != null && b != null && a.intersects(b)) {
                    // Calculate intersection area
                    int ix = Math.max(a.getX(), b.getX());
                    int iy = Math.max(a.getY(), b.getY());
                    int ix2 = Math.min(a.getMaxX(), b.getMaxX());
                    int iy2 = Math.min(a.getMaxY(), b.getMaxY());
                    int overlapArea = Math.max(0, ix2 - ix) * Math.max(0, iy2 - iy);

                    int smallerArea = Math.min(a.getArea(), b.getArea());
                    if (smallerArea > 0 && overlapArea > smallerArea * 0.5) {
                        // Significant overlap - keep the higher confidence one
                        merged[j] = true;
                        if (other.getConfidence() > best.getConfidence()) {
                            best = other;
                        }
                        logger.debug("Removed duplicate block: '{}'", other.getText());
                    }
                }
            }
            result.add(best);
        }

        return result;
    }

    /**
     * Releases resources held by this engine.
     */
    public void dispose() {
        initialized = false;
        logger.debug("OCR engine disposed");
    }

    /**
     * Gets the path to tessdata directory.
     */
    public String getTessdataPath() {
        return tessdataPath;
    }

    /**
     * Checks if orientation/script detection (OSD) is available.
     * Requires osd.traineddata file in tessdata directory.
     */
    public boolean isOsdAvailable() {
        return osdAvailable;
    }

    /**
     * Result of orientation detection.
     */
    private static class OrientationResult {
        final int degrees;
        final float confidence;

        OrientationResult(int degrees, float confidence) {
            this.degrees = degrees;
            this.confidence = confidence;
        }
    }

    /**
     * Exception for OCR-related errors.
     */
    public static class OCRException extends Exception {
        public OCRException(String message) {
            super(message);
        }

        public OCRException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
