package com.gliwka.hyperscan.wrapper;

import com.gliwka.hyperscan.jni.hs_alloc_t;
import com.gliwka.hyperscan.jni.hs_free_t;
import org.bytedeco.javacpp.Pointer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static com.gliwka.hyperscan.jni.hyperscan.HS_SUCCESS;
import static com.gliwka.hyperscan.jni.hyperscan.hs_set_scratch_allocator;
import static org.junit.jupiter.api.Assertions.*;

/** Runs in its own JVM because Hyperscan's scratch allocator hooks are process-global. */
class ScannerScratchOwnershipTest {
    private static final ScratchAllocator ALLOCATOR = new ScratchAllocator();

    @BeforeAll
    static void installAllocator() {
        assertEquals(HS_SUCCESS, hs_set_scratch_allocator(ALLOCATOR.allocate, ALLOCATOR.free));
    }

    @AfterAll
    static void restoreAllocator() {
        // On failure, retain the callbacks until this isolated JVM exits. Restoring the
        // hooks while tracked scratch is still alive could hide a late or duplicate free.
        assertEquals(0, ALLOCATOR.live.size(), "Native scratch allocations remain live");
        for (Pointer memory : ALLOCATOR.allocations) {
            Pointer.free(memory);
        }
        assertEquals(HS_SUCCESS, hs_set_scratch_allocator(null, null));
        ALLOCATOR.allocate.close();
        ALLOCATOR.free.close();
    }

    @AfterEach
    void verifyNoLeaks() throws InterruptedException {
        ALLOCATOR.allocationsUntilFailure.set(-1);
        await(() -> ALLOCATOR.live.isEmpty());
        assertEquals(0, ALLOCATOR.unexpectedFrees.get(), "Scratch was freed more than once");
        assertEquals(0, ALLOCATOR.live.size(), "Native scratch allocations remain live");
    }

