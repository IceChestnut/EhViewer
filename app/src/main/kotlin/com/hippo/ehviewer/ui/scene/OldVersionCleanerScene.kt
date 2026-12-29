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

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.hippo.app.CheckBoxDialogBuilder
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.client.getThumbKey
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.OldVersionCleaner
import com.hippo.ehviewer.spider.DownloadInfoMagics.encodeMagicRequest
import com.hippo.ehviewer.widget.SimpleRatingView
import com.hippo.scene.Announcer
import com.hippo.util.launchIO
import com.hippo.util.withUIContext
import com.hippo.widget.LoadImageView
import com.hippo.yorozuya.ViewUtils
import kotlinx.coroutines.Job

/**
 * Lists the downloaded galleries that have old versions, allows the user to
 * select old versions and clean them.
 *
 * The scan of unanalyzed galleries runs without blocking the UI: a progress
 * bar is shown and the list is updated as soon as something is found.
 */
class OldVersionCleanerScene : ToolbarScene() {
    private var recyclerView: RecyclerView? = null
    private var adapter: OldVersionAdapter? = null
    private var scanProgress: ProgressBar? = null
    private var scanText: TextView? = null
    private var scanButton: MaterialButton? = null
    private var cleanButton: MaterialButton? = null
    private var emptyText: TextView? = null

    private val expanded = mutableSetOf<Long>()
    private val checked = mutableSetOf<Long>()
    private var rows: List<Row> = emptyList()
    private var scanning = false
    private var scanJob: Job? = null

    private sealed class Row {
        class Group(
            val newest: GalleryInfo,
            val newestDownloaded: Boolean,
            val oldVersions: List<DownloadInfo>,
            val expanded: Boolean,
        ) : Row()

        class Old(val old: DownloadInfo) : Row()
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
        cleanButton = view.findViewById<MaterialButton>(R.id.clean_button).apply {
            setOnClickListener { confirmClean() }
        }
        emptyText = view.findViewById(R.id.empty_text)
        rebuild()
        updateScanUi()
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setTitle(R.string.download_clean_old_versions_title)
        setNavigationIcon(R.drawable.v_arrow_left_dark_x24)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        scanJob?.cancel()
        scanJob = null
        recyclerView?.stopScroll()
        recyclerView = null
        adapter = null
        scanProgress = null
        scanText = null
        scanButton = null
        cleanButton = null
        emptyText = null
    }

    override fun onNavigationClick() {
        onBackPressed()
    }

    private fun pendingCount(): Int = DownloadManager.allDownloadInfoList.count { it.updateState == DownloadInfo.UPDATE_STATE_UNKNOWN }

    private fun rebuild() {
        val groups = OldVersionCleaner.loadGroups()
        val oldGids = groups.flatMap { it.oldVersions }.mapTo(mutableSetOf()) { it.gid }
        checked.retainAll(oldGids)
        val list = ArrayList<Row>()
        for (group in groups) {
            val isExpanded = group.newest.gid in expanded
            list.add(Row.Group(group.newest, group.newestDownloaded, group.oldVersions, isExpanded))
            if (isExpanded) {
                for (old in group.oldVersions) list.add(Row.Old(old))
            }
        }
        rows = list
        adapter?.notifyDataSetChanged()
        updateScanUi()
    }

