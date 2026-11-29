package moe.styx.web.components.files

import com.github.mvysny.dynatest.DynaTest
import com.github.mvysny.kaributesting.v10.MockVaadin
import com.github.mvysny.kaributesting.v10._find
import com.vaadin.flow.component.Component
import com.vaadin.flow.component.UI
import com.vaadin.flow.component.button.Button
import com.vaadin.flow.component.checkbox.Checkbox
import com.vaadin.flow.component.dialog.Dialog
import com.vaadin.flow.component.tabs.TabSheet
import com.vaadin.flow.component.textfield.NumberField
import moe.styx.web.components.media.FileBrowserDialog
import moe.styx.web.components.mux.BrowseRoot
import moe.styx.web.components.mux.PathPickMode
import moe.styx.web.components.mux.ServerPathBrowserDialog
import java.io.File
import java.nio.file.Files

class FileManagerOverviewTest : DynaTest({
    beforeEach { MockVaadin.setup() }
    afterEach { MockVaadin.tearDown() }

    fun awaitDialogWithText(expectedText: String): Dialog {
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            MockVaadin.clientRoundtrip()
            val match = UI.getCurrent()._find<Dialog>().firstOrNull { dialog ->
                dialog.isOpened && dialog._find<Component>().any { it.element.text == expectedText }
            }
            if (match != null) return match
            Thread.sleep(20)
        }
        error("Timed out waiting for dialog containing '$expectedText'")
    }

    test("local file actions gate on selection and show delete/move confirmation dialogs with DB warnings and collision guard") {
        val base = Files.createTempDirectory("styx-fm-ui").toFile()
        try {
            val showDir = File(base, "InputA").apply { mkdirs() }
            val epFile = File(showDir, "ep01.mkv").apply { writeText("hello-world") }
            val destDir = File(base, "Dest").apply { mkdirs() }
            File(destDir, "InputA").apply { mkdirs() } // Intentional collision for move test

            val roots = listOf(ManagedRoot("anime", "Anime", base))
            val fakeRefs = listOf(
                DbFileReference(
                    entryGuid = "entry-1",
                    mediaId = "media-1",
                    entryNumber = "01",
                    filePath = epFile.absolutePath,
                )
            )
            val unconfiguredFtp = FtpBrowserSession(connectionStringProvider = { "" })

            val overview = FileManagerOverview(
                roots = roots,
                ftpSession = unconfiguredFtp,
                dbReferenceLookup = { fakeRefs },
            )
            UI.getCurrent().add(overview)

            val buttons = overview._find<Button>().associateBy { it.text }
            check(!buttons.getValue("Rename").isEnabled)
            check(!buttons.getValue("Copy").isEnabled)
            check(!buttons.getValue("Cut").isEnabled)
            check(!buttons.getValue("Delete").isEnabled)

            // Select InputA in the local FileTreeGrid
            val localGrid = overview._find<FileTreeGrid>().first()
            localGrid.select(showDir.toFileNode())
            check(buttons.getValue("Rename").isEnabled)
            check(buttons.getValue("Copy").isEnabled)
            check(buttons.getValue("Cut").isEnabled)
            check(buttons.getValue("Delete").isEnabled)

            // Trigger Delete Confirmation Dialog
            overview.openDeleteConfirmDialog()
            val deleteDialog = awaitDialogWithText("Confirm Permanent Deletion")
            val deleteTexts = deleteDialog._find<Component>().map { it.element.text }
            check(deleteTexts.any { it.contains("1 database MediaEntry record(s)") })
            check(deleteTexts.any { it.contains(showDir.absolutePath) })
            deleteDialog.close()

            // Trigger Move Confirmation Dialog with destination collision
            overview.openMoveConfirmDialog(listOf(showDir), destDir)
            val moveDialog = awaitDialogWithText("Confirm Move")
            val moveTexts = moveDialog._find<Component>().map { it.element.text }
            check(moveTexts.any { it.contains("1 database MediaEntry record(s)") })
            check(moveTexts.any { it.contains("InputA") && it.contains("[EXISTS]") })

            val moveConfirmBtn = moveDialog._find<Button>().single { it.text == "Move" }
            val overwriteCheck = moveDialog._find<Checkbox>().single { it.label == "Overwrite existing items in destination" }
            check(!moveConfirmBtn.isEnabled)
            overwriteCheck.value = true
            check(moveConfirmBtn.isEnabled)
            moveDialog.close()

            // Switch to FTP tab and verify defaults (52 MB/s cap, skip matching size checked)
            val tabSheet = overview._find<TabSheet>().single()
            tabSheet.selectedIndex = 1
            val speedField = overview._find<NumberField>().single { it.label == "Speed Cap (MB/s)" }
            check(speedField.value == 52.0)
            val skipCheck = overview._find<Checkbox>().single { it.label == "Skip existing files with matching size" }
            check(skipCheck.value)
        } finally {
            base.deleteRecursively()
        }
    }

    test("migrated ServerPathBrowserDialog and FileBrowserDialog use custom FileTreeGrid") {
        val base = Files.createTempDirectory("styx-picker-ui").toFile()
        try {
            val showDir = File(base, "Fool Night").apply { mkdirs() }
            val mkv = File(showDir, "ep01.mkv").apply { writeText("mkv") }

            var pickedDir: File? = null
            val pathDialog = ServerPathBrowserDialog(
                pickMode = PathPickMode.DIRECTORIES_ONLY,
                roots = listOf(BrowseRoot("Test Root", base)),
            ) { pickedDir = it }
            pathDialog.open()
            val pathGrid = pathDialog._find<FileTreeGrid>().single()
            pathGrid.select(showDir.toFileNode())
            pathDialog._find<Button>().single { it.text == "Select" }.click()
            val selectedDir = pickedDir
            check(selectedDir != null && isSameCanonicalPath(selectedDir, showDir))

            val browserDialog = FileBrowserDialog(allowMultiple = true, rootDir = base) {}
            browserDialog.open()
            val browserGrid = browserDialog._find<FileTreeGrid>().single()
            browserGrid.select(mkv.toFileNode())
            check(browserGrid.selectedItems.single().name == "ep01.mkv")
            browserDialog.close()
        } finally {
            base.deleteRecursively()
        }
    }
})
