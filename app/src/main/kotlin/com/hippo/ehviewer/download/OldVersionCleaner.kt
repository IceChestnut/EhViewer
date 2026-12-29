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
package com.hippo.ehviewer.download

import android.util.Log
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.data.BaseGalleryInfo
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.client.exception.QuotaExceededException
import com.hippo.ehviewer.client.parser.GalleryDetailParser
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.network.StatusCodeException
import com.hippo.util.launchIO
import com.hippo.util.runSuspendCatching
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Scans the download list for galleries that have a newer version, records the
 * result on the download entries (DownloadInfo.updateState / newerGid ...) and
 * cleans the old versions the user selected.
 *
 * The site exposes the "newer version" relation on both sides: the older
 * gallery's page has a "Newer Version" list (gnd), the newer gallery's page
 * has a Parent field. Both are used here; no title similarity search.
 *
 * Requests are throttled with the configured download delay and stop as soon
 * as the quota is hit (509).
 */
object OldVersionCleaner {
    private const val TAG = "OldVersionCleaner"
    private const val MAX_PARENT_DEPTH = 8

    class OldVersionGroup(
        val newest: GalleryInfo,
        val newestDownloaded: Boolean,
        val oldVersions: List<DownloadInfo>,
    )

    class ScanSummary(
        val total: Int,
        val found: Int,
        val quotaReached: Boolean,
    )

    private val paceLock = Mutex()
    private var lastRequest = TimeSource.Monotonic.markNow()

    private suspend fun pace() {
        val delayMs = Settings.downloadDelay.coerceAtLeast(0).toLong()
        paceLock.withLock {
            val wait = delayMs - lastRequest.elapsedNow().inWholeMilliseconds
            if (wait > 0) delay(wait)
            lastRequest = TimeSource.Monotonic.markNow()
        }
    }

    /** Builds the groups (newest + its old versions) from the persisted state. */
    fun loadGroups(): List<OldVersionGroup> {
        val all = DownloadManager.allDownloadInfoList.toList()
        val byGid = all.associateBy { it.gid }
        return all
            .filter { it.updateState == DownloadInfo.UPDATE_STATE_HAS_NEWER && it.newerGid != null }
            .groupBy { it.newerGid!! }
            .map { (newerGid, olds) ->
                val downloaded = byGid[newerGid]
                if (downloaded != null) {
                    OldVersionGroup(downloaded, true, olds)
                } else {
                    OldVersionGroup(
                        BaseGalleryInfo(
                            gid = newerGid,
                            token = olds.first().newerToken,
                            title = olds.first().newerTitle,
                        ),
                        false,
                        olds,
                    )
                }
            }
            .sortedBy { it.newest.title.orEmpty() }
    }

    /**
     * Scans all download entries that have not been analyzed yet
     * (updateState == UPDATE_STATE_UNKNOWN), oldest first. Results are written
     * to the download entries as they are found; gids whose state is set by an
     * earlier result are not requested again.
     * [onProgress] is called after each entry; [onFound] when something new
     * was marked. Both are called on a coroutine thread.
     */
    suspend fun scanPending(
        onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
        onFound: suspend () -> Unit = {},
    ): ScanSummary {
        val all = DownloadManager.allDownloadInfoList.toList()
        val byGid = all.associateBy { it.gid }
        val pending = all.filter { it.updateState == DownloadInfo.UPDATE_STATE_UNKNOWN }
            .sortedBy { it.time }
        if (pending.isEmpty()) return ScanSummary(0, 0, false)

        val total = pending.size
        var done = 0
        var found = 0
        val quotaReached = AtomicBoolean(false)

        for (info in pending) {
            if (info.updateState == DownloadInfo.UPDATE_STATE_UNKNOWN) {
                val token = info.token
                if (token != null) {
                    val result = fetchScanInfo(info.gid, token)
                    val scan = result.getOrNull()
                    if (scan != null) {
                        val n = applyScan(info, scan, byGid)
                        if (n > 0) {
                            found += n
                            onFound()
                        }
                    } else {
                        val e = result.exceptionOrNull()
                        if (e != null) {
                            if (isQuotaExceeded(e)) quotaReached.set(true)
                            Log.w(TAG, "Failed to scan ${info.gid}", e)
                        }
                    }
                }
            }
            done++
            onProgress(done, total)
            if (quotaReached.get()) break
        }
        return ScanSummary(total, found, quotaReached.get())
    }

