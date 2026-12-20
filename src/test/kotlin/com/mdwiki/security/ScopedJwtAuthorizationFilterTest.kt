package com.mdwiki.security

import tools.jackson.databind.json.JsonMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import java.util.UUID

class ScopedJwtAuthorizationFilterTest {

    private val filter = ScopedJwtAuthorizationFilter(JsonMapper.builder().build())

    @Test
    fun `scoped token allows pages import`() {
        setAuth(JwtScopes.PAGES_IMPORT)
        val request = MockHttpServletRequest("POST", "/api/pages/import")
        request.servletPath = "/api/pages/import"
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        assertEquals(200, response.status)
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `scoped token forbids other paths`() {
        setAuth(JwtScopes.PAGES_IMPORT)
        val request = MockHttpServletRequest("GET", "/api/pages")
        request.servletPath = "/api/pages"
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        assertEquals(403, response.status)
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `scoped token allows attachments upload`() {
        setAuth(JwtScopes.ATTACHMENTS_UPLOAD)
        val request = MockHttpServletRequest("POST", "/api/attachments")
        request.servletPath = "/api/attachments"
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        assertEquals(200, response.status)
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `attachments upload token forbids pages import`() {
        setAuth(JwtScopes.ATTACHMENTS_UPLOAD)
        val request = MockHttpServletRequest("POST", "/api/pages/import")
        request.servletPath = "/api/pages/import"
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        assertEquals(403, response.status)
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `pages import token forbids attachments upload`() {
        setAuth(JwtScopes.PAGES_IMPORT)
        val request = MockHttpServletRequest("POST", "/api/attachments")
        request.servletPath = "/api/attachments"
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        assertEquals(403, response.status)
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `scoped token allows bundles export and preview`() {
        setAuth(JwtScopes.BUNDLES_EXPORT)
        val export = MockHttpServletRequest("POST", "/api/bundles/export")
        export.servletPath = "/api/bundles/export"
        val exportResponse = MockHttpServletResponse()
        filter.doFilter(export, exportResponse, MockFilterChain())
        assertEquals(200, exportResponse.status)

        val preview = MockHttpServletRequest("POST", "/api/bundles/preview")
        preview.servletPath = "/api/bundles/preview"
        val previewResponse = MockHttpServletResponse()
        filter.doFilter(preview, previewResponse, MockFilterChain())
        assertEquals(200, previewResponse.status)
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `bundles export token forbids bundle import`() {
        setAuth(JwtScopes.BUNDLES_EXPORT)
        val request = MockHttpServletRequest("POST", "/api/bundles/import")
        request.servletPath = "/api/bundles/import"
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        assertEquals(403, response.status)
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `scoped token allows bundles import`() {
        setAuth(JwtScopes.BUNDLES_IMPORT)
        val request = MockHttpServletRequest("POST", "/api/bundles/import")
        request.servletPath = "/api/bundles/import"
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        assertEquals(200, response.status)
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `jobs cancel token allows only POST jobs id cancel`() {
        setAuth(JwtScopes.JOBS_CANCEL)
        val id = "3f2a9c1e-0b7d-4e5f-9a8c-1234567890ab"

        val cancel = MockHttpServletRequest("POST", "/api/jobs/$id/cancel")
        cancel.servletPath = "/api/jobs/$id/cancel"
        val cancelResponse = MockHttpServletResponse()
        filter.doFilter(cancel, cancelResponse, MockFilterChain())
        assertEquals(200, cancelResponse.status)

        val otherIdValue = UUID.randomUUID().toString()
        val otherId = MockHttpServletRequest("POST", "/api/jobs/$otherIdValue/cancel")
        otherId.servletPath = "/api/jobs/$otherIdValue/cancel"
        val otherIdResponse = MockHttpServletResponse()
        filter.doFilter(otherId, otherIdResponse, MockFilterChain())
        assertEquals(200, otherIdResponse.status)

        for (forbidden in listOf("GET /api/jobs/$id/cancel", "POST /api/jobs", "POST /api/jobs/$id", "GET /api/jobs/$id/events", "POST /api/pages/import")) {
            val (method, path) = forbidden.split(' ')
            val request = MockHttpServletRequest(method, path)
            request.servletPath = path
            val response = MockHttpServletResponse()
            filter.doFilter(request, response, MockFilterChain())
            assertEquals(403, response.status, "forbidden: $forbidden")
        }
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `unscoped token is not restricted`() {
        setAuth(scope = null)
        val request = MockHttpServletRequest("GET", "/api/pages")
        request.servletPath = "/api/pages"
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        assertEquals(200, response.status)
        SecurityContextHolder.clearContext()
    }

    private fun setAuth(scope: String?) {
        val auth = UsernamePasswordAuthenticationToken(
            "editor",
            null,
            listOf(SimpleGrantedAuthority("ROLE_EDITOR"))
        )
        auth.details = JwtAuthDetails(scope)
        SecurityContextHolder.getContext().authentication = auth
    }
}
