/*
 * Copyright 2026 Moedog
 *
 * This file is part of EhViewer
 *
 * EhViewer is free software: you can redistribute it and/or
 * modify it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * EhViewer is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY
 * or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with EhViewer.
 * If not, see <https://www.gnu.org/licenses/>.
 */
package com.hippo.ehviewer.ui.scene

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil3.dispose
import com.google.android.material.button.MaterialButton
import com.hippo.app.CheckBoxDialogBuilder
import com.hippo.ehviewer.EhApplication.Companion.application
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.client.getThumbKey
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.DownloadService
import com.hippo.ehviewer.download.OldVersionCleaner
import com.hippo.ehviewer.spider.DownloadInfoMagics.encodeMagicRequest
import com.hippo.ehviewer.widget.SimpleRatingView
import com.hippo.scene.Announcer
import com.hippo.util.ExceptionUtils
import com.hippo.util.isAtLeastT
import com.hippo.util.launchIO
import com.hippo.util.launchUI
import com.hippo.util.runSuspendCatching
import com.hippo.util.withUIContext
import com.hippo.widget.LoadImageView
import com.hippo.yorozuya.FileUtils
import com.hippo.yorozuya.ViewUtils
import kotlinx.coroutines.Job

/**
 * Lists the downloaded galleries that have old versions, allows the user to
 * select old versions and clean them, or download missing latest versions.
 *
 * The scan of unanalyzed galleries runs without blocking the UI: a progress
 * bar is shown and the list is updated as soon as something is found.
 */
