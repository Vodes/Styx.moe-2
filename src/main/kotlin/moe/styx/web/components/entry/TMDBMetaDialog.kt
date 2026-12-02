package moe.styx.web.components.entry

import com.github.mvysny.karibudsl.v10.*
import com.vaadin.flow.component.UI
import com.vaadin.flow.component.checkbox.Checkbox
import com.vaadin.flow.component.dialog.Dialog
import com.vaadin.flow.theme.lumo.LumoUtility
import com.vaadin.flow.theme.lumo.LumoUtility.Padding
import moe.styx.common.data.MappingCollection
import moe.styx.common.data.Media
import moe.styx.common.data.MediaEntry
import moe.styx.common.data.TMDBMapping
import moe.styx.common.data.tmdb.StackType
import moe.styx.common.data.tmdb.TmdbEpisode
import moe.styx.common.data.tmdb.getMappingForEpisode
import moe.styx.common.extension.padString
import moe.styx.common.json
import moe.styx.common.util.launchGlobal
import moe.styx.db.tables.ChangesTable
import moe.styx.db.tables.MediaEntryTable
import moe.styx.db.tables.MediaTable
import moe.styx.downloader.utils.getRemoteEpisodes
import moe.styx.web.createComponent
import moe.styx.web.data.tmdb.parseDateUnix
import moe.styx.web.dbClient
import moe.styx.web.topNotification
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll

class TMDBMetaDialog(val media: Media) : Dialog() {

    private lateinit var useReleaseDatesCheckbx: Checkbox
    private lateinit var updateMediaAddedTime: Checkbox

    init {
        setSizeFull()
        maxWidth = "750px"
        maxHeight = "94%"
        val collection = runCatching { json.decodeFromString<MappingCollection>(media.metadataMap!!) }.getOrNull()

        verticalLayout main@{
            setSizeFull()
            if (collection == null) {
                h2("Could not find mapping for this media.")
                return@main
            }
            val episodes =
                dbClient.transaction { MediaEntryTable.query { selectAll().where { mediaID eq media.GUID }.toList() } }
            val grouped = episodes.groupBy { collection.getMappingForEpisode<TMDBMapping>(it.entryNumber, StackType.TMDB) }
            horizontalLayout {
                button("Import metadata") {
                    onClick {
                        doImport(grouped)
                        UI.getCurrent().page.reload()
                    }
                }
                useReleaseDatesCheckbx = checkBox("Use release dates") { value = true }
            }
            updateMediaAddedTime = checkBox("Update 'added' date of Media")
            grouped.forEach { (mapping, entries) ->
                verticalLayout(false) {
                    addClassNames(LumoUtility.Border.TOP)
                    style.set("border-width", "thick")

                    if (mapping == null) {
                        htmlSpan("Could not find mapping for episodes:<br>${entries.map { it.entryNumber }}") {
                            addClassNames(Padding.Vertical.MEDIUM, LumoUtility.Border.ALL)
                        }
                        return@verticalLayout
                    }
                    val (metaEN, metaDE) = mapping.getRemoteEpisodes { topNotification(it) }
                    entries.sortedBy { it.entryNumber.toDoubleOrNull() ?: 0.0 }.forEachIndexed { index, entry ->
                        val number = entry.entryNumber.toDouble() + mapping.offset
                        val epMetaEN =
                            metaEN.find { (if (it.order != null) it.order!! + 1 else it.episodeNumber) == number.toInt() }
                        val epMetaDE =
                            metaDE.find { (if (it.order != null) it.order!! + 1 else it.episodeNumber) == number.toInt() }
                        init(episodeMetaview(entry, index, epMetaEN, epMetaDE))
                    }
                }
            }
        }
    }

    private fun doImport(grouped: Map<TMDBMapping?, List<MediaEntry>>) {
        dbClient.transaction {
            val dates = mutableSetOf<Long>()
            grouped.forEach groups@{ (mapping, entries) ->
                if (mapping == null) {
                    return@groups
                }
                val (metaEN, metaDE) = mapping.getRemoteEpisodes()
                entries.forEach { entry ->
                    val number = entry.entryNumber.toDouble() + mapping.offset
                    val epMetaEN =
                        metaEN.find { (if (it.order != null) it.order!! + 1 else it.episodeNumber) == number.toInt() }
                    val epMetaDE =
                        metaDE.find { (if (it.order != null) it.order!! + 1 else it.episodeNumber) == number.toInt() }
                    if (epMetaEN == null)
                        return@forEach
                    val nameEN = epMetaEN.filteredName()
                    val nameDE = epMetaDE?.filteredName() ?: ""
                    val newEntry = entry.copy(
                        nameEN = nameEN.ifBlank { entry.nameEN },
                        nameDE = nameDE.ifBlank { entry.nameDE },
                        synopsisEN = epMetaEN.overview.ifBlank { entry.synopsisEN },
                        synopsisDE = (epMetaDE?.overview ?: "").ifBlank { entry.synopsisDE },
                        timestamp = (
                            if (useReleaseDatesCheckbx.value && !epMetaEN.airDate.isNullOrBlank())
                                epMetaEN.parseDateUnix()
                            else
                                entry.timestamp
                            ).also { dates.add(it) }
                    )
                    MediaEntryTable.upsertItem(newEntry)
                }
            }
            if (updateMediaAddedTime.value) {
                val newMedia = media.copy(added = dates.min())
                MediaTable.upsertItem(newMedia)
            }
        }
        launchGlobal { dbClient.asyncTransaction { ChangesTable.setToNow(true, true) } }
    }
}

fun episodeMetaview(entry: MediaEntry, index: Int, epMetaEN: TmdbEpisode?, epMetaDE: TmdbEpisode?) = createComponent {
    verticalLayout(false) {
        if (index != 0)
            addClassNames(LumoUtility.Border.TOP, LumoUtility.BorderColor.CONTRAST_30)
        if (epMetaEN == null) {
            h4("No remote episode for ${entry.entryNumber} found.") { addClassNames(Padding.Vertical.MEDIUM) }
        } else {
            val remote = if (epMetaEN.order != null) epMetaEN.order!! + 1 else epMetaEN.episodeNumber
            h4("EP${entry.entryNumber} | TMDB: ${remote.padString(2)}") {
                addClassNames(Padding.Top.MEDIUM)
            }
            verticalLayout(false) {
                addClassNames(Padding.Bottom.MEDIUM)
                htmlSpan("<b>Title EN</b>: ${epMetaEN.name}")
                htmlSpan("<b>Title DE</b>: ${epMetaDE?.name ?: "/"}")
                if (epMetaEN.overview.isNotBlank())
                    details("Summary EN") { nativeLabel(epMetaEN.overview) }
                if (!epMetaDE?.overview.isNullOrBlank())
                    details("Summary DE") { nativeLabel(epMetaDE!!.overview) }
            }
        }
    }
}
