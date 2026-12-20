package com.mdwiki.service

import tools.jackson.module.kotlin.jsonMapper
import tools.jackson.module.kotlin.kotlinModule
import com.mdwiki.dto.CreateFolderRequest
import com.mdwiki.dto.FolderDeletePageAction
import com.mdwiki.dto.MoveFolderRequest
import com.mdwiki.dto.UpdateFolderRequest
import com.mdwiki.model.Folder
import com.mdwiki.model.Page
import com.mdwiki.model.User
import com.mdwiki.model.UserRole
import com.mdwiki.repository.FolderRepository
import com.mdwiki.repository.PageRepository
import com.mdwiki.repository.UserRepository
import com.mdwiki.service.usecase.DeletePageUseCase
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.junit.jupiter.MockitoSettings
import org.mockito.quality.Strictness
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.*
import java.io.File
import java.util.Optional
import java.util.UUID

@ExtendWith(MockitoExtension::class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FolderServiceTest {
    private val objectMapper = jsonMapper { addModule(kotlinModule()) }

    @Mock private lateinit var folderRepository: FolderRepository
    @Mock private lateinit var pageRepository: PageRepository
    @Mock private lateinit var userRepository: UserRepository
    @Mock private lateinit var wikiFileService: WikiFileService
    @Mock private lateinit var treeEventsService: TreeEventsService
    @Mock private lateinit var deletePageUseCase: DeletePageUseCase
    @Mock private lateinit var syncService: SyncService

    private lateinit var folderService: FolderService

    @BeforeEach
    fun setUp() {
        whenever(userRepository.findByUsername(any())).thenReturn(
            User(UUID.randomUUID(), "testuser", "default@test", "x", UserRole.EDITOR)
        )
        val stubDir = File(System.getProperty("java.io.tmpdir"))
        whenever(wikiFileService.ensureFolderDirectory(any())).thenReturn(stubDir)
        whenever(wikiFileService.resolveFolderDirectory(any())).thenReturn(stubDir)
        doNothing().whenever(wikiFileService).moveFolderDirectory(any(), any())
        doNothing().whenever(wikiFileService).deleteFolderDirectory(any())
        doNothing().whenever(wikiFileService).relocatePageFile(any(), any())
        folderService = FolderService(
            folderRepository,
            pageRepository,
            wikiFileService,
            treeEventsService,
            deletePageUseCase,
            syncService,
            FolderAccessPolicy(userRepository)
        )
    }

    @Test
    fun `getTree builds correct hierarchy`() {
        val rootFolder = Folder(id = UUID.randomUUID(), name = "docs")
        val childFolder = Folder(id = UUID.randomUUID(), name = "guides", parent = rootFolder)

        val rootPage = Page(id = UUID.randomUUID(), slug = "home", title = "Home")
        val childPage = Page(id = UUID.randomUUID(), slug = "guide-1", title = "Guide 1", folder = childFolder)

        whenever(folderRepository.findAll()).thenReturn(listOf(rootFolder, childFolder))
        whenever(pageRepository.findAllByDeletedAtIsNull()).thenReturn(listOf(rootPage, childPage))

        val tree = folderService.getTree("testuser")

        assertEquals(2, tree.size) // root folder + root page
        val folderNode = tree.first { it.type == "folder" }
        assertEquals("docs", folderNode.name)
        assertEquals("folder-${rootFolder.id}", folderNode.id)

        // Child folder inside docs
        assertEquals(1, folderNode.children.size)
        val guidesNode = folderNode.children[0]
        assertEquals("guides", guidesNode.name)
        assertEquals("folder", guidesNode.type)

        // Page inside guides
        assertEquals(1, guidesNode.children.size)
        assertEquals("Guide 1", guidesNode.children[0].name)
        assertEquals("page", guidesNode.children[0].type)
        assertEquals("guide-1", guidesNode.children[0].slug)

        // Root page
        val pageNode = tree.first { it.type == "page" }
        assertEquals("Home", pageNode.name)
        assertEquals("home", pageNode.slug)
    }

    @Test
    fun `user tree hides other owners PKM folder and pages`() {
        val alice = User(UUID.randomUUID(), "alice", "alice@test", "x", UserRole.EDITOR)
        val bob = User(UUID.randomUUID(), "bob", "bob@test", "x", UserRole.EDITOR)
        val aliceInbox = Folder(UUID.randomUUID(), "Inbox", createdBy = alice, owner = alice)
        val bobInbox = Folder(UUID.randomUUID(), "Inbox", createdBy = bob, owner = bob)
        val alicePage = Page(UUID.randomUUID(), "alice-capture", "Alice", folder = aliceInbox)
        val bobPage = Page(UUID.randomUUID(), "bob-capture", "Bob", folder = bobInbox)
        whenever(folderRepository.findAll()).thenReturn(listOf(aliceInbox, bobInbox))
        whenever(pageRepository.findAllByDeletedAtIsNull()).thenReturn(listOf(alicePage, bobPage))
        whenever(userRepository.findByUsername("alice")).thenReturn(alice)

        val tree = folderService.getTree("alice")

        assertEquals(1, tree.size)
        assertEquals("alice-capture", tree.single().children.single().slug)
    }

    @Test
    fun `getTree sorts pages with natural order for numbered titles`() {
        val chapter9 = Page(id = UUID.randomUUID(), slug = "chapter-9", title = "Глава 9: Обучение и адаптация")
        val chapter10 = Page(id = UUID.randomUUID(), slug = "chapter-10", title = "Глава 10: Протокол контекста модели (MCP)")

        whenever(folderRepository.findAll()).thenReturn(emptyList())
        whenever(pageRepository.findAllByDeletedAtIsNull()).thenReturn(listOf(chapter10, chapter9))

        val tree = folderService.getTree("testuser")
        val pages = tree.filter { it.type == "page" }

        assertEquals(2, pages.size)
        assertEquals("Глава 9: Обучение и адаптация", pages[0].name)
        assertEquals("Глава 10: Протокол контекста модели (MCP)", pages[1].name)
    }

    @Test
    fun `getTree omits soft-deleted pages`() {
        val active = Page(id = UUID.randomUUID(), slug = "kept", title = "Kept")
        whenever(folderRepository.findAll()).thenReturn(emptyList())
        whenever(pageRepository.findAllByDeletedAtIsNull()).thenReturn(listOf(active))

        val tree = folderService.getTree("testuser")

        assertEquals(1, tree.size)
        assertEquals("kept", tree.single().slug)
        verify(pageRepository, never()).findAll()
    }

    @Test
    fun `getTree uses frontmatter title for page nodes`() {
        val page = Page(
            id = UUID.randomUUID(),
            slug = "agentic-patterns-glava-2-marshrutizaciya",
            title = "agentic-patterns-glava-2-marshrutizaciya",
            contentMd = "---\ntitle: Глава 2. Маршрутизация\n---\n# Body"
        ).apply {
            frontmatterMeta = objectMapper.readTree("""{"title":"Глава 2. Маршрутизация"}""")
        }
        whenever(folderRepository.findAll()).thenReturn(emptyList())
        whenever(pageRepository.findAllByDeletedAtIsNull()).thenReturn(listOf(page))

        val tree = folderService.getTree("testuser")

        assertEquals("Глава 2. Маршрутизация", tree.single().name)
        assertEquals("agentic-patterns-glava-2-marshrutizaciya", tree.single().slug)
    }

    @Test
    fun `create folder`() {
        val user = User(id = UUID.randomUUID(), username = "testuser", email = "t@t.com", passwordHash = "h")
        whenever(userRepository.findByUsername("testuser")).thenReturn(user)
        whenever(folderRepository.existsByOwnerIsNullAndParentIdIsNullAndName("new-folder")).thenReturn(false)
        whenever(folderRepository.save(any<Folder>())).thenAnswer {
            val f = it.arguments[0] as Folder
            Folder(id = UUID.randomUUID(), name = f.name, parent = f.parent, createdBy = f.createdBy)
        }

        val result = folderService.create(CreateFolderRequest(name = "new-folder"), "testuser")

        assertEquals("new-folder", result.name)
        assertNull(result.parentId)
        verify(folderRepository).save(argThat<Folder> { name == "new-folder" })
    }

    @Test
    fun `create folder throws on duplicate name`() {
        whenever(folderRepository.existsByOwnerIsNullAndParentIdIsNullAndName("existing")).thenReturn(true)

        assertThrows<com.mdwiki.error.ConflictException> {
            folderService.create(CreateFolderRequest(name = "existing"), "testuser")
        }
    }

    @Test
    fun `rename folder`() {
        val folderId = UUID.randomUUID()
        val folder = Folder(id = folderId, name = "old-name")
        whenever(folderRepository.findById(folderId)).thenReturn(Optional.of(folder))
        whenever(folderRepository.existsByOwnerIsNullAndParentIdIsNullAndName("new-name")).thenReturn(false)
        whenever(folderRepository.save(any<Folder>())).thenAnswer { it.arguments[0] }

        val result = folderService.rename(folderId, UpdateFolderRequest(name = "new-name"), "testuser")

        assertEquals("new-name", result.name)
    }

    @Test
    fun `move folder`() {
        val folderId = UUID.randomUUID()
        val targetId = UUID.randomUUID()
        val folder = Folder(id = folderId, name = "movable")
        val target = Folder(id = targetId, name = "target")

        whenever(folderRepository.findById(folderId)).thenReturn(Optional.of(folder))
        whenever(folderRepository.findById(targetId)).thenReturn(Optional.of(target))
        whenever(folderRepository.save(any<Folder>())).thenAnswer { it.arguments[0] }

        val result = folderService.move(folderId, MoveFolderRequest(parentId = targetId), "testuser")

        assertEquals(targetId, result.parentId)
    }

    @Test
    fun `move folder rejects circular reference`() {
        val parentId = UUID.randomUUID()
        val childId = UUID.randomUUID()
        val parent = Folder(id = parentId, name = "parent")
        val child = Folder(id = childId, name = "child", parent = parent)

        whenever(folderRepository.findById(parentId)).thenReturn(Optional.of(parent))
        whenever(folderRepository.findById(childId)).thenReturn(Optional.of(child))

        assertThrows<IllegalArgumentException> {
            folderService.move(parentId, MoveFolderRequest(parentId = childId), "testuser")
        }
    }

    @Test
    fun `move folder rejects self-reference`() {
        val folderId = UUID.randomUUID()
        val folder = Folder(id = folderId, name = "self")

        whenever(folderRepository.findById(folderId)).thenReturn(Optional.of(folder))

        assertThrows<IllegalArgumentException> {
            folderService.move(folderId, MoveFolderRequest(parentId = folderId), "testuser")
        }
    }

    @Test
    fun `delete folder cascades to children`() {
        val parentId = UUID.randomUUID()
        val childId = UUID.randomUUID()
        val grandchildId = UUID.randomUUID()
        val parent = Folder(id = parentId, name = "parent")
        val child = Folder(id = childId, name = "child", parent = parent)
        val grandchild = Folder(id = grandchildId, name = "grandchild", parent = child)

        whenever(folderRepository.findById(parentId)).thenReturn(Optional.of(parent))
        whenever(folderRepository.findAll()).thenReturn(listOf(parent, child, grandchild))
        whenever(pageRepository.findByFolderId(any())).thenReturn(emptyList())

        folderService.delete(parentId, "testuser")

        verify(folderRepository).delete(parent)
    }

    @Test
    fun `delete folder hard-deletes pages in subtree`() {
        val folderId = UUID.randomUUID()
        val folder = Folder(id = folderId, name = "doomed")
        val page = Page(id = UUID.randomUUID(), slug = "orphan", title = "Orphan", folder = folder)

        whenever(folderRepository.findById(folderId)).thenReturn(Optional.of(folder))
        whenever(folderRepository.findAll()).thenReturn(listOf(folder))
        whenever(pageRepository.findByFolderId(folderId)).thenReturn(listOf(page))

        folderService.delete(folderId, "testuser", FolderDeletePageAction.DELETE)

        verify(deletePageUseCase).executePreAuthorized(
            "orphan",
            DeletePageUseCase.DeleteMode.HARD,
            scheduleReconcile = false,
            ignoreLocked = true
        )
        verify(pageRepository, never()).saveAll(any<List<Page>>())
        verify(folderRepository).delete(folder)
        verify(syncService).scheduleReconcileFromDisk()
    }

    @Test
    fun `delete folder hard-deletes soft-deleted pages that still reference folder`() {
        val folderId = UUID.randomUUID()
        val folder = Folder(id = folderId, name = "doomed")
        val trashed = Page(
            id = UUID.randomUUID(),
            slug = "trashed",
            title = "Trashed",
            folder = folder,
            deletedAt = java.time.Instant.now()
        )

        whenever(folderRepository.findById(folderId)).thenReturn(Optional.of(folder))
        whenever(folderRepository.findAll()).thenReturn(listOf(folder))
        whenever(pageRepository.findByFolderId(folderId)).thenReturn(listOf(trashed))

        folderService.delete(folderId, "testuser", FolderDeletePageAction.DELETE)

        verify(deletePageUseCase).executePreAuthorized(
            "trashed",
            DeletePageUseCase.DeleteMode.HARD,
            scheduleReconcile = false,
            ignoreLocked = true
        )
        verify(folderRepository).delete(folder)
    }

    @Test
    fun `delete folder moves pages to root when requested`() {
        val folderId = UUID.randomUUID()
        val folder = Folder(id = folderId, name = "doomed")
        val page = Page(id = UUID.randomUUID(), slug = "orphan", title = "Orphan", folder = folder)

        whenever(folderRepository.findById(folderId)).thenReturn(Optional.of(folder))
        whenever(folderRepository.findAll()).thenReturn(listOf(folder))
        whenever(pageRepository.findByFolderId(folderId)).thenReturn(listOf(page))

        folderService.delete(folderId, "testuser", FolderDeletePageAction.MOVE_TO_ROOT)

        assertNull(page.folder)
        verify(wikiFileService).relocatePageFile(page, null)
        verify(pageRepository).saveAll(listOf(page))
        verify(deletePageUseCase, never()).executePreAuthorized(any(), any(), any(), any())
        verify(folderRepository).delete(folder)
    }
}
