package com.mdwiki.security

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JwtScopesTest {

    @Test
    fun `pages import allows only POST import endpoint`() {
        assertTrue(JwtScopes.allows(JwtScopes.PAGES_IMPORT, "POST", "/api/pages/import"))
        assertTrue(JwtScopes.allows(JwtScopes.PAGES_IMPORT, "post", "/api/pages/import"))
        assertFalse(JwtScopes.allows(JwtScopes.PAGES_IMPORT, "GET", "/api/pages/import"))
        assertFalse(JwtScopes.allows(JwtScopes.PAGES_IMPORT, "POST", "/api/pages"))
        assertFalse(JwtScopes.allows(JwtScopes.PAGES_IMPORT, "POST", "/api/pages/foo"))
        assertFalse(JwtScopes.allows(JwtScopes.PAGES_IMPORT, "POST", "/api/attachments"))
        assertFalse(JwtScopes.allows("unknown", "POST", "/api/pages/import"))
    }

    @Test
    fun `attachments upload allows only POST attachments endpoint`() {
        assertTrue(JwtScopes.allows(JwtScopes.ATTACHMENTS_UPLOAD, "POST", "/api/attachments"))
        assertTrue(JwtScopes.allows(JwtScopes.ATTACHMENTS_UPLOAD, "post", "/api/attachments"))
        assertFalse(JwtScopes.allows(JwtScopes.ATTACHMENTS_UPLOAD, "GET", "/api/attachments"))
        assertFalse(JwtScopes.allows(JwtScopes.ATTACHMENTS_UPLOAD, "DELETE", "/api/attachments"))
        assertFalse(JwtScopes.allows(JwtScopes.ATTACHMENTS_UPLOAD, "POST", "/api/attachments/foo"))
        assertFalse(JwtScopes.allows(JwtScopes.ATTACHMENTS_UPLOAD, "POST", "/api/pages/import"))
    }

    @Test
    fun `registry knows supported scopes`() {
        assertTrue(JwtScopes.isKnown(JwtScopes.PAGES_IMPORT))
        assertTrue(JwtScopes.isKnown(JwtScopes.ATTACHMENTS_UPLOAD))
        assertTrue(JwtScopes.isKnown(JwtScopes.BUNDLES_EXPORT))
        assertTrue(JwtScopes.isKnown(JwtScopes.BUNDLES_IMPORT))
        assertTrue(JwtScopes.isKnown(JwtScopes.JOBS_CANCEL))
        assertFalse(JwtScopes.isKnown("unknown"))
        assertFalse(JwtScopes.isKnown(""))
    }

    @Test
    fun `jobs cancel allows only POST jobs id cancel for any single-segment id`() {
        val id = "3f2a9c1e-0b7d-4e5f-9a8c-1234567890ab"
        assertTrue(JwtScopes.allows(JwtScopes.JOBS_CANCEL, "POST", "/api/jobs/$id/cancel"))
        assertTrue(JwtScopes.allows(JwtScopes.JOBS_CANCEL, "post", "/api/jobs/$id/cancel"))
        // шаблонный сегмент матчит ровно один непустой сегмент — только сам cancel-роут
        assertFalse(JwtScopes.allows(JwtScopes.JOBS_CANCEL, "GET", "/api/jobs/$id/cancel"))
        assertFalse(JwtScopes.allows(JwtScopes.JOBS_CANCEL, "POST", "/api/jobs/$id"))
        assertFalse(JwtScopes.allows(JwtScopes.JOBS_CANCEL, "POST", "/api/jobs/$id/events"))
        assertFalse(JwtScopes.allows(JwtScopes.JOBS_CANCEL, "POST", "/api/jobs"))
        assertFalse(JwtScopes.allows(JwtScopes.JOBS_CANCEL, "POST", "/api/jobs/$id/cancel/extra"))
        assertFalse(JwtScopes.allows(JwtScopes.JOBS_CANCEL, "POST", "/api/jobs//cancel"))
        assertFalse(JwtScopes.allows(JwtScopes.JOBS_CANCEL, "POST", "/api/jobs/$id/cancel/"))
        assertFalse(JwtScopes.allows(JwtScopes.JOBS_CANCEL, "POST", "/api/pages/import"))
    }

    @Test
    fun `existing scopes neither gain the jobs cancel route nor lose their own`() {
        val cancelPath = "/api/jobs/3f2a9c1e-0b7d-4e5f-9a8c-1234567890ab/cancel"
        val ownRoutes = mapOf(
            JwtScopes.PAGES_IMPORT to "POST /api/pages/import",
            JwtScopes.ATTACHMENTS_UPLOAD to "POST /api/attachments",
            JwtScopes.BUNDLES_EXPORT to "POST /api/bundles/export",
            JwtScopes.BUNDLES_IMPORT to "POST /api/bundles/import"
        )
        for ((scope, ownRoute) in ownRoutes) {
            val (method, path) = ownRoute.split(' ')
            assertTrue(JwtScopes.allows(scope, method, path))
            assertFalse(JwtScopes.allows(scope, "POST", cancelPath))
        }
        // и наоборот: jobs:cancel не открывает чужие роуты (включая шаблонную запись в registry)
        assertFalse(JwtScopes.allows(JwtScopes.JOBS_CANCEL, "POST", "/api/bundles/import"))
    }

    @Test
    fun `usage hint for jobs cancel names the cancel route`() {
        assertTrue(JwtScopes.usageHint(JwtScopes.JOBS_CANCEL).contains("POST /api/jobs/{id}/cancel"))
    }
}
