package moe.styx.web.components.media

import com.github.mvysny.karibudsl.v10.*
import com.vaadin.flow.component.DetachEvent
import com.vaadin.flow.component.Key
import com.vaadin.flow.component.UI
import com.vaadin.flow.component.dialog.Dialog
import com.vaadin.flow.component.notification.Notification
import com.vaadin.flow.component.notification.NotificationVariant
import com.vaadin.flow.component.orderedlayout.FlexLayout
import com.vaadin.flow.component.textfield.TextField
import com.vaadin.flow.component.upload.receivers.MemoryBuffer
import com.vaadin.flow.theme.lumo.LumoUtility.*
import kotlinx.coroutines.runBlocking
import moe.styx.common.data.Image
import moe.styx.common.data.Media
import moe.styx.common.data.tmdb.StackType
import moe.styx.common.data.tmdb.TmdbImage
import moe.styx.common.data.tmdb.getFirstIDFromMap
import moe.styx.common.extension.toBoolean
import moe.styx.web.anilistClient
import moe.styx.web.createComponent
import moe.styx.web.data.tmdb.tmdbImageQuery
import moe.styx.web.topNotification
import moe.styx.web.util.coverImageURL
import moe.styx.web.util.downloadImageForStyx
import org.vaadin.lineawesome.LineAwesomeIcon
import pw.vodes.anilistkmp.ext.fetchMediaByID

class ImageDialog(val media: Media, val thumbnail: Boolean, val onClose: (Image?) -> Unit) : Dialog() {
    private var current: Image? = null
    private lateinit var urlField: TextField

    init {
        setWidthFull()
        maxWidth = "700px"
        verticalLayout {
            isPadding = false
            isSpacing = false
            setWidthFull()
            h3("Download from URL") { addClassNames(Padding.Bottom.MEDIUM) }
            verticalLayout {
                addClassNames(Padding.Horizontal.SMALL)
                setWidthFull()
                horizontalLayout {
                    setWidthFull()
                    urlField = textField {
                        setWidthFull()
                    }
                    contextMenu {
                        target = urlField
                        item("Open in new tab", clickListener = {
                            UI.getCurrent().page.open(urlField.value)
                        })
                    }
                    iconButton(LineAwesomeIcon.DOWNLOAD_SOLID.create()) {
                        addClickShortcut(Key.ENTER)
                        addClickShortcut(Key.NUMPAD_ENTER)
                        addClickListener {
                            if (urlField.value.isNullOrBlank())
                                return@addClickListener

                            val image = downloadImageForStyx(urlField.value, thumbnail)
                            if (image == null) {
                                topNotification("Could not download image for this ID!")
                                return@addClickListener
                            }
                            current = image
                            close()
                        }
                    }
                }
                horizontalLayout {
                    isPadding = false

                    button("From Anilist") {
                        addClassNames(Padding.Horizontal.SMALL)
                        onClick {
                            val id = media.getFirstIDFromMap(StackType.ANILIST)
                            if (id == null) {
                                topNotification("No AniList ID found in mappings!")
                                return@onClick
                            }
                            val data = runBlocking { anilistClient.fetchMediaByID(id).data }
                            val imageURL = if (thumbnail) data?.coverImageURL() else data?.bannerImage
                            if (imageURL.isNullOrBlank()) {
                                topNotification("Could not fetch images for this ID!")
                                return@onClick
                            }
                            urlField.value = imageURL
                        }
                    }
                    button("Choose from TMDB") {
                        addClassNames(Padding.Horizontal.SMALL)
                        onClick {
                            val id = media.getFirstIDFromMap(StackType.TMDB)
                            if (id == null) {
                                topNotification("No TMDB ID found in mappings!")
                                return@onClick
                            }
                            TMDBImageDialog(id, media.isSeries.toBoolean(), thumbnail) {
                                current = it
                                if (it != null)
                                    close()
                            }.open()
                        }
                    }
                }
            }
            h3("Upload File") { addClassNames(Padding.Vertical.MEDIUM) }
            upload(MemoryBuffer()) {
                addClassNames(Padding.Horizontal.SMALL)
                maxFiles = 1
                setAcceptedFileTypes("image/png", "image/webp", "image/jpeg")
                addFileRejectedListener {
                    Notification.show("Invalid file!", 1500, Notification.Position.MIDDLE).addThemeVariants(NotificationVariant.LUMO_ERROR)
                }
            }
        }
    }

    override fun onDetach(detachEvent: DetachEvent?) = onClose(current)
}

class TMDBImageDialog(val id: Int, val tv: Boolean, val thumbnail: Boolean, val onClose: (Image?) -> Unit) : Dialog() {
    private var selected: Image? = null

    init {
        setWidthFull()
        maxWidth = "700px"
        verticalLayout {
            height = "800px"
            val result = tmdbImageQuery(this@TMDBImageDialog.id, tv)
            if (result != null) {
                (if (thumbnail) result.posters else result.backdrops).sortedByDescending { it.voteCount }.forEach {
                    add(
                        imagePreview(it) {
                            selected = downloadImageForStyx(it.getURL(), thumbnail)
                            close()
                        }
                    )
                }
            } else {
                h3("Could not resolve tmdb images.")
            }
        }
    }

    override fun onDetach(detachEvent: DetachEvent?) = onClose(selected)
}

fun imagePreview(img: TmdbImage, onSelect: () -> Unit) = createComponent {
    val thumb = img.aspectRatio < 1
    flexLayout {
        addClassNames(Border.BOTTOM, BorderColor.CONTRAST_30, Padding.Bottom.MEDIUM, Gap.MEDIUM)
        setWidthFull()
        flexDirection = if (thumb) FlexLayout.FlexDirection.ROW else FlexLayout.FlexDirection.COLUMN
        maxHeight = if (thumb) "320px" else "365px"
        image(img.getPreviewURL()) {
            maxHeight = "280px"
            onClick {
                UI.getCurrent().page.open(img.getURL())
            }
        }
        flexLayout {
            setHeightFull()
            flexDirection = FlexLayout.FlexDirection.COLUMN
            var innerHtml = "Language: ${img.languageCode?.uppercase() ?: "Unknown"}<br>Votes: ${img.voteCount}" +
                "<br>Average Vote: ${img.voteAverage}<br>Resolution: ${img.width}x${img.height}"
            if (!thumb)
                innerHtml = innerHtml.replace("<br>", " — ")
            htmlSpan(innerHtml)
            button("Select") {
                maxWidth = "110px"
                addClassNames(Margin.Top.AUTO)
                onClick {
                    onSelect()
                }
            }
        }
    }
}
