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
import moe.styx.web.checkAuth
import moe.styx.web.components.authProgress
import moe.styx.web.components.files.FileManagerOverview
import moe.styx.web.layout.MainLayout

@Route("files", layout = MainLayout::class)
@PageTitle("Styx - File Manager")
class FileManagerView : KComposite(), HasUrlParameter<String> {
    private lateinit var container: VerticalLayout

    val root = ui {
        verticalLayout {
            isPadding = false
            isSpacing = false
            authProgress()
        }.also { container = it }
    }

    override fun setParameter(event: BeforeEvent?, @OptionalParameter parameter: String?) {
        val initialPath = event?.location?.queryParameters?.parameters
            ?.get("path")
            ?.firstOrNull()
            ?.takeIf { it.isNotBlank() }

        checkAuth(UI.getCurrent(), VaadinRequest.getCurrent(), minPerms = 99, parent = container) {
            FileManagerOverview(initialPath = initialPath)
        }
    }
}
