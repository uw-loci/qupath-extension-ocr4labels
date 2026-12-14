import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.stage.Stage;
import javafx.stage.Window;
import javax.imageio.ImageIO;
import qupath.ext.ocr4labels.service.OCREngine;
import qupath.ext.ocr4labels.ui.BatchOCRDialog;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.servers.ImageServers;
import qupath.lib.projects.Project;
import qupath.lib.projects.Projects;

/**
 * Opens the Batch OCR dialog on a project and checks that the search for label images
 * runs off the FX thread with a visible busy state and leaves no image file open.
 *
 * <p>args: workDir [imageCount]. The project and its images are created under workDir.
 */
public final class Ocr4LabelsBatchScanScenario {

    private static int failures = 0;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + what);
        if (!ok) failures++;
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.out.println("[FAIL] scenario aborted: " + t);
            System.exit(2);
        }
    }

    private static void run(String[] args) throws Exception {
        Path work = Path.of(args[0]);
        int count = args.length > 1 ? Integer.parseInt(args[1]) : 40;
        Path images = work.resolve("images");
        Path projectDir = work.resolve("project");
        Files.createDirectories(images);
        Files.createDirectories(projectDir);

        startFx();
        QuPathGUI qupath = onFx(QuPathGUI::createHiddenInstance);

        Project<BufferedImage> project = Projects.createProject(projectDir.toFile(), BufferedImage.class);
        for (int i = 0; i < count; i++) {
            File file = images.resolve("slide_" + i + ".tif").toFile();
            BufferedImage img = new BufferedImage(1024, 1024, BufferedImage.TYPE_INT_RGB);
            img.setRGB(i, i, 0xFFFFFF);
            ImageIO.write(img, "tiff", file);
            try (var server = ImageServers.buildServer(file.toURI())) {
                project.addImage(server.getBuilder());
            }
        }
        project.syncChanges();
        onFx(() -> {
            qupath.setProject(project);
            return null;
        });
        System.out.println("[INFO] project with " + project.getImageList().size() + " images; open image files before: "
                + openFilesUnder(images));

        long t0 = System.nanoTime();
        onFx(() -> {
            BatchOCRDialog.show(qupath, new OCREngine());
            return null;
        });
        long fxBlockedMs = (System.nanoTime() - t0) / 1_000_000;
        String[] atShow = onFx(Ocr4LabelsBatchScanScenario::readState);
        System.out.println("[INFO] show() held the FX thread for " + fxBlockedMs + " ms; status at return: '"
                + atShow[0] + "', progress visible: " + atShow[1]);
        check(atShow[0].startsWith("Looking for label images") && "true".equals(atShow[1]),
                "dialog is shown with a busy state while the project is still being read");

        String[] state = atShow;
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            state = onFx(Ocr4LabelsBatchScanScenario::readState);
            if (!state[0].startsWith("Looking for label images") && !state[0].isEmpty()) break;
            // No status and no progress for 5 s: nothing is running that will ever report
            if (state[0].isEmpty() && !"true".equals(state[1]) && System.nanoTime() - t0 > 5_000_000_000L + fxBlockedMs * 1_000_000) break;
            Thread.sleep(50);
        }
        long totalMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("[INFO] final status after " + totalMs + " ms: '" + state[0] + "'; selection: '" + state[2] + "'");
        check(state[0].startsWith("No images in the project have a label image"),
                "an all-unlabeled project ends with the no-label-images status");
        check("false".equals(state[1]), "progress bar is hidden when the search ends");
        long open = openFilesUnder(images);
        System.out.println("[INFO] open image files after the search: " + open);
        check(open == 0, "no project image file is left open after the search");

        Platform.exit();
        System.exit(failures == 0 ? 0 : 1);
    }

    /** @return status text, progress bar visibility, selection label text of the Batch OCR window */
    private static String[] readState() {
        for (Window w : Window.getWindows()) {
            if (w instanceof Stage s && "Batch OCR Processing".equals(s.getTitle()) && s.isShowing()) {
                ProgressBar bar = (ProgressBar) s.getScene().getRoot().lookup(".progress-bar");
                String status = "";
                String selection = "";
                List<Node> labels = new ArrayList<>(s.getScene().getRoot().lookupAll(".label"));
                for (Node n : labels) {
                    if (n instanceof Label l && l.getText() != null) {
                        String t = l.getText();
                        if (bar != null && l.getParent() == bar.getParent()) status = t;
                        if (t.contains("images in project") || t.equals("Looking for label images...")) selection = t;
                    }
                }
                return new String[] {status, String.valueOf(bar != null && bar.isVisible()), selection};
            }
        }
        return new String[] {"", "no window", ""};
    }

    private static long openFilesUnder(Path dir) throws Exception {
        String prefix = dir.toRealPath().toString();
        try (Stream<Path> fds = Files.list(Path.of("/proc/self/fd"))) {
            return fds.filter(fd -> {
                try {
                    return Files.readSymbolicLink(fd).toString().startsWith(prefix);
                } catch (Exception e) {
                    return false;
                }
            }).count();
        }
    }

    private static void startFx() throws Exception {
        CountDownLatch up = new CountDownLatch(1);
        try {
            Platform.startup(up::countDown);
        } catch (IllegalStateException alreadyRunning) {
            up.countDown();
        }
        if (!up.await(60, TimeUnit.SECONDS)) {
            throw new IllegalStateException("JavaFX did not start");
        }
        Platform.setImplicitExit(false);
    }

    private static <T> T onFx(Callable<T> work) throws Exception {
        FutureTask<T> task = new FutureTask<>(work);
        Platform.runLater(task);
        return task.get(900, TimeUnit.SECONDS);
    }
}