    @Test
    void explicitCloseFreesScratchExactlyOnce() throws Exception {
        try (Database db = Database.compile(new Expression("test"))) {
            Scanner scanner = new Scanner();
            try {
                scanner.allocScratch(db);
                assertFalse(ALLOCATOR.live.isEmpty());
                assertTrue(scanner.hasMatch(db, "test"));
                scanner.close();
                assertTrue(ALLOCATOR.live.isEmpty());
                int freesAfterClose = ALLOCATOR.frees.get();
                scanner.close();
                assertEquals(freesAfterClose, ALLOCATOR.frees.get());
            } finally {
                scanner.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void abandonedScannerFreesScratchAfterGarbageCollection(boolean growScratch) throws Exception {
        try (Database db = Database.compile(new Expression("test"));
             Database large = compileLargerDatabase()) {
            WeakReference<Scanner> reference = abandonScanner(db, growScratch ? large : db);
            await(() -> reference.get() == null && ALLOCATOR.live.isEmpty());
            assertNull(reference.get(), "Scanner must not be retained by its cleanup state");
            assertTrue(ALLOCATOR.live.isEmpty(), "GC must free the abandoned native scratch");
        }
    }

    @Test
    void repeatedAllocationSupportsTheSameAndLargerDatabase() throws Exception {
        try (Database small = Database.compile(new Expression("test"));
             Database large = compileLargerDatabase();
             Scanner scanner = new Scanner()) {
            scanner.allocScratch(small);
            long originalSize = scanner.getSize();
            scanner.allocScratch(small);
            assertEquals(originalSize, scanner.getSize());
            assertTrue(scanner.hasMatch(small, "test"));

            scanner.allocScratch(large);
            assertTrue(scanner.getSize() > originalSize, "Fixture must grow the scratch block");
            assertTrue(scanner.hasMatch(large, "value4212345"));
            assertTrue(scanner.hasMatch(small, "test"));
            scanner.allocScratch(small);
            assertTrue(scanner.hasMatch(large, "value4212345"));
        }
        assertTrue(ALLOCATOR.live.isEmpty(), "Close must free the current scratch block");
    }

    @Test
    void failedInitialAllocationCanBeRetried() throws Exception {
        try (Database db = Database.compile(new Expression("test"));
             Scanner scanner = new Scanner()) {
            ALLOCATOR.allocationsUntilFailure.set(0);
            assertThrows(HyperscanException.class, () -> scanner.allocScratch(db));
            assertTrue(ALLOCATOR.live.isEmpty());
            ALLOCATOR.allocationsUntilFailure.set(-1);
            scanner.allocScratch(db);
            assertTrue(scanner.hasMatch(db, "test"));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void failedScratchGrowthReleasesOldScratchAndCanBeRetried(int successfulAllocations) throws Exception {
        try (Database small = Database.compile(new Expression("test"));
             Database large = compileLargerDatabase();
             Scanner scanner = new Scanner()) {
            scanner.allocScratch(small);
            ALLOCATOR.allocationsUntilFailure.set(successfulAllocations);
            assertThrows(HyperscanException.class, () -> scanner.allocScratch(large));
            // Hyperscan frees the old scratch and clears the result on allocation failure.
            assertTrue(ALLOCATOR.live.isEmpty());
            ALLOCATOR.allocationsUntilFailure.set(-1);
            scanner.allocScratch(large);
            assertTrue(scanner.hasMatch(large, "value4212345"));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void failedScratchGrowthCanBeClosedWithoutFreeingTheOldPointerAgain(int successfulAllocations) throws Exception {
        try (Database small = Database.compile(new Expression("test"));
             Database large = compileLargerDatabase();
             Scanner scanner = new Scanner()) {
            scanner.allocScratch(small);
            ALLOCATOR.allocationsUntilFailure.set(successfulAllocations);
            assertThrows(HyperscanException.class, () -> scanner.allocScratch(large));
            assertTrue(ALLOCATOR.live.isEmpty());
        }
        assertEquals(0, ALLOCATOR.unexpectedFrees.get());
    }

    private static WeakReference<Scanner> abandonScanner(Database db, Database nextDb) {
        Scanner scanner = new Scanner();
        scanner.allocScratch(db);
        scanner.allocScratch(nextDb);
        assertFalse(ALLOCATOR.live.isEmpty());
        return new WeakReference<>(scanner);
    }

    private static Database compileLargerDatabase() throws CompileErrorException {
        List<Expression> expressions = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            expressions.add(new Expression("value" + i + "[0-9]{1,100}", ExpressionFlag.SOM_LEFTMOST, i));
        }
        return Database.compile(expressions);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            System.gc();
            Pointer.deallocateReferences();
            Thread.sleep(10);
        }
    }

    private static final class ScratchAllocator {
        private final Map<Long, Pointer> live = new ConcurrentHashMap<>();
        // Keep released blocks readable until teardown, turning stale/double frees
        // into assertions rather than dereferencing memory returned to the system.
        private final Queue<Pointer> allocations = new ConcurrentLinkedQueue<>();
        private final AtomicInteger frees = new AtomicInteger();
        private final AtomicInteger unexpectedFrees = new AtomicInteger();
        private final AtomicInteger allocationsUntilFailure = new AtomicInteger(-1);

        private final hs_alloc_t allocate = new hs_alloc_t() {
            @Override
            public Pointer call(long size) {
                int remaining = allocationsUntilFailure.get();
                if (remaining == 0) {
                    return null;
                }
                if (remaining > 0) {
                    allocationsUntilFailure.decrementAndGet();
                }
                Pointer memory = Pointer.malloc(size);
                if (!Pointer.isNull(memory)) {
                    allocations.add(memory);
                    live.put(memory.address(), memory);
                }
                return memory;
            }
        };

        private final hs_free_t free = new hs_free_t() {
            @Override
            public void call(Pointer memory) {
                if (Pointer.isNull(memory)) {
                    return;
                }
                Pointer allocation = live.remove(memory.address());
                if (allocation == null) {
                    unexpectedFrees.incrementAndGet();
                    return;
                }
                frees.incrementAndGet();
            }
        };
    }
}