class OldVersionCleanerScene :
    ToolbarScene(),
    DownloadManager.DownloadInfoListener {
    private var recyclerView: RecyclerView? = null
    private var adapter: OldVersionAdapter? = null
    private var scanProgress: ProgressBar? = null
    private var scanText: TextView? = null
    private var scanButton: MaterialButton? = null
    private var actionsPanel: View? = null
    private var selectSafeButton: MaterialButton? = null
    private var toggleExpandButton: MaterialButton? = null
    private var cleanButton: MaterialButton? = null
    private var emptyText: TextView? = null

    private val expanded = mutableSetOf<Long>()
    private val checked = mutableSetOf<Long>()
    private val downloadingGids = mutableSetOf<Long>()
    private val sizeCache = mutableMapOf<Long, Long>()
    private val lastKnownStates = mutableMapOf<Long, Int>()
    private var groups: List<OldVersionCleaner.OldVersionGroup> = emptyList()
    private var scanning = false
    private var scanJob: Job? = null
    private var sizeJob: Job? = null

    private sealed class Row {
        class Group(
            val newest: GalleryInfo,
            val newestDownloaded: Boolean,
            val newestState: Int,
            val oldCount: Int,
            val inheritedLabel: String?,
            val expanded: Boolean,
            val downloading: Boolean,
        ) : Row()

        class Old(
            val old: DownloadInfo,
            val checked: Boolean,
            val sizeBytes: Long?,
        ) : Row()
    }

    override fun onCreateViewWithToolbar(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.scene_old_version_cleaner, container, false)
        val rv = view.findViewById<RecyclerView>(R.id.recycler_view)
        val newAdapter = OldVersionAdapter()
        rv.layoutManager = LinearLayoutManager(context, RecyclerView.VERTICAL, false)
        rv.adapter = newAdapter
        adapter = newAdapter
        recyclerView = rv
        scanProgress = view.findViewById(R.id.scan_progress)
        scanText = view.findViewById(R.id.scan_text)
        scanButton = view.findViewById<MaterialButton>(R.id.scan_button).apply {
            setOnClickListener { if (scanning) stopScan() else startScan() }
        }
        actionsPanel = view.findViewById(R.id.actions_panel)
        selectSafeButton = view.findViewById<MaterialButton>(R.id.select_safe_button).apply {
            setOnClickListener { toggleSelectSafe() }
        }
        toggleExpandButton = view.findViewById<MaterialButton>(R.id.toggle_expand_button).apply {
            setOnClickListener { toggleExpandAll() }
        }
        cleanButton = view.findViewById<MaterialButton>(R.id.clean_button).apply {
            setOnClickListener { confirmClean() }
        }
        emptyText = view.findViewById(R.id.empty_text)
        DownloadManager.addDownloadInfoListener(this)
        rebuild()
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setTitle(R.string.download_clean_old_versions_title)
        setNavigationIcon(R.drawable.v_arrow_left_dark_x24)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        DownloadManager.removeDownloadInfoListener(this)
        scanJob?.cancel()
        scanJob = null
        sizeJob?.cancel()
        sizeJob = null
        recyclerView?.stopScroll()
        recyclerView = null
        adapter = null
        scanProgress = null
        scanText = null
        scanButton = null
        actionsPanel = null
        selectSafeButton = null
        toggleExpandButton = null
        cleanButton = null
        emptyText = null
    }

    override fun onNavigationClick() {
        onBackPressed()
    }

    override fun onAdd(info: DownloadInfo, list: List<DownloadInfo>, position: Int) {
        downloadingGids.remove(info.gid)
        rebuild()
    }

    override fun onUpdate(info: DownloadInfo, list: List<DownloadInfo>) {
        val prevState = lastKnownStates[info.gid]
        if (prevState != null && prevState != info.state) {
            rebuild()
        }
    }

    override fun onUpdateAll() {
        rebuild()
    }

    override fun onReload() {
        rebuild()
    }

    override fun onChange() {
        rebuild()
    }

    override fun onRenameLabel(from: String, to: String) {}

    override fun onRemove(info: DownloadInfo, list: List<DownloadInfo>, position: Int) {
        sizeCache.remove(info.gid)
        rebuild()
    }

    override fun onUpdateLabels() {}

    private fun pendingCount(): Int = DownloadManager.allDownloadInfoList.count { it.updateState == DownloadInfo.UPDATE_STATE_UNKNOWN }

    private fun safeOldGids(): Set<Long> = groups
        .asSequence()
        .filter { it.newestDownloaded && it.newestFinished }
        .flatMap { it.oldVersions.asSequence() }
        .mapTo(mutableSetOf()) { it.gid }

    private fun rebuild() {
        val loaded = OldVersionCleaner.loadGroups()
        groups = loaded
        val oldGids = loaded.flatMap { it.oldVersions }.mapTo(mutableSetOf()) { it.gid }
        checked.retainAll(oldGids)
        lastKnownStates.clear()
        for (group in loaded) {
            (group.newest as? DownloadInfo)?.let { lastKnownStates[it.gid] = it.state }
            for (old in group.oldVersions) lastKnownStates[old.gid] = old.state
        }
        submitRows()
        scheduleSizeCalculation(oldGids)
    }

    private fun submitRows() {
        val list = ArrayList<Row>()
        for (group in groups) {
            val isExpanded = group.newest.gid in expanded
            val newestState = (group.newest as? DownloadInfo)?.state ?: DownloadInfo.STATE_INVALID
            list.add(
                Row.Group(
                    newest = group.newest,
                    newestDownloaded = group.newestDownloaded,
                    newestState = newestState,
                    oldCount = group.oldVersions.size,
                    inheritedLabel = group.inheritedLabel,
                    expanded = isExpanded,
                    downloading = group.newest.gid in downloadingGids,
                ),
            )
            if (isExpanded) {
                for (old in group.oldVersions) {
                    list.add(Row.Old(old, old.gid in checked, sizeCache[old.gid]))
                }
            }
        }
        adapter?.submitList(list)
        updateScanUi()
    }

    private fun scheduleSizeCalculation(oldGids: Set<Long>) {
        val missing = oldGids.filter { it !in sizeCache }
        if (missing.isEmpty()) return
        sizeJob?.cancel()
        sizeJob = lifecycleScope.launchIO {
            val computed = HashMap<Long, Long>(missing.size)
            for (gid in missing) {
                computed[gid] = OldVersionCleaner.computeDownloadSize(gid)
            }
            withUIContext {
                sizeCache.putAll(computed)
                submitRows()
            }
        }
    }

    private fun updateScanUi() {
        val pending = pendingCount()
        scanButton?.text = if (scanning) {
            getString(R.string.download_clean_old_versions_stop)
        } else {
            getString(R.string.download_clean_old_versions_scan, pending)
        }
        scanButton?.isEnabled = scanning || pending > 0
        val hasRows = groups.isNotEmpty()
        actionsPanel?.isVisible = hasRows
        recyclerView?.isVisible = hasRows
        emptyText?.isVisible = !hasRows && !scanning
        if (!hasRows && !scanning) {
            emptyText?.text = if (pending > 0) {
                getString(R.string.download_clean_old_versions_none)
            } else {
                getString(R.string.download_clean_old_versions_no_pending)
            }
        }
        if (hasRows) {
            val safeCount = safeOldGids().size
            selectSafeButton?.text = getString(R.string.download_clean_old_versions_select_safe, safeCount)
            selectSafeButton?.isEnabled = safeCount > 0 && !scanning
            val allExpanded = groups.all { it.newest.gid in expanded }
            toggleExpandButton?.text = getString(
                if (allExpanded) {
                    R.string.download_clean_old_versions_collapse_all
                } else {
                    R.string.download_clean_old_versions_expand_all
                },
            )
        }
        cleanButton?.isVisible = hasRows
        cleanButton?.isEnabled = checked.isNotEmpty() && !scanning
        val selectedBytes = checked.sumOf { sizeCache[it] ?: 0L }
        cleanButton?.text = if (checked.isNotEmpty() && selectedBytes > 0L) {
            getString(
                R.string.download_clean_old_versions_clean_selected_size,
                checked.size,
                FileUtils.humanReadableByteCount(selectedBytes, false),
            )
        } else {
            getString(R.string.download_clean_old_versions_clean_selected, checked.size)
        }
    }

    private fun toggleSelectSafe() {
        val safeGids = safeOldGids()
        if (safeGids.isEmpty()) return
        if (checked.containsAll(safeGids)) {
            checked.removeAll(safeGids)
        } else {
            checked.addAll(safeGids)
            for (group in groups) {
                if (group.newestDownloaded && group.newestFinished) {
                    expanded.add(group.newest.gid)
                }
            }
        }
        submitRows()
    }

    private fun toggleExpandAll() {
        if (groups.all { it.newest.gid in expanded }) {
            expanded.clear()
        } else {
            groups.forEach { expanded.add(it.newest.gid) }
        }
        submitRows()
    }

    private fun downloadNewest(group: Row.Group) {
        val activity = mainActivity ?: return
        val gid = group.newest.gid
        val token = group.newest.token ?: return
        if (!downloadingGids.add(gid)) return
        submitRows()
        lifecycleScope.launchIO {
            val result = runSuspendCatching { EhEngine.getGalleryDetail(EhUrl.getGalleryDetailUrl(gid, token)) }
            withUIContext {
                downloadingGids.remove(gid)
                val detail = result.getOrNull()
                if (detail != null) {
                    if (isAtLeastT) {
                        application.topActivity?.checkAndRequestNotificationPermission()
                    }
                    val label = group.inheritedLabel?.takeIf { DownloadManager.containLabel(it) }
                    val intent = Intent(activity, DownloadService::class.java).apply {
                        action = DownloadService.ACTION_START
                        putExtra(DownloadService.KEY_LABEL, label)
                        putExtra(DownloadService.KEY_GALLERY_INFO, detail)
                    }
                    ContextCompat.startForegroundService(activity, intent)
                    showTip(R.string.added_to_download_list, LENGTH_SHORT)
                } else {
                    result.exceptionOrNull()?.let { e ->
                        showTip(ExceptionUtils.getReadableString(e), LENGTH_SHORT)
                    }
                }
                submitRows()
            }
        }
    }

    private fun startScan() {
        if (scanning) return
        val total = pendingCount()
        if (total <= 0) {
            showTip(R.string.download_clean_old_versions_no_pending, LENGTH_SHORT)
            return
        }
        scanning = true
        scanProgress?.apply {
            isVisible = true
            max = total
            progress = 0
        }
        scanText?.text = getString(R.string.download_clean_old_versions_scanning_progress, 0, total)
        updateScanUi()
        scanJob = lifecycleScope.launchIO {
            val summary = OldVersionCleaner.scanPending(
                onProgress = { done, totalCount ->
                    withUIContext {
                        scanProgress?.progress = done
                        scanText?.text =
                            getString(R.string.download_clean_old_versions_scanning_progress, done, totalCount)
                    }
                },
                onFound = { withUIContext { rebuild() } },
            )
            withUIContext {
                scanning = false
                scanJob = null
                scanProgress?.isVisible = false
                scanText?.text =
                    getString(R.string.download_clean_old_versions_scan_done, summary.scanned, summary.found)
                if (summary.quotaReached) {
                    showTip(R.string.download_clean_old_versions_quota, LENGTH_LONG)
                }
                rebuild()
            }
        }
    }

    private fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        scanning = false
        scanProgress?.isVisible = false
        scanText?.text = ""
        updateScanUi()
    }

    private fun toggleGroup(gid: Long) {
        if (!expanded.add(gid)) expanded.remove(gid)
        submitRows()
    }

    private fun confirmClean() {
        val context = context ?: return
        val gids = checked.toList()
        if (gids.isEmpty()) return
        val builder = CheckBoxDialogBuilder(
            context,
            getString(R.string.download_clean_old_versions_message, gids.size),
            getString(R.string.download_clean_old_versions_check_text),
            Settings.removeImageFiles,
        )
        builder.setTitle(R.string.download_clean_old_versions_title)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val deleteFiles = builder.isChecked
                Settings.putRemoveImageFiles(deleteFiles)
                lifecycleScope.launchUI {
                    OldVersionCleaner.clean(gids, deleteFiles)
                    checked.clear()
                    gids.forEach { sizeCache.remove(it) }
                    rebuild()
                    showTip(getString(R.string.download_clean_old_versions_cleaned, gids.size), LENGTH_SHORT)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showDetail(info: GalleryInfo) {
        val context = context ?: return
        val message = buildString {
            append(getString(R.string.key_gid)).append(": ").append(info.gid).append('\n')
            append(getString(R.string.key_title)).append(": ").append(info.title ?: "").append('\n')
            append(getString(R.string.key_title_jpn)).append(": ").append(info.titleJpn ?: "").append('\n')
            append(getString(R.string.key_uploader)).append(": ").append(info.uploader ?: "").append('\n')
            append(getString(R.string.key_category)).append(": ").append(EhUtils.getCategory(info.category)).append('\n')
            append(getString(R.string.key_posted)).append(": ").append(info.posted ?: "").append('\n')
            append(getString(R.string.key_rating)).append(": ").append(info.rating).append('\n')
            append(getString(R.string.key_language)).append(": ").append(info.simpleLanguage ?: "").append('\n')
            (info as? DownloadInfo)?.let { dl ->
                val newerTitle = dl.newerGid?.let { DownloadManager.getDownloadInfo(it)?.let(EhUtils::getSuitableTitle) }
                    ?: dl.newerTitle
                if (!newerTitle.isNullOrEmpty()) {
                    append('\n').append(getString(R.string.download_clean_old_versions_new_version, newerTitle))
                }
            }
        }
        AlertDialog.Builder(context)
            .setTitle(EhUtils.getSuitableTitle(info))
            .setMessage(message)
            .setPositiveButton(R.string.download_clean_old_versions_view_detail) { _, _ -> openGalleryDetail(info) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openGalleryDetail(info: GalleryInfo) {
        val args = Bundle().apply {
            putString(GalleryDetailScene.KEY_ACTION, GalleryDetailScene.ACTION_GALLERY_INFO)
            putParcelable(GalleryDetailScene.KEY_GALLERY_INFO, info)
        }
        startScene(Announcer(GalleryDetailScene::class.java, args))
    }

    private inner class OldVersionHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val arrow: TextView = itemView.findViewById(R.id.expand_arrow)
        val check: CheckBox = itemView.findViewById(R.id.check)
        val thumb: LoadImageView = itemView.findViewById(R.id.thumb)
        val title: TextView = itemView.findViewById(R.id.title)
        val uploader: TextView = itemView.findViewById(R.id.uploader)
        val rating: SimpleRatingView = itemView.findViewById(R.id.rating)
        val category: TextView = itemView.findViewById(R.id.category)
        val oldState: TextView = itemView.findViewById(R.id.old_state)
        val downloadNewest: MaterialButton = itemView.findViewById(R.id.download_newest)
    }

    private object RowDiffCallback : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean = when {
            oldItem is Row.Group && newItem is Row.Group -> oldItem.newest.gid == newItem.newest.gid
            oldItem is Row.Old && newItem is Row.Old -> oldItem.old.gid == newItem.old.gid
            else -> false
        }

        override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean = when {
            oldItem is Row.Group && newItem is Row.Group ->
                oldItem.newestDownloaded == newItem.newestDownloaded &&
                    oldItem.newestState == newItem.newestState &&
                    oldItem.oldCount == newItem.oldCount &&
                    oldItem.expanded == newItem.expanded &&
                    oldItem.downloading == newItem.downloading &&
                    oldItem.newest.title == newItem.newest.title
            oldItem is Row.Old && newItem is Row.Old ->
                oldItem.checked == newItem.checked &&
                    oldItem.sizeBytes == newItem.sizeBytes &&
                    oldItem.old.title == newItem.old.title
            else -> false
        }
    }

    private inner class OldVersionAdapter : ListAdapter<Row, OldVersionHolder>(RowDiffCallback) {
        private val listThumbWidth: Int
        private val listThumbHeight: Int
        private val groupStartMargin: Int
        private val childStartMargin: Int

        init {
            val calculator = layoutInflater.inflate(R.layout.item_gallery_list_thumb_height, null)
            ViewUtils.measureView(calculator, 1024, ViewGroup.LayoutParams.WRAP_CONTENT)
            listThumbHeight = calculator.measuredHeight
            listThumbWidth = listThumbHeight * 2 / 3
            val density = resources.displayMetrics.density
            groupStartMargin = (2 * density).toInt()
            childStartMargin = (24 * density).toInt()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): OldVersionHolder {
            val holder = OldVersionHolder(layoutInflater.inflate(R.layout.item_old_version, parent, false))
            holder.thumb.layoutParams = holder.thumb.layoutParams.apply {
                width = listThumbWidth
                height = listThumbHeight
            }
            return holder
        }

        override fun onBindViewHolder(holder: OldVersionHolder, position: Int) {
            val row = getItem(position)
            val lp = holder.itemView.layoutParams as? ViewGroup.MarginLayoutParams
            val targetStart = if (row is Row.Old) childStartMargin else groupStartMargin
            if (lp != null && lp.marginStart != targetStart) {
                lp.marginStart = targetStart
                holder.itemView.layoutParams = lp
            }
            when (row) {
                is Row.Group -> {
                    holder.arrow.isVisible = true
                    holder.check.isVisible = false
                    holder.arrow.text = if (row.expanded) "▾" else "▸"
                    holder.arrow.setOnClickListener { toggleGroup(row.newest.gid) }
                    bindInfo(holder, row.newest)
                    holder.oldState.text = getString(
                        R.string.download_clean_old_versions_group_old_count,
                        row.oldCount,
                    ) + if (row.newestDownloaded) {
                        ""
                    } else {
                        " · " + getString(R.string.download_clean_old_versions_not_downloaded)
                    }
                    val canDownload = !row.newestDownloaded && row.newest.token != null
                    holder.downloadNewest.isVisible = canDownload
                    holder.downloadNewest.isEnabled = !row.downloading
                    holder.downloadNewest.setOnClickListener(
                        if (canDownload) View.OnClickListener { downloadNewest(row) } else null,
                    )
                    holder.itemView.setOnClickListener { showDetail(row.newest) }
                }
                is Row.Old -> {
                    holder.arrow.isVisible = false
                    holder.check.isVisible = true
                    holder.downloadNewest.isVisible = false
                    holder.downloadNewest.setOnClickListener(null)
                    holder.check.setOnCheckedChangeListener(null)
                    holder.check.isChecked = row.checked
                    holder.check.setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked) checked.add(row.old.gid) else checked.remove(row.old.gid)
                        submitRows()
                    }
                    bindInfo(holder, row.old)
                    val tag = getString(R.string.download_clean_old_versions_old_tag)
                    val size = row.sizeBytes
                    holder.oldState.text = if (size != null && size > 0L) {
                        "$tag · ${FileUtils.humanReadableByteCount(size, false)}"
                    } else {
                        tag
                    }
                    holder.itemView.setOnClickListener { showDetail(row.old) }
                }
            }
        }

        private fun bindInfo(holder: OldVersionHolder, info: GalleryInfo) {
            if (info is DownloadInfo) {
                if (info.thumb != null) {
                    holder.thumb.isVisible = true
                    holder.thumb.load(getThumbKey(info.gid), encodeMagicRequest(info), hardware = false)
                } else {
                    holder.thumb.dispose()
                    holder.thumb.setImageDrawable(null)
                    holder.thumb.isVisible = false
                }
                holder.uploader.isVisible = true
                holder.rating.isVisible = true
                holder.category.isVisible = true
                holder.uploader.text = info.uploader
                holder.rating.rating = info.rating
                holder.category.text = EhUtils.getCategory(info.category)
                holder.category.setBackgroundColor(EhUtils.getCategoryColor(info.category))
            } else {
                holder.thumb.dispose()
                holder.thumb.setImageDrawable(null)
                holder.thumb.isVisible = false
                holder.uploader.isVisible = false
                holder.rating.isVisible = false
                holder.category.isVisible = false
            }
            holder.title.text = EhUtils.getSuitableTitle(info)
        }
    }
}
