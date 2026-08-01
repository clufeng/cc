package com.hb.cc.springai;

import java.nio.file.Path;

/**
 * Configuration for the springai memory system.
 *
 * @param memoryDir            where memory files live (workdir/.memory)
 * @param maxRelevantItems     cap on memories loaded per turn (5)
 * @param consolidateThreshold file count at which consolidation fires (10)
 */
public record MemoryConfig(
        Path memoryDir,
        int maxRelevantItems,
        int consolidateThreshold
) {
    public static MemoryConfig defaults(Path workdir) {
        return new MemoryConfig(workdir.resolve(".memory"), 5, 10);
    }
}
