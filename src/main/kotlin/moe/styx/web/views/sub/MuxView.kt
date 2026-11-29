package moe.styx.web.views.sub

import com.github.mvysny.karibudsl.v10.KComposite
import com.github.mvysny.karibudsl.v10.verticalLayout
import com.vaadin.flow.component.UI
import com.vaadin.flow.component.orderedlayout.VerticalLayout
import com.vaadin.flow.router.BeforeEvent
import com.vaadin.flow.router.HasUrlParameter
import com.vaadin.flow.router.OptionalParameter
import com.vaadin.flow.router.PageTitle
import com.vaadin.flow.router.Route
import com.vaadin.flow.server.VaadinRequest
import moe.styx.common.data.Media
import moe.styx.db.tables.MediaEntryTable
import moe.styx.db.tables.MediaTable
import moe.styx.web.checkAuth
import moe.styx.web.components.authProgress
import moe.styx.web.components.mux.ManualMuxOverview
import moe.styx.web.dbClient
import moe.styx.web.layout.MainLayout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.io.File

@Route("mux", layout = MainLayout::class)
@PageTitle("Styx - Muxing Tool")
class MuxView : KComposite(), HasUrlParameter<String> {
    private lateinit var container: VerticalLayout

    val root = ui {
        verticalLayout {
            isPadding = false
            isSpacing = false
            authProgress()
        }.also { container = it }
    }

    override fun setParameter(event: BeforeEvent?, @OptionalParameter parameter: String?) {
        val mediaId = parameter?.takeIf { it.isNotBlank() }
            ?: event?.location?.queryParameters?.parameters?.get("media")?.firstOrNull()?.takeIf { it.isNotBlank() }

        val media: Media? = mediaId?.let { id ->
            dbClient.transaction {
                MediaTable.query { selectAll().where { GUID eq id }.toList() }.firstOrNull()
            }
        }
        val showDir: File? = media?.let { found ->
            dbClient.transaction {
                MediaEntryTable.query { selectAll().where { mediaID eq found.GUID }.toList() }
            }.mapNotNull { File(it.filePath).parentFile?.takeIf(File::isDirectory) }
                .groupingBy { it.absolutePath }
                .eachCount()
                .maxByOrNull { it.value }
                ?.key
                ?.let(::File)
        }

        checkAuth(UI.getCurrent(), VaadinRequest.getCurrent(), minPerms = 99, parent = container) {
            ManualMuxOverview(initialMedia = media, initialShowDir = showDir)
        }
    }
}
