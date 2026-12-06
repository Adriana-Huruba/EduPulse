package com.edupulse.ingeststatic.ingest;

import java.util.List;

/**
 * Result of reconciling {@code ingestion_manifest} against static documents in {@code vector_store}
 * (Story 1, Task 4).
 */
public record ReconciliationReport(
        int manifestCount,
        int vectorStoreDocCount,
        int driftCount,
        boolean inSync,
        List<String> missingInVectorStore,
        List<String> missingInManifest,
        List<DriftDetail> mismatchedEntries,
        String message) {

    public record DriftDetail(
            String docId,
            String field,
            String manifestValue,
            String vectorStoreValue) {
    }

    public static ReconciliationReport of(
            int manifestCount,
            int vectorStoreDocCount,
            List<String> missingInVectorStore,
            List<String> missingInManifest,
            List<DriftDetail> mismatchedEntries) {
        int drift = missingInVectorStore.size() + missingInManifest.size() + mismatchedEntries.size();
        boolean inSync = drift == 0;
        String message = inSync
                ? "Reconciliation passed: 0 drift between manifest (" + manifestCount
                        + " doc(s)) and vector store (" + vectorStoreDocCount + " doc(s))"
                : "Reconciliation detected " + drift + " drift item(s): missingInVectorStore="
                        + missingInVectorStore.size() + ", missingInManifest=" + missingInManifest.size()
                        + ", mismatchedEntries=" + mismatchedEntries.size();
        return new ReconciliationReport(
                manifestCount,
                vectorStoreDocCount,
                drift,
                inSync,
                List.copyOf(missingInVectorStore),
                List.copyOf(missingInManifest),
                List.copyOf(mismatchedEntries),
                message);
    }
}
