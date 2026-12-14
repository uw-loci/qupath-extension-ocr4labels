package qupath.ext.ocr4labels.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class ResultGenerationTest {

    @Test
    void resultOfTheShownEntryIsApplied() {
        ResultGeneration generation = new ResultGeneration();
        generation.advance();
        long token = generation.current();
        assertTrue(generation.isCurrent(token));
    }

    @Test
    void tokenIsStaleAfterTheEntryChanges() {
        ResultGeneration generation = new ResultGeneration();
        long token = generation.current();
        generation.advance();
        assertFalse(generation.isCurrent(token));
    }

    @Test
    void lateScanOfEntryAIsNotAppliedToEntryB() {
        ResultGeneration generation = new ResultGeneration();
        List<String> shownFields = new ArrayList<>();

        // Entry A is selected and its scan starts.
        generation.advance();
        CompletableFuture<String> scanOfA = new CompletableFuture<>();
        scanOfA.thenAccept(generation.onlyIfCurrent(generation.current(), shownFields::add));

        // The user moves to entry B, whose scan starts and finishes first.
        generation.advance();
        CompletableFuture<String> scanOfB = new CompletableFuture<>();
        scanOfB.thenAccept(generation.onlyIfCurrent(generation.current(), shownFields::add));
        scanOfB.complete("text of B");

        // The scan of A finishes late.
        scanOfA.complete("text of A");

        assertEquals(List.of("text of B"), shownFields);
    }
}
