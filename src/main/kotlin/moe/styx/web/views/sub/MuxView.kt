package moe.styx.web.views.sub

import com.github.mvysny.karibudsl.v10.KComposite
import com.github.mvysny.karibudsl.v10.verticalLayout
import com.vaadin.flow.component.UI
import com.vaadin.flow.router.PageTitle
import com.vaadin.flow.router.Route
import com.vaadin.flow.server.VaadinRequest
import moe.styx.web.checkAuth
import moe.styx.web.components.authProgress
import moe.styx.web.components.mux.ManualMuxOverview
import moe.styx.web.layout.MainLayout

@Route("mux", layout = MainLayout::class)
@PageTitle("Styx - Muxing Tool")
class MuxView : KComposite() {
    val root = ui {
        verticalLayout {
            isPadding = false
            isSpacing = false
            authProgress()
        }.also { vert ->
            checkAuth(UI.getCurrent(), VaadinRequest.getCurrent(), minPerms = 99, parent = vert) {
                ManualMuxOverview()
            }
        }
    }
}
