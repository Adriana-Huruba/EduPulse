package com.edupulse.ingeststatic.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.edupulse.ingeststatic.config.IngestProperties;
import com.edupulse.ingeststatic.exception.DocumentParsingException;
import com.edupulse.ingeststatic.exception.InvalidDocumentException;
import com.edupulse.ingeststatic.exception.SourceNotFoundException;
import com.edupulse.ingeststatic.exception.StorageException;
import com.edupulse.ingeststatic.ingest.DeleteResult;
import com.edupulse.ingeststatic.ingest.DeleteStatus;
import com.edupulse.ingeststatic.ingest.DocumentStatusView;
import com.edupulse.ingeststatic.ingest.IngestionResult;
import com.edupulse.ingeststatic.ingest.IngestionStatus;
import com.edupulse.ingeststatic.ingest.ManifestEntry;
import com.edupulse.ingeststatic.ingest.OrphanCheckResult;
import com.edupulse.ingeststatic.ingest.PdfIngestionService;
import com.edupulse.ingeststatic.ingest.ReconciliationReport;
import com.edupulse.ingeststatic.ingest.ReindexResult;

@WebMvcTest(PdfIngestionController.class)
@Import(GlobalExceptionHandler.class)
class PdfIngestionControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PdfIngestionService ingestionService;

    @MockitoBean
    private IngestProperties properties;

    @Test
    void uploadReturns200WithIngestionSummary() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "sample.pdf", "application/pdf", "%PDF-1.7\ncontent".getBytes());
        when(ingestionService.ingestUpload(eq("sample.pdf"), any()))
                .thenReturn(new IngestionResult("doc-1", "sample.pdf", IngestionStatus.INGESTED, 1, "abc", 2, 4, 50,
                        "Ingested 4 chunks"));

        mockMvc.perform(multipart("/api/v1/ingest/upload").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.docId").value("doc-1"))
                .andExpect(jsonPath("$.status").value("INGESTED"))
                .andExpect(jsonPath("$.chunks").value(4));
    }

    @Test
    void mapsDomainExceptionsToExpectedHttpStatuses() throws Exception {
        when(ingestionService.ingestFile("bad.txt"))
                .thenThrow(new InvalidDocumentException("Only .pdf files can be ingested"));
        when(ingestionService.ingestFile("missing.pdf"))
                .thenThrow(new SourceNotFoundException("File not found"));
        when(ingestionService.ingestFile("corrupt.pdf"))
                .thenThrow(new DocumentParsingException("PDF could not be parsed"));
        when(ingestionService.ingestFile("down.pdf"))
                .thenThrow(new StorageException("Ollama unreachable", new RuntimeException("refused")));

        mockMvc.perform(post("/api/v1/ingest/file").param("path", "bad.txt"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Only .pdf files can be ingested"));

        mockMvc.perform(post("/api/v1/ingest/file").param("path", "missing.pdf"))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/v1/ingest/file").param("path", "corrupt.pdf"))
                .andExpect(status().isUnprocessableContent());

        mockMvc.perform(post("/api/v1/ingest/file").param("path", "down.pdf"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void rejectsInvalidSampleSize() throws Exception {
        mockMvc.perform(get("/api/v1/ingest/chunks/sample").param("size", "0"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void returnsSampleChunks() throws Exception {
        when(ingestionService.sampleChunks(20)).thenReturn(List.of());

        mockMvc.perform(get("/api/v1/ingest/chunks/sample"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
    }

    @Test
    void returnsDocumentStatusAnd404WhenMissing() throws Exception {
        when(ingestionService.getDocumentStatus("doc-1"))
                .thenReturn(new DocumentStatusView("doc-1", 2, "sha256-v2", 5, 5, true));
        when(ingestionService.getDocumentStatus("missing"))
                .thenThrow(new SourceNotFoundException("Document not found: missing"));

        mockMvc.perform(get("/api/v1/ingest/documents/doc-1/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.docId").value("doc-1"))
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.storedChunks").value(5))
                .andExpect(jsonPath("$.complete").value(true));

        mockMvc.perform(get("/api/v1/ingest/documents/missing/status"))
                .andExpect(status().isNotFound());
    }

    @Test
    void deletesExistingAndNonExistentDocumentsAndChecksOrphans() throws Exception {
        when(ingestionService.deleteByDocId("doc-1"))
                .thenReturn(new DeleteResult("doc-1", DeleteStatus.DELETED, 4, 0, 0, 12,
                        "Deleted 4 chunk(s) for doc_id=doc-1; orphan check reported 0 leftover vector(s)"));
        when(ingestionService.deleteByDocId("missing"))
                .thenReturn(new DeleteResult("missing", DeleteStatus.NOT_FOUND, 0, 0, 0, 3,
                        "Document 'missing' was not found in the vector store; nothing deleted"));
        when(ingestionService.checkOrphanedVectors())
                .thenReturn(OrphanCheckResult.of(0, 0, 0));
        when(ingestionService.searchChunks("firewall", 5)).thenReturn(List.of());

        mockMvc.perform(delete("/api/v1/ingest/documents/doc-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELETED"))
                .andExpect(jsonPath("$.deletedChunks").value(4))
                .andExpect(jsonPath("$.remainingChunks").value(0))
                .andExpect(jsonPath("$.orphanedVectors").value(0));

        mockMvc.perform(delete("/api/v1/ingest/documents/missing"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NOT_FOUND"))
                .andExpect(jsonPath("$.deletedChunks").value(0))
                .andExpect(jsonPath("$.message").value("Document 'missing' was not found in the vector store; nothing deleted"));

        mockMvc.perform(get("/api/v1/ingest/orphans"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clean").value(true))
                .andExpect(jsonPath("$.totalOrphans").value(0));

        mockMvc.perform(get("/api/v1/ingest/search").param("q", "firewall"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
    }

    @Test
    void returnsManifestReconciliationAndReindexResults() throws Exception {
        ManifestEntry entry = new ManifestEntry(
                "doc-1", "policy.pdf", "sha256-abc", 1, Instant.parse("2026-12-06T15:00:00Z"),
                "nomic-embed-text", 5);
        when(ingestionService.listManifest()).thenReturn(List.of(entry));
        when(ingestionService.getManifestEntry("doc-1")).thenReturn(entry);
        when(ingestionService.getManifestEntry("missing"))
                .thenThrow(new SourceNotFoundException("Manifest entry not found"));
        when(ingestionService.reconcileManifest())
                .thenReturn(ReconciliationReport.of(1, 1, List.of(), List.of(), List.of()));
        when(ingestionService.reindexDirectory("mxbai-embed-large"))
                .thenReturn(new ReindexResult("/resources", "mxbai-embed-large", 3, 3, 0, 120, true, 0, List.of()));

        mockMvc.perform(get("/api/v1/ingest/manifest"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].docId").value("doc-1"))
                .andExpect(jsonPath("$[0].embeddingModel").value("nomic-embed-text"))
                .andExpect(jsonPath("$[0].chunkCount").value(5));

        mockMvc.perform(get("/api/v1/ingest/manifest/doc-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.checksum").value("sha256-abc"));

        mockMvc.perform(get("/api/v1/ingest/manifest/missing"))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/v1/ingest/manifest/reconcile"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inSync").value(true))
                .andExpect(jsonPath("$.driftCount").value(0));

        mockMvc.perform(post("/api/v1/ingest/reindex").param("embeddingModel", "mxbai-embed-large"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.embeddingModel").value("mxbai-embed-large"))
                .andExpect(jsonPath("$.reindexed").value(3))
                .andExpect(jsonPath("$.reconciled").value(true));
    }
}