    private fun updateScanUi() {
        val pending = pendingCount()
        scanButton?.text = if (scanning) {
            getString(R.string.download_clean_old_versions_stop)
        } else {
            getString(R.string.download_clean_old_versions_scan, pending)
        }
        scanButton?.isEnabled = scanning || pending > 0
        val hasRows = rows.isNotEmpty()
        recyclerView?.isVisible = hasRows
        emptyText?.isVisible = !hasRows && !scanning
        if (!hasRows && !scanning) {
            emptyText?.text = if (pending > 0) {
                getString(R.string.download_clean_old_versions_none)
            } else {
                getString(R.string.download_clean_old_versions_no_pending)
            }
        }
        cleanButton?.isVisible = hasRows
        cleanButton?.isEnabled = checked.isNotEmpty() && !scanning
        cleanButton?.text = getString(R.string.download_clean_old_versions_clean_selected, checked.size)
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
                    getString(R.string.download_clean_old_versions_scan_done, summary.total, summary.found)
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
        rebuild()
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
                lifecycleScope.launchIO {
                    OldVersionCleaner.clean(gids, deleteFiles)
                    withUIContext {
                        checked.clear()
                        rebuild()
                        showTip(getString(R.string.download_clean_old_versions_cleaned, gids.size), LENGTH_SHORT)
                    }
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
            (info as? DownloadInfo)?.newerGid?.let { newerGid ->
                DownloadManager.getDownloadInfo(newerGid)?.let { newer ->
                    append('\n').append(getString(R.string.download_clean_old_versions_new_version, EhUtils.getSuitableTitle(newer)))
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
    }

    private inner class OldVersionAdapter : RecyclerView.Adapter<OldVersionHolder>() {
        private val listThumbWidth: Int
        private val listThumbHeight: Int

        init {
            val calculator = layoutInflater.inflate(R.layout.item_gallery_list_thumb_height, null)
            ViewUtils.measureView(calculator, 1024, ViewGroup.LayoutParams.WRAP_CONTENT)
            listThumbHeight = calculator.measuredHeight
            listThumbWidth = listThumbHeight * 2 / 3
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): OldVersionHolder {
            val holder = OldVersionHolder(layoutInflater.inflate(R.layout.item_old_version, parent, false))
            holder.thumb.layoutParams = holder.thumb.layoutParams.apply {
                width = listThumbWidth
                height = listThumbHeight
            }
            return holder
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: OldVersionHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Group -> {
                    holder.arrow.isVisible = true
                    holder.check.isVisible = false
                    holder.arrow.text = if (row.expanded) "▾" else "▸"
                    holder.arrow.setOnClickListener { toggleGroup(row.newest.gid) }
                    bindInfo(holder, row.newest)
                    holder.oldState.text = getString(
                        R.string.download_clean_old_versions_group_old_count,
                        row.oldVersions.size,
                    ) + if (row.newestDownloaded) {
                        ""
                    } else {
                        " · " + getString(R.string.download_clean_old_versions_not_downloaded)
                    }
                    holder.itemView.setOnClickListener { showDetail(row.newest) }
                }
                is Row.Old -> {
                    holder.arrow.isVisible = false
                    holder.check.isVisible = true
                    holder.check.setOnCheckedChangeListener(null)
                    holder.check.isChecked = row.old.gid in checked
                    holder.check.setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked) checked.add(row.old.gid) else checked.remove(row.old.gid)
                        updateScanUi()
                    }
                    bindInfo(holder, row.old)
                    holder.oldState.text = getString(R.string.download_clean_old_versions_old_tag)
                    holder.itemView.setOnClickListener { showDetail(row.old) }
                }
            }
        }

        private fun bindInfo(holder: OldVersionHolder, info: GalleryInfo) {
            if (info is DownloadInfo) {
                info.thumb?.let {
                    holder.thumb.load(getThumbKey(info.gid), encodeMagicRequest(info), hardware = false)
                }
                holder.uploader.isVisible = true
                holder.rating.isVisible = true
                holder.category.isVisible = true
                holder.uploader.text = info.uploader
                holder.rating.rating = info.rating
                holder.category.text = EhUtils.getCategory(info.category)
                holder.category.setBackgroundColor(EhUtils.getCategoryColor(info.category))
            } else {
                holder.uploader.isVisible = false
                holder.rating.isVisible = false
                holder.category.isVisible = false
            }
            holder.title.text = EhUtils.getSuitableTitle(info)
        }
    }
}
