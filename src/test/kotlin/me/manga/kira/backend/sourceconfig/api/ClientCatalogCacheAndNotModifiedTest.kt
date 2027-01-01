package me.manga.kira.backend.sourceconfig.api

import me.manga.kira.backend.sourceconfig.application.CatalogPublishedEvent
import me.manga.kira.backend.sourceconfig.application.ClientCatalogFixture
import me.manga.kira.backend.sourceconfig.application.ClientCatalogQueryService
import me.manga.kira.backend.sourceconfig.application.SourceCatalogQueryService
import me.manga.kira.backend.sourceconfig.application.StoredCatalogPairVerifier
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.spy
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.springframework.http.HttpHeaders
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/**
 * Regression suite proving verified immutable catalog caching + conditional 304 fast-path:
 * repeated GET /api/v2/source-config/manifest and GET /api/v1/source-config/document requests with
 * matching If-None-Match return 304 Not Modified with ZERO redundant DB body reads and ZERO
 * redundant StoredCatalogPairVerifier.verify(...) / Ed25519 / SHA-256 invocations.
 */
class ClientCatalogCacheAndNotModifiedTest {
    private lateinit var fixture: ClientCatalogFixture
    private lateinit var verifierSpy: StoredCatalogPairVerifier
    private lateinit var clientQuery: ClientCatalogQueryService
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        fixture = ClientCatalogFixture()
        verifierSpy = spy(StoredCatalogPairVerifier(fixture.signer))
        clientQuery = ClientCatalogQueryService(fixture.config(), fixture.documents, fixture.catalogs, verifierSpy)
        mockMvc =
            MockMvcBuilders.standaloneSetup(
                SourceDocumentController(clientQuery, DocumentResponseWriter(), fixture.signer),
                SourceCatalogV2Controller(mock(SourceCatalogQueryService::class.java), SourceCatalogV2ResponseWriter(), clientQuery),
            ).build()
    }

    @Test
    fun `repeated manifest and document conditional requests return 304 with zero DB body reads and zero crypto verifications`() {
        // Warm cache at startup (verifies baseline 100, pinned 101, and current 102 once).
        clientQuery.validateStartup()
        verify(verifierSpy, times(3)).verify(anyNonNull(fixture.current), anyLong(), any())
        clearInvocations(fixture.documents, fixture.catalogs, fixture.signer, verifierSpy)

        val currentManifestEtag = "\"${fixture.current.manifest.checksum}\""
        val currentDocumentEtag = "\"${fixture.current.document.checksum}\""

        repeat(5) { iteration ->
            val etagHeader = if (iteration % 2 == 0) currentManifestEtag else "W/$currentManifestEtag"
            val manifestResponse =
                mockMvc.get("/api/v2/source-config/manifest") {
                    param("appVersion", "9.0.2")
                    header(HttpHeaders.IF_NONE_MATCH, etagHeader)
                }.andReturn().response

            assertEquals(304, manifestResponse.status)
            assertArrayEquals(byteArrayOf(), manifestResponse.contentAsByteArray)
            assertEquals(currentManifestEtag, manifestResponse.getHeader(HttpHeaders.ETAG))
            assertEquals("102", manifestResponse.getHeader(DocumentResponseWriter.HEADER_CONFIG_REVISION))
            assertEquals(fixture.current.manifest.checksum, manifestResponse.getHeader(DocumentResponseWriter.HEADER_CONFIG_CHECKSUM))

            val documentHeader = if (iteration % 2 == 0) currentDocumentEtag else "W/$currentDocumentEtag"
            val documentResponse =
                mockMvc.get("/api/v1/source-config/document") {
                    param("appVersion", "9.0.2")
                    header(HttpHeaders.IF_NONE_MATCH, documentHeader)
                }.andReturn().response

            assertEquals(304, documentResponse.status)
            assertArrayEquals(byteArrayOf(), documentResponse.contentAsByteArray)
            assertEquals(currentDocumentEtag, documentResponse.getHeader(HttpHeaders.ETAG))
            assertEquals("102", documentResponse.getHeader(DocumentResponseWriter.HEADER_CONFIG_REVISION))
            assertEquals(fixture.current.document.checksum, documentResponse.getHeader(DocumentResponseWriter.HEADER_CONFIG_CHECKSUM))
        }

        // ZERO DB body reads and ZERO StoredCatalogPairVerifier.verify / Ed25519 key lookups!
        verify(fixture.documents, never()).findByRevision(anyLong())
        verify(fixture.catalogs, never()).findByRevision(anyLong())
        verify(verifierSpy, never()).verify(anyNonNull(fixture.current), anyLong(), any())
        verify(fixture.signer, never()).verificationPublicKeys()
    }

    @Test
    fun `cold load verifies once and subsequent conditional 304 and 200 reads skip DB body reads and verification`() {
        clearInvocations(fixture.documents, fixture.catalogs, fixture.signer, verifierSpy)

        // First cold request loads and verifies revision 102 exactly once.
        val first =
            mockMvc.get("/api/v2/source-config/manifest") {
                param("appVersion", "9.0.2")
            }.andReturn().response
        assertEquals(200, first.status)
        val etag = requireNotNull(first.getHeader(HttpHeaders.ETAG))
        assertEquals("\"${fixture.current.manifest.checksum}\"", etag)
        verify(fixture.documents, times(1)).findByRevision(102)
        verify(fixture.catalogs, times(1)).findByRevision(102)
        verify(verifierSpy, times(1)).verify(anyNonNull(fixture.current), anyLong(), any())

        clearInvocations(fixture.documents, fixture.catalogs, fixture.signer, verifierSpy)

        // Subsequent matching 304 on manifest AND matching 304 on document both reuse the verified pair.
        val manifestNotModified =
            mockMvc.get("/api/v2/source-config/manifest") {
                param("appVersion", "9.0.2")
                header(HttpHeaders.IF_NONE_MATCH, etag)
            }.andReturn().response
        assertEquals(304, manifestNotModified.status)

        val documentNotModified =
            mockMvc.get("/api/v1/source-config/document") {
                param("appVersion", "9.0.2")
                header(HttpHeaders.IF_NONE_MATCH, "\"${fixture.current.document.checksum}\"")
            }.andReturn().response
        assertEquals(304, documentNotModified.status)

        verify(fixture.documents, never()).findByRevision(anyLong())
        verify(fixture.catalogs, never()).findByRevision(anyLong())
        verify(verifierSpy, never()).verify(anyNonNull(fixture.current), anyLong(), any())
        verify(fixture.signer, never()).verificationPublicKeys()
    }

    @Test
    fun `pointer advance verifies newly published revision once then serves 304 from cache without DB body reads`() {
        clientQuery.validateStartup()
        val rev103 = fixture.addRevision(103, fixture.current)
        fixture.pointer = 103
        clientQuery.onCatalogPublished(CatalogPublishedEvent(103))
        clearInvocations(fixture.documents, fixture.catalogs, fixture.signer, verifierSpy)

        // Client still sends old ETag from revision 102 -> gets 200 OK with revision 103 after 1 verification.
        val updated =
            mockMvc.get("/api/v2/source-config/manifest") {
                param("appVersion", "9.0.2")
                header(HttpHeaders.IF_NONE_MATCH, "\"${fixture.current.manifest.checksum}\"")
            }.andReturn().response
        assertEquals(200, updated.status)
        assertEquals("103", updated.getHeader(DocumentResponseWriter.HEADER_CONFIG_REVISION))
        assertEquals("\"${rev103.manifest.checksum}\"", updated.getHeader(HttpHeaders.ETAG))
        verify(fixture.documents, times(1)).findByRevision(103)
        verify(fixture.catalogs, times(1)).findByRevision(103)
        verify(verifierSpy, times(1)).verify(anyNonNull(rev103), anyLong(), any())

        clearInvocations(fixture.documents, fixture.catalogs, fixture.signer, verifierSpy)

        // Subsequent conditional GET with rev 103 ETag returns 304 with ZERO body reads and ZERO verifications.
        val notModified =
            mockMvc.get("/api/v2/source-config/manifest") {
                param("appVersion", "9.0.2")
                header(HttpHeaders.IF_NONE_MATCH, "\"${rev103.manifest.checksum}\"")
            }.andReturn().response
        assertEquals(304, notModified.status)
        verify(fixture.documents, never()).findByRevision(anyLong())
        verify(fixture.catalogs, never()).findByRevision(anyLong())
        verify(verifierSpy, never()).verify(anyNonNull(rev103), anyLong(), any())
        verify(fixture.signer, never()).verificationPublicKeys()
    }

    @Test
    fun `verified catalog cache stays bounded at 64 entries under sustained pointer advancement`() {
        clientQuery.validateStartup()
        var previous = fixture.current
        for (revision in 103L..180L) {
            previous = fixture.addRevision(revision, previous)
            fixture.pointer = revision
            val doc = clientQuery.documentForClient(listOf("9.0.2"))
            assertEquals(revision, doc?.documentRevision)
        }
        assertTrue(clientQuery.cachedVerifiedPairCount() <= 64, "cache must remain bounded at 64 entries")
        assertEquals(64, clientQuery.cachedVerifiedPairCount())
    }

    private fun <T> anyNonNull(fallback: T): T {
        any<T>()
        return fallback
    }
}
