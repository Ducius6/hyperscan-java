package com.gliwka.hyperscan.wrapper;

import org.bytedeco.javacpp.Pointer;

/** Releases miscellaneous outputs allocated by Hyperscan's default malloc allocator. */
final class NativeMemory {
    private NativeMemory() {
    }

    static void free(Pointer pointer) {
        Pointer.free(pointer);
    }
}
