package com.gliwka.hyperscan.wrapper;

import com.gliwka.hyperscan.jni.hyperscan;
import com.sun.jna.Callback;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import org.bytedeco.javacpp.Loader;
import org.bytedeco.javacpp.Pointer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

/** Runs in an isolated fork because Hyperscan's allocator callbacks are process-global. */
class NativeMemoryOwnershipTest {
    public interface Allocate extends Callback {
        com.sun.jna.Pointer invoke(long bytes);
    }

    public interface Free extends Callback {
        void invoke(com.sun.jna.Pointer pointer);
    }

    private final Map<Long, Long> outstanding = new ConcurrentHashMap<>();
    private final AtomicInteger allocations = new AtomicInteger();
    private final List<NativeLibrary> libraries = new ArrayList<>();
    private final Allocate allocate = bytes -> {
        long address = Native.malloc(bytes);
        if (address != 0) {
            outstanding.put(address, bytes);
            allocations.incrementAndGet();
        }
        return new com.sun.jna.Pointer(address);
    };
    private final Free free = pointer -> {
        if (pointer != null) {
            long address = com.sun.jna.Pointer.nativeValue(pointer);
            outstanding.remove(address);
            Native.free(address);
        }
    };
    private MockedStatic<NativeMemory> nativeMemory;

    @BeforeEach
    void trackNativeAllocations() {
        File directory = new File(Loader.load(hyperscan.class)).getParentFile();
        // On macOS, compiler and runtime functions use different allocator globals.
        for (String name : new String[]{"hs", "hs_runtime"}) {
            NativeLibrary library = NativeLibrary.getInstance(new File(directory, System.mapLibraryName(name)).getPath());
            libraries.add(library);
            assertEquals(0, library.getFunction("hs_set_misc_allocator").invokeInt(new Object[]{allocate, free}));
        }
        // Observe the wrapper's libc free boundary while executing the real native free.
        // The test allocator above uses malloc, so it remains allocator-compatible.
        nativeMemory =mockStatic(NativeMemory.class, CALLS_REAL_METHODS);
        nativeMemory.when(() -> NativeMemory.free(any(Pointer.class))).thenAnswer(invocation -> {
            Pointer pointer = invocation.getArgument(0);
            if (pointer != null && !pointer.isNull()) {
                assertNotNull(outstanding.remove(pointer.address()), "free must release a returned native allocation exactly once");
            }
            return invocation.callRealMethod();
        });
    }

    @AfterEach
    void restoreAllocators() {
        if (nativeMemory != null) {
            nativeMemory.close();
        }
        for (NativeLibrary library : libraries) {
            assertEquals(0, library.getFunction("hs_set_misc_allocator").invokeInt(new Object[]{null, null}));
        }
        // Miscellaneous returned outputs have no registered JavaCPP owner on the
        // broken implementation. Clean up a failing test's leaks before the next case.
        outstanding.keySet().forEach(Native::free);
        outstanding.clear();
    }

    @Test
    void failedCompilationFreesErrorAndMessage() {
        CompileErrorException exception = assertThrows(CompileErrorException.class,
                () -> Database.compile(new Expression("(")));
        assertFalse(exception.getMessage().isEmpty());
        assertReleased();
    }

    @Test
    void successfulValidationFreesExpressionInfo() {
        assertTrue(new Expression("hello").validate().isValid());
        assertReleased();
    }

    @Test
    void failedValidationFreesErrorAndMessage() {
        Expression.ValidationResult result = new Expression("(").validate();
        assertFalse(result.isValid());
        assertFalse(result.getErrorMessage().isEmpty());
        assertReleased();
    }

