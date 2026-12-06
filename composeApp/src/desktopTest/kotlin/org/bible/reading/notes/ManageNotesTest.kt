package org.bible.reading.notes

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.bible.reading.App
import org.bible.reading.notes.ui.distinctNoteModuleFilters
import org.bible.reading.notes.ui.filterManagedNotes
import org.bible.reading.notes.ui.resolveNoteModule
import org.bible.reading.notes.ui.selectAllVisibleNotes
import org.bible.reading.notes.ui.toggleNoteSelection
import org.bible.reading.ui.MainAppTab
import org.bible.reading.ui.PlanState
import org.crosswire.jsword.book.Book
import org.crosswire.jsword.book.BookCategory
import org.crosswire.jsword.book.BookMetaData
import org.crosswire.jsword.book.basic.AbstractPassageBook
import org.crosswire.jsword.book.basic.DefaultBookMetaData
import org.crosswire.jsword.book.filter.SourceFilter
import org.crosswire.jsword.book.sword.SwordBookDriver
import org.crosswire.jsword.book.sword.processing.RawTextToXmlProcessor
import org.crosswire.jsword.passage.Key
import org.crosswire.jsword.passage.PassageKeyFactory
import org.crosswire.jsword.versification.system.Versifications
import org.jdom2.Content
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManageNotesTest {

    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().apply {
        deleteOnExit()
    }

    private fun createDummyBook(
        initials: String,
        name: String,
        category: BookCategory = BookCategory.BIBLE
    ): Book {
        val bmd = object : DefaultBookMetaData(SwordBookDriver.instance(), name, category) {
            override fun getInitials(): String = initials
            override fun getName(): String = name
        }.apply {
            putProperty(BookMetaData.KEY_VERSIFICATION, "KJV")
        }
        val v11n = Versifications.instance().getVersification("KJV")
        val emptyKey = PassageKeyFactory.instance().createEmptyKeyList(v11n)
        return object : AbstractPassageBook(bmd, null) {
            override fun getGlobalKeyList(): Key = emptyKey
            override fun contains(key: Key): Boolean = false
            override fun getRawText(key: Key): String = ""
            override fun getFilter(): SourceFilter? = null
            override fun getOsis(key: Key, processor: RawTextToXmlProcessor): MutableList<Content> = mutableListOf()
            override fun setRawText(key: Key, rawData: String) {}
            override fun setAliasKey(alias: Key, source: Key) {}
        }
    }

    @Test
    fun testResolveNoteModuleAndFilters() {
        val kjv = createDummyBook("KJV", "King James Version", BookCategory.BIBLE)
        val mhc = createDummyBook("MHC", "Matthew Henry Commentary", BookCategory.COMMENTARY)
        val books = listOf(kjv, mhc)

        val resolvedKjv = resolveNoteModule("KJV", books)
        assertTrue(resolvedKjv.isInstalled)
        assertEquals("King James Version (KJV)", resolvedKjv.displayName)
        assertEquals("Bible", resolvedKjv.categoryLabel)

        val resolvedMissing = resolveNoteModule("OLDMOD", books)
        assertFalse(resolvedMissing.isInstalled)
        assertEquals("OLDMOD (Not installed)", resolvedMissing.displayName)

        val n1 = StudyNote(id = "1", moduleKey = "KJV", title = "Romans 8 Reflections", body = "No condemnation", updatedAt = "2026-11-29T10:00:00")
        val n2 = StudyNote(id = "2", moduleKey = "MHC", title = "Psalm 23", body = "Shepherd psalm notes", updatedAt = "2026-11-29T12:00:00")
        val n3 = StudyNote(id = "3", moduleKey = "OLDMOD", title = "Grace Study", body = "Old module content", updatedAt = "2026-11-29T11:00:00")
        val all = listOf(n1, n2, n3)

        val filters = distinctNoteModuleFilters(all, books)
        assertEquals(3, filters.size)
        assertTrue(filters.any { it.moduleKey == "KJV" && it.displayName == "King James Version (KJV)" && it.noteCount == 1 })

        // Search matches title, body, and resolved book display name
        assertEquals(listOf(n2, n3, n1), filterManagedNotes(all, "", null, books))
        assertEquals(listOf(n1), filterManagedNotes(all, "king james", null, books))
        assertEquals(listOf(n2), filterManagedNotes(all, "shepherd", null, books))
        assertEquals(listOf(n3), filterManagedNotes(all, "", "OLDMOD", books))

        // Selection helpers
        val sel1 = toggleNoteSelection(emptySet(), "1")
        assertEquals(setOf("1"), sel1)
        assertEquals(emptySet(), toggleNoteSelection(sel1, "1"))
        assertEquals(setOf("1", "2", "3"), selectAllVisibleNotes(sel1, all))
    }

    @Test
    fun testDeleteNotesSingleAndBatchUpdatesRepositoryAndDisk() = runBlocking {
        val appDir = tempDir("manage_notes_delete_test")
        val repo = NotesRepository(appDir)

        val n1 = repo.createNote("KJV", "First KJV Note")
        repo.updateNote(n1.id, "First KJV Note", "Body 1")
        val n2 = repo.createNote("KJV", "Second KJV Note")
        repo.updateNote(n2.id, "Second KJV Note", "Body 2")
        val n3 = repo.createNote("MHC", "Commentary Note")
        repo.updateNote(n3.id, "Commentary Note", "Body 3")

        assertTrue(repo.notes.first { it.id == n1.id }.isDefault)
        assertFalse(repo.notes.first { it.id == n2.id }.isDefault)

        // Delete default KJV note + MHC note together; n2 should be promoted to default for KJV
        val deletedCount = repo.deleteNotesAsync(listOf(n1.id, n3.id))
        assertEquals(2, deletedCount)
        assertEquals(1, repo.notes.size)
        assertEquals(n2.id, repo.notes.single().id)
        assertTrue(repo.notes.single().isDefault)

        // Reload from disk to confirm deletion and default promotion persisted
        val reloaded = NotesRepository(appDir)
        assertEquals(1, reloaded.notes.size)
        assertEquals(n2.id, reloaded.notes.single().id)
        assertTrue(reloaded.notes.single().isDefault)
    }

    @Test
    fun testExportNotesSeparatelyAndCombined() = runBlocking {
        val appDir = tempDir("manage_notes_export_app")
        val exportDir = tempDir("manage_notes_export_out")
        val repo = NotesRepository(appDir)

        val n1 = repo.createNote("KJV", "Shared Title").also {
            repo.updateNote(it.id, "Shared Title", "First body")
        }
        val n2 = repo.createNote("MHC", "Shared Title").also {
            repo.updateNote(it.id, "Shared Title", "Second body")
        }
        val blankTitle = repo.createNote("KJV", "   ").also {
            repo.updateNote(it.id, "   ", "Body without title")
        }

        val currentNotes = listOf(
            repo.notes.first { it.id == n1.id },
            repo.notes.first { it.id == n2.id },
            repo.notes.first { it.id == blankTitle.id }
        )

        val separateFiles = repo.exportNotesSeparatelyAsync(
            notesToExport = currentNotes,
            directory = exportDir.absolutePath,
            format = NoteExportFormat.MARKDOWN,
            moduleDisplayNameResolver = { key -> if (key == "KJV") "King James Version (KJV)" else key }
        )
        assertEquals(3, separateFiles.size)
        assertEquals(3, separateFiles.map { it.name.lowercase() }.toSet().size, "Duplicate titles must not overwrite each other")
        assertTrue(separateFiles.all { it.exists() })
        assertTrue(separateFiles[0].readText().contains("King James Version (KJV)"))
        assertTrue(separateFiles[1].readText().contains("Second body"))
        assertTrue(separateFiles[2].name.startsWith("note_"))

        val combinedFile = repo.exportNotesCombinedAsync(
            notesToExport = currentNotes,
            directory = exportDir.absolutePath,
            fileName = "my_bundle",
            format = NoteExportFormat.PLAIN_TEXT,
            moduleDisplayNameResolver = { key -> if (key == "KJV") "King James Version (KJV)" else key }
        )
        assertTrue(combinedFile.exists())
        assertEquals("my_bundle.txt", combinedFile.name)
        val combinedText = combinedFile.readText()
        assertTrue(combinedText.contains("Exported Study Notes (3)"))
        assertTrue(combinedText.contains("First body"))
        assertTrue(combinedText.contains("Second body"))
        assertTrue(combinedText.contains("Body without title"))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun extractAllNodes(scene: ImageComposeScene): List<SemanticsNode> {
        val sceneField = scene.javaClass.getDeclaredField("scene").apply { isAccessible = true }
        val composeScene = sceneField.get(scene)
        val mainOwnerField = composeScene.javaClass.getDeclaredField("mainOwner").apply { isAccessible = true }
        val layersField = composeScene.javaClass.getDeclaredField("layers").apply { isAccessible = true }

        fun extractSemanticsOwner(rootNodeOwner: Any): SemanticsOwner? {
            val method = generateSequence<Class<*>>(rootNodeOwner.javaClass) { it.superclass }
                .mapNotNull { cls -> runCatching { cls.getDeclaredMethod("getSemanticsOwner") }.getOrNull() }
                .firstOrNull()
                ?.apply { isAccessible = true }
            return method?.invoke(rootNodeOwner) as? SemanticsOwner
        }

        val owners = mutableListOf<SemanticsOwner>()
        mainOwnerField.get(composeScene)?.let { extractSemanticsOwner(it) }?.let { owners.add(it) }
        val layers = (layersField.get(composeScene) as? Iterable<*>) ?: emptyList<Any>()
        for (layer in layers) {
            if (layer == null) continue
            val ownerField = generateSequence<Class<*>>(layer.javaClass) { it.superclass }
                .mapNotNull { cls -> runCatching { cls.getDeclaredField("owner") }.getOrNull() }
                .firstOrNull()
                ?.apply { isAccessible = true }
            val layerOwner = ownerField?.get(layer) ?: continue
            extractSemanticsOwner(layerOwner)?.let { owners.add(it) }
        }
        return owners.flatMap { it.getAllSemanticsNodes(false) }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun testManageNotesTabVisibleAndRendersNotesInTopNav() {
        val tempDir = tempDir("manage_notes_ui_test")
        val state = PlanState(planStorageDir = tempDir)
        val bookInitials = state.swordManager.installedBooks.firstOrNull()?.initials ?: "KJV"
        val created = state.notesRepository.createNote(bookInitials, "Sermon on the Mount")
        state.notesRepository.updateNote(created.id, "Sermon on the Mount", "Blessed are the meek.")

        val scene = ImageComposeScene(
            width = 1280,
            height = 850,
            density = Density(1f),
            coroutineContext = Dispatchers.Unconfined
        ) {
            App(state)
        }
        try {
            var t = 0L
            scene.render(t)

            val initialTexts = extractAllNodes(scene).flatMap { node ->
                node.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()
            }
            assertTrue("Notes" in initialTexts, "Top nav should render 'Notes' tab")

            val manageTabNode = extractAllNodes(scene).firstOrNull { n ->
                n.config.getOrElseNullable(SemanticsProperties.Text) { null }
                    ?.any { it.text == "Notes" } == true &&
                    n.config.contains(SemanticsActions.OnClick)
            } ?: extractAllNodes(scene).first { n ->
                n.config.getOrElseNullable(SemanticsProperties.Text) { null }
                    ?.any { it.text == "Notes" } == true
            }

            val bounds = manageTabNode.boundsInWindow
            val center = Offset((bounds.left + bounds.right) / 2f, (bounds.top + bounds.bottom) / 2f)
            scene.sendPointerEvent(PointerEventType.Move, center)
            scene.sendPointerEvent(
                PointerEventType.Press,
                center,
                buttons = PointerButtons(isPrimaryPressed = true),
                button = PointerButton.Primary
            )
            scene.sendPointerEvent(
                PointerEventType.Release,
                center,
                buttons = PointerButtons(isPrimaryPressed = false),
                button = PointerButton.Primary
            )
            t += 16_000_000L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)

            assertEquals(MainAppTab.MANAGE_NOTES, state.currentTab)
            val manageTexts = extractAllNodes(scene).flatMap { node ->
                node.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()
            }
            assertTrue(
                manageTexts.any { it.contains("Sermon on the Mount") },
                "Manage Notes view should display saved note titles"
            )
            assertTrue(
                manageTexts.any { it.contains(bookInitials) },
                "Manage Notes view should display associated book/module"
            )
        } finally {
            scene.close()
        }
    }
}
