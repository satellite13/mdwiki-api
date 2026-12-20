package com.mdwiki.service.usecase

import com.mdwiki.config.JwtProperties
import com.mdwiki.error.ForbiddenException
import com.mdwiki.model.User
import com.mdwiki.model.UserRole
import com.mdwiki.repository.UserRepository
import com.mdwiki.security.JwtScopes
import com.mdwiki.service.JwtService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.whenever
import java.util.UUID

@ExtendWith(MockitoExtension::class)
class MintScopedRestTokenUseCaseTest {

    @Mock private lateinit var userRepository: UserRepository

    private val jwtProperties = JwtProperties(
        secret = "test-secret-key-that-is-at-least-256-bits-long-for-hmac-sha",
        expirationMs = 86_400_000,
        scopedExpirationMs = 600_000
    )
    private val jwtService = JwtService(jwtProperties)

    private fun useCase() = MintScopedRestTokenUseCase(userRepository, jwtService, jwtProperties)

    @Test
    fun `editor gets scoped pages import token`() {
        whenever(userRepository.findByUsername("editor")).thenReturn(
            User(id = UUID.randomUUID(), username = "editor", email = "e@e.com", passwordHash = "h", role = UserRole.EDITOR)
        )

        val minted = useCase().execute("editor")

        assertEquals(JwtScopes.PAGES_IMPORT, minted.scope)
        assertEquals(600, minted.expiresInSeconds)
        assertTrue(jwtService.validateToken(minted.token))
        val parsed = jwtService.parseToken(minted.token)
        assertEquals("editor", parsed.username)
        assertEquals(JwtScopes.PAGES_IMPORT, parsed.scope)
    }

    @Test
    fun `editor gets scoped attachments upload token`() {
        whenever(userRepository.findByUsername("editor")).thenReturn(
            User(id = UUID.randomUUID(), username = "editor", email = "e@e.com", passwordHash = "h", role = UserRole.EDITOR)
        )

        val minted = useCase().execute("editor", JwtScopes.ATTACHMENTS_UPLOAD)

        assertEquals(JwtScopes.ATTACHMENTS_UPLOAD, minted.scope)
        assertEquals(600, minted.expiresInSeconds)
        assertTrue(jwtService.validateToken(minted.token))
        assertEquals(JwtScopes.ATTACHMENTS_UPLOAD, jwtService.parseToken(minted.token).scope)
    }

    @Test
    fun `editor gets scoped bundles export token`() {
        whenever(userRepository.findByUsername("editor")).thenReturn(
            User(id = UUID.randomUUID(), username = "editor", email = "e@e.com", passwordHash = "h", role = UserRole.EDITOR)
        )

        val minted = useCase().execute("editor", JwtScopes.BUNDLES_EXPORT)

        assertEquals(JwtScopes.BUNDLES_EXPORT, minted.scope)
        assertEquals(JwtScopes.BUNDLES_EXPORT, jwtService.parseToken(minted.token).scope)
    }

    @Test
    fun `editor gets scoped jobs cancel token that opens only the cancel route`() {
        whenever(userRepository.findByUsername("editor")).thenReturn(
            User(id = UUID.randomUUID(), username = "editor", email = "e@e.com", passwordHash = "h", role = UserRole.EDITOR)
        )

        val minted = useCase().execute("editor", JwtScopes.JOBS_CANCEL)

        assertEquals(JwtScopes.JOBS_CANCEL, minted.scope)
        assertEquals(600, minted.expiresInSeconds)
        assertTrue(jwtService.validateToken(minted.token))
        val parsed = jwtService.parseToken(minted.token)
        assertEquals("editor", parsed.username)
        assertEquals(JwtScopes.JOBS_CANCEL, parsed.scope)
        // скоуп в токене открывает cancel-роут с любым id и не открывает прежние upload-роуты
        assertTrue(JwtScopes.allows(parsed.scope!!, "POST", "/api/jobs/${UUID.randomUUID()}/cancel"))
        assertFalse(JwtScopes.allows(parsed.scope!!, "POST", "/api/pages/import"))
        assertFalse(JwtScopes.allows(parsed.scope!!, "POST", "/api/jobs"))
    }

    @Test
    fun `admin can mint the jobs cancel scope too`() {
        whenever(userRepository.findByUsername("admin")).thenReturn(
            User(id = UUID.randomUUID(), username = "admin", email = "a@a.com", passwordHash = "h", role = UserRole.ADMIN)
        )

        val minted = useCase().execute("admin", JwtScopes.JOBS_CANCEL)

        assertEquals(JwtScopes.JOBS_CANCEL, jwtService.parseToken(minted.token).scope)
    }

    @Test
    fun `unknown scope is rejected`() {
        whenever(userRepository.findByUsername("editor")).thenReturn(
            User(id = UUID.randomUUID(), username = "editor", email = "e@e.com", passwordHash = "h", role = UserRole.EDITOR)
        )

        assertThrows<ForbiddenException> {
            useCase().execute("editor", "pages:delete")
        }
    }

    @Test
    fun `reader cannot mint token`() {
        whenever(userRepository.findByUsername("reader")).thenReturn(
            User(id = UUID.randomUUID(), username = "reader", email = "r@r.com", passwordHash = "h", role = UserRole.READER)
        )

        assertThrows<ForbiddenException> {
            useCase().execute("reader")
        }
    }
}