    @Test
    void savingFreesSerializedBufferAndPreservesRoundTrip() throws Exception {
        byte[] saved;
        try (Database database = Database.compile(new Expression("hello"))) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            database.save(output);
            saved = output.toByteArray();
            assertReleased();
        }
        try (Database loaded = Database.load(new ByteArrayInputStream(saved)); Scanner scanner = new Scanner()) {
            scanner.allocScratch(loaded);
            assertEquals(1, scanner.scan(loaded, "hello world").size());
        }
    }

    @Test
    void failedWriteStillFreesSerializedBuffer() throws Exception {
        try (Database database = Database.compile(new Expression("hello"))) {
            OutputStream failing = new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    throw new IOException("write failed");
                }
            };
            IOException exception = assertThrows(IOException.class,
                    () -> database.save(new ByteArrayOutputStream(), failing));
            assertEquals("write failed", exception.getMessage());
            assertReleased();
        }
    }

    @Test
    void loadingReleasesTemporaryNativeInput() throws Exception {
        byte[] saved = saveDatabase();
        long before = Pointer.totalBytes();
        try (Database loaded = Database.load(new ByteArrayInputStream(saved))) {
            assertTrue(loaded.getSize() > 0);
            assertEquals(before, Pointer.totalBytes(), "deserialization input must not wait for GC");
        }
    }

    @Test
    void truncatedLoadReleasesTemporaryNativeInput() throws Exception {
        byte[] saved = saveDatabase();
        long before = Pointer.totalBytes();
        assertThrows(IOException.class, () -> Database.load(
                new ByteArrayInputStream(Arrays.copyOf(saved, saved.length - 1))));
        assertEquals(before, Pointer.totalBytes(), "failed reads must release their native input");
    }

    @Test
    void invalidLoadedMetadataReleasesDeserializedDatabase() throws Exception {
        ByteArrayOutputStream serializedDatabase = new ByteArrayOutputStream();
        try (Database database = Database.compile(new Expression("hello"))) {
            database.save(new ByteArrayOutputStream(), serializedDatabase);
        }
        ByteArrayOutputStream metadata = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(metadata);
        output.writeInt(2);
        for (String pattern : new String[]{"hello", "world"}) {
            output.writeInt(7); // Duplicate IDs fail after native deserialization succeeds.
            output.writeUTF(pattern);
            output.writeInt(0);
        }
        AtomicInteger databasesAllocated = new AtomicInteger();
        AtomicInteger databasesFreed = new AtomicInteger();
        Allocate allocateDatabase = bytes -> {
            long address = Native.malloc(bytes);
            if (address != 0) {
                databasesAllocated.incrementAndGet();
            }
            return new com.sun.jna.Pointer(address);
        };
        Free freeDatabase = pointer -> {
            if (pointer != null) {
                databasesFreed.incrementAndGet();
                Native.free(com.sun.jna.Pointer.nativeValue(pointer));
            }
        };
        try {
            for (NativeLibrary library : libraries) {
                assertEquals(0, library.getFunction("hs_set_database_allocator")
                        .invokeInt(new Object[]{allocateDatabase, freeDatabase}));
            }
            assertThrows(IllegalStateException.class, () -> Database.load(
                    new ByteArrayInputStream(metadata.toByteArray()),
                    new ByteArrayInputStream(serializedDatabase.toByteArray())));
            assertTrue(databasesAllocated.get() > 0, "deserialization must reach native allocation");
            assertEquals(databasesAllocated.get(), databasesFreed.get(),
                    "failed wrapper construction must release its native database immediately");
        } finally {
            for (NativeLibrary library : libraries) {
                assertEquals(0, library.getFunction("hs_set_database_allocator").invokeInt(new Object[]{null, null}));
            }
        }
    }

    private byte[] saveDatabase() throws Exception {
        try (Database database = Database.compile(new Expression("hello"))) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            database.save(output);
            return output.toByteArray();
        }
    }

    private void assertReleased() {
        assertTrue(allocations.get() > 0, "the allocator probe must observe native allocations");
        assertTrue(outstanding.isEmpty(), "native allocations must be freed before returning: " + outstanding.values());
    }
}