    /**
     * Called when a new download is added: the Parent field of its detail page
     * points to the older version it is an upgrade of. Walk that chain (at most
     * [MAX_PARENT_DEPTH] steps) and mark any downloaded ancestor as an old
     * version of [info].
     */
    fun onDownloadAdded(info: DownloadInfo) {
        if (info.token == null) return
        launchIO {
            runSuspendCatching { checkDownloaded(info) }.onFailure {
                Log.w(TAG, "Failed to check new download ${info.gid}", it)
            }
        }
    }

    private suspend fun checkDownloaded(newInfo: DownloadInfo) {
        val token = newInfo.token ?: return
        val scan = fetchScanInfo(newInfo.gid, token).getOrNull() ?: return
        val byGid = DownloadManager.allDownloadInfoList.associateBy { it.gid }

        applyScan(newInfo, scan, byGid)

        var parent = scan.parent
        var depth = 0
        while (parent != null && depth < MAX_PARENT_DEPTH) {
            byGid[parent.gid]?.let { markOld(it, newInfo.gid, newInfo.token, newInfo.title) }
            val next = fetchScanInfo(parent.gid, parent.token).getOrNull() ?: break
            parent = next.parent
            depth++
        }
        if (newInfo.updateState == DownloadInfo.UPDATE_STATE_UNKNOWN) markNone(newInfo)
    }

    /** Applies one detail page result to the download entries. Returns how many were changed. */
    private fun applyScan(info: DownloadInfo, scan: GalleryDetailParser.ScanInfo, byGid: Map<Long, DownloadInfo>): Int {
        var found = 0
        val newer = scan.newerVersions
        if (newer.isNotEmpty()) {
            // "Newer Version" list: the one with the latest posted date is the current latest version
            val latest = newer.maxByOrNull { it.posted.orEmpty() } ?: newer.last()
            for (g in newer) {
                if (g.gid == info.gid) continue
                val other = byGid[g.gid] ?: continue
                if (g.gid == latest.gid) {
                    if (markNone(other)) found++
                } else if (markOld(other, latest.gid, latest.token, latest.title)) {
                    found++
                }
            }
            if (markOld(info, latest.gid, latest.token, latest.title)) found++
        } else if (info.updateState == DownloadInfo.UPDATE_STATE_UNKNOWN && markNone(info)) {
            found++
        }

        scan.parent?.let { byGid[it.gid] }?.let { parent ->
            if (parent.gid != info.gid && parent.updateState != DownloadInfo.UPDATE_STATE_HAS_NEWER) {
                if (markOld(parent, info.gid, info.token, info.title)) found++
            }
        }
        return found
    }

    private suspend fun fetchScanInfo(gid: Long, token: String): Result<GalleryDetailParser.ScanInfo> {
        pace()
        return runSuspendCatching { EhEngine.getGalleryScanInfo(gid, token) }
    }

    private fun markOld(old: DownloadInfo, newerGid: Long, newerToken: String?, newerTitle: String?): Boolean {
        if (old.updateState == DownloadInfo.UPDATE_STATE_HAS_NEWER &&
            old.newerGid == newerGid &&
            old.newerToken == newerToken &&
            old.newerTitle == newerTitle
        ) {
            return false
        }
        old.updateState = DownloadInfo.UPDATE_STATE_HAS_NEWER
        old.newerGid = newerGid
        old.newerToken = newerToken
        old.newerTitle = newerTitle
        EhDB.putDownloadInfo(old)
        return true
    }

    private fun markNone(info: DownloadInfo): Boolean {
        if (info.updateState == DownloadInfo.UPDATE_STATE_NONE) return false
        info.updateState = DownloadInfo.UPDATE_STATE_NONE
        info.newerGid = null
        info.newerToken = null
        info.newerTitle = null
        EhDB.putDownloadInfo(info)
        return true
    }

    /** 509 error / quota exceeded, as thrown by [EhEngine]. */
    private fun isQuotaExceeded(e: Throwable): Boolean {
        if (e is QuotaExceededException) return true
        if (e is StatusCodeException && e.responseCode == 509) return true
        val message = e.message ?: return false
        return message.contains("509")
    }

    /**
     * Deletes the given old-version entries from the download list and, when
     * [deleteFiles] is true, also deletes their downloaded files.
     */
    fun clean(gids: List<Long>, deleteFiles: Boolean) {
        for (gid in gids) {
            DownloadManager.deleteDownload(gid)
            if (deleteFiles) {
                val dir = SpiderDen.getGalleryDownloadDir(gid)
                DownloadManager.removeDownloadDirname(gid)
                runCatching { dir?.delete() }.onFailure {
                    Log.e(TAG, "Failed to delete download dir of $gid", it)
                }
            }
        }
    }
}
