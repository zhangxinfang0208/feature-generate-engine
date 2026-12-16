package com.example.featuredag.performance;

/** Separate profiling entry point. Only samples under measure() are exported. */
public final class ZipFanoutProfile {
    private static volatile Object sink;

    public static void main(String[] args) throws Exception {
        ZipFanoutWorkload job = new ZipFanoutWorkload(16, 20, 20, false, true);
        for (int seed = 0; seed < 4; seed++) job.verify(seed);
        for (int i = 0; i < Integer.getInteger("zip.profile.warm", 350); i++) sink = job.get();
        measure(job, Integer.getInteger("zip.profile.count", 800));
    }

    private static void measure(ZipFanoutWorkload job, int count) {
        for (int i = 0; i < count; i++) sink = job.get();
    }
}
