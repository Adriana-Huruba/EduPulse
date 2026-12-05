package com.edupulse.ingestdynamic.web;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.edupulse.ingestdynamic.search.VersionedSearchService;

class DocumentSearchControllerTest {

	private static final String DOC_ID = "0123456789abcdef0123456789abcdef";

	private VersionedSearchService service;

	private MockMvc mvc;

	@BeforeEach
	void setUp() {
		service = mock(VersionedSearchService.class);
		mvc = MockMvcBuilders.standaloneSetup(new DocumentSearchController(service)).build();
	}

	@Test
	void withoutVersionTheLatestVersionIsSearched() throws Exception {
		when(service.search("refunds", null, null, 5)).thenReturn(List.of(new VersionedSearchService.Hit("c1",
				"Refunds in 14 days", 0.9, DOC_ID, 2, true, "2026-12-01T10:00:00Z", null, "https://example.org/p")));

		mvc.perform(get("/documents/search").param("q", " refunds "))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$[0].version").value(2))
				.andExpect(jsonPath("$[0].isLatest").value(true))
				.andExpect(jsonPath("$[0].content").value("Refunds in 14 days"));
		verify(service).search("refunds", null, null, 5);
	}

	@Test
	void explicitVersionAndDocumentArePassedThrough() throws Exception {
		when(service.search("refunds", 1, DOC_ID, 10)).thenReturn(List.of());

		mvc.perform(get("/documents/search").param("q", "refunds").param("version", "1").param("docId", DOC_ID)
				.param("topK", "10"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$").isEmpty());
		verify(service).search("refunds", 1, DOC_ID, 10);
	}

	@Test
	void invalidParametersAreRejectedWithoutSearching() throws Exception {
		mvc.perform(get("/documents/search").param("q", "  ")).andExpect(status().isBadRequest());
		mvc.perform(get("/documents/search").param("q", "x").param("version", "0")).andExpect(status().isBadRequest());
		mvc.perform(get("/documents/search").param("q", "x").param("version", "abc")).andExpect(status().isBadRequest());
		mvc.perform(get("/documents/search").param("q", "x").param("topK", "0")).andExpect(status().isBadRequest());
		mvc.perform(get("/documents/search").param("q", "x").param("topK", "51")).andExpect(status().isBadRequest());
		mvc.perform(get("/documents/search").param("q", "x").param("docId", "x' OR 1=1"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error").exists());
		mvc.perform(get("/documents/search")).andExpect(status().isBadRequest());
		verifyNoInteractions(service);
	}

}
