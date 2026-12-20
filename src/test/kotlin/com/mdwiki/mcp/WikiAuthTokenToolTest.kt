package com.mdwiki.mcp

import com.mdwiki.error.ForbiddenException
import com.mdwiki.security.JwtScopes
import com.mdwiki.service.usecase.MintScopedRestTokenUseCase
import com.mdwiki.service.usecase.ScopedRestToken
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Instant

/**
 * `wiki_auth_token`: scope опционален (null/blank → pages:import, обратная совместимость агентов,
 * которые тул зовут без параметра), известный скоуп уходит в use case как есть, в ответе — usage-hint
 * реестра JwtScopes; отказ use case (неизвестный скоуп, READER) — та же MCP-ошибка, что и раньше.
 */
@ExtendWith(MockitoExtension::class)
class WikiAuthTokenToolTest {

    @Mock private lateinit var useCase: MintScopedRestTokenUseCase
    private lateinit var tool: WikiAuthTokenTool

    private val expiresAt = Instant.parse("2026-12-20T00:10:00Z")

    @BeforeEach
    fun setUp() {
        tool = WikiAuthTokenTool(useCase)
        SecurityContextHolder.getContext().authentication =
            TestingAuthenticationToken("editor", "n/a", "ROLE_EDITOR")
    }

    @AfterEach
    fun cleanUp() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `missing or blank scope defaults to pages import for backward compatibility`() {
        whenever(useCase.execute("editor", JwtScopes.PAGES_IMPORT))
            .thenReturn(ScopedRestToken("jwt-default", JwtScopes.PAGES_IMPORT, expiresAt, 600))

        for (scope in listOf(null, "", "   ")) {
            val result = tool.mint(scope)
            assertThat(result)
                .containsEntry("token", "jwt-default")
                .containsEntry("tokenType", "Bearer")
                .containsEntry("scope", JwtScopes.PAGES_IMPORT)
                .containsEntry("expiresAt", "2026-12-20T00:10:00Z")
                .containsEntry("expiresInSeconds", 600L)
                .containsEntry("usage", JwtScopes.usageHint(JwtScopes.PAGES_IMPORT))
        }
    }

    @Test
    fun `jobs cancel scope is minted verbatim with its cancel-route usage hint`() {
        whenever(useCase.execute("editor", JwtScopes.JOBS_CANCEL))
            .thenReturn(ScopedRestToken("jwt-cancel", JwtScopes.JOBS_CANCEL, expiresAt, 600))

        val result = tool.mint(JwtScopes.JOBS_CANCEL)

        assertThat(result).containsEntry("token", "jwt-cancel").containsEntry("scope", JwtScopes.JOBS_CANCEL)
        assertThat(result["usage"]).isEqualTo(JwtScopes.usageHint(JwtScopes.JOBS_CANCEL))
        assertThat(result["usage"].toString()).contains("/api/jobs/{id}/cancel")
    }

    @Test
    fun `unknown scope surfaces the use case error as an MCP error`() {
        whenever(useCase.execute("editor", "pages:delete"))
            .thenThrow(ForbiddenException("Unsupported token scope: pages:delete"))

        assertThatThrownBy { tool.mint("pages:delete") }
            .isInstanceOf(ForbiddenException::class.java)
            .hasMessageContaining("pages:delete")
        verify(useCase).execute("editor", "pages:delete")
    }

    @Test
    fun `unauthenticated call fails before touching the use case`() {
        SecurityContextHolder.clearContext()

        assertThatThrownBy { tool.mint(null) }
            .isInstanceOf(IllegalStateException::class.java)
        verifyNoInteractions(useCase)
    }
}
