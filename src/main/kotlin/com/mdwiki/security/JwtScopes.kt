package com.mdwiki.security

object JwtScopes {
    const val PAGES_IMPORT = "pages:import"
    const val ATTACHMENTS_UPLOAD = "attachments:upload"
    const val BUNDLES_EXPORT = "bundles:export"
    const val BUNDLES_IMPORT = "bundles:import"
    const val JOBS_CANCEL = "jobs:cancel"

    /**
     * Allowed REST route: HTTP method + servlet path. [path] is either a literal servlet path or a
     * template whose `{name}` segments match any single non-empty path segment (e.g. `/api/jobs/{id}/cancel`,
     * where `id` is a job UUID the client chooses at call time).
     */
    data class Route(val method: String, val path: String) {
        private val templateSegments: List<String>? = if ('{' in path) path.split('/') else null

        fun matchesPath(servletPath: String): Boolean {
            val template = templateSegments ?: return path == servletPath
            val actual = servletPath.split('/')
            return actual.size == template.size && template.zip(actual).all { (expected, segment) ->
                if (expected.isTemplateVariable()) segment.isNotEmpty() else expected == segment
            }
        }

        private fun String.isTemplateVariable(): Boolean = length > 2 && startsWith('{') && endsWith('}')
    }

    /** Registry: scope → allowed REST routes (method + servlet path). */
    private val policies: Map<String, Set<Route>> = mapOf(
        PAGES_IMPORT to setOf(Route("POST", "/api/pages/import")),
        ATTACHMENTS_UPLOAD to setOf(Route("POST", "/api/attachments")),
        BUNDLES_EXPORT to setOf(
            Route("POST", "/api/bundles/preview"),
            Route("POST", "/api/bundles/export")
        ),
        BUNDLES_IMPORT to setOf(Route("POST", "/api/bundles/import")),
        JOBS_CANCEL to setOf(Route("POST", "/api/jobs/{id}/cancel")),
    )

    fun isKnown(scope: String): Boolean = scope.isNotBlank() && scope in policies

    fun allows(scope: String, method: String, servletPath: String): Boolean {
        val allowed = policies[scope] ?: return false
        return allowed.any { it.method.equals(method, ignoreCase = true) && it.matchesPath(servletPath) }
    }

    fun usageHint(scope: String): String = when (scope) {
        PAGES_IMPORT ->
            "Authorization: Bearer <token> → POST /api/pages/import (multipart field 'files')"
        ATTACHMENTS_UPLOAD ->
            "Authorization: Bearer <token> → POST /api/attachments (multipart field 'file', optional pageId)"
        BUNDLES_EXPORT ->
            "Authorization: Bearer <token> → POST /api/bundles/preview or POST /api/bundles/export (JSON body pageSlugs/folderIds)"
        BUNDLES_IMPORT ->
            "Authorization: Bearer <token> → POST /api/bundles/import (multipart field 'file', optional targetFolderId)"
        JOBS_CANCEL ->
            "Authorization: Bearer <token> → POST /api/jobs/{id}/cancel (owner or ADMIN; QUEUED → CANCELLED, RUNNING → cancel_requested)"
        else -> "Unknown scope: $scope"
    }
}

/** Stored in Authentication.details for scoped JWTs. */
data class JwtAuthDetails(val scope: String?)
