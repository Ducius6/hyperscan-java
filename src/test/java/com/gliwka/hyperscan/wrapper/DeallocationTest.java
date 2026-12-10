package com.gliwka.hyperscan.wrapper;

import org.bytedeco.javacpp.Pointer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.ref.WeakReference;

import static org.junit.jupiter.api.Assertions.*;

class DeallocationTest {
    @Test
    void closingResourcesRemovesTheirNativeOwners() throws CompileErrorException, IOException {
        initializeScannerCallback();
        long baseline = Pointer.totalCount();
        try (Database db = Database.compile(new Expression("Te?st"))) {
            // Compile temporaries must be closed; only the database owner remains.
            assertEquals(baseline + 1, Pointer.totalCount());

            try (Scanner scanner = new Scanner()) {
                scanner.allocScratch(db);
                long withScanner = Pointer.totalCount();
                assertEquals(baseline + 2, withScanner);

                try (Scanner additionalScanner = new Scanner()) {
                    additionalScanner.allocScratch(db);
                    assertEquals(withScanner + 1, Pointer.totalCount());
                }
                assertEquals(withScanner, Pointer.totalCount());

                scanner.scan(db, "Test");
                assertEquals(withScanner, Pointer.totalCount(), "Scan temporaries must be closed");
            }
            assertEquals(baseline + 1, Pointer.totalCount());
        }
        assertEquals(baseline, Pointer.totalCount());
    }

    @Test
    void nativeHandlesShouldBeGarbageCollectable() throws Exception {
        initializeScannerCallback();
        long baseline = Pointer.totalCount();
        WeakReference<?>[] references = abandonNativeHandles();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while ((references[0].get() != null || references[1].get() != null
                || Pointer.totalCount() != baseline) && System.nanoTime() < deadline) {
            System.gc();
            Pointer.deallocateReferences();
            Thread.sleep(10);
        }
        assertNull(references[0].get());
        assertNull(references[1].get());
        assertEquals(baseline, Pointer.totalCount());
    }

    @Test
    void databaseShouldThrowExceptionOnCallingSizeAfterClose() throws Exception {
        try (Database db = Database.compile(new Expression("test"))) {
            db.close();
            assertThrows(IllegalStateException.class, db::getSize);
        }
    }

    @Test
    void scannerShouldThrowExceptionOnCallingSizeAfterClose() throws Exception {
        try (Database db = Database.compile(new Expression("test"));
             Scanner scanner = new Scanner()) {
            scanner.allocScratch(db);
            scanner.close();
            assertThrows(IllegalStateException.class, scanner::getSize);
        }
    }

    private static void initializeScannerCallback() throws IOException {
        // The shared callback intentionally survives individual Scanner instances.
        try (Scanner scanner = new Scanner()) {
            // Initialize and close only this instance's resources.
        }
    }

    private static WeakReference<?>[] abandonNativeHandles() throws CompileErrorException {
        Database db = Database.compile(new Expression("Te?st"));
        Scanner scanner = new Scanner();
        scanner.allocScratch(db);
        return new WeakReference<?>[] {new WeakReference<>(db), new WeakReference<>(scanner)};
    }
}
