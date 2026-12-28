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
import com.hippo.ehviewer.EhApplication.Companion.galleryDetailCache
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.exception.QuotaExceededException
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.spider.SpiderQueen
import com.hippo.ehviewer.spider.readFromCache
import com.hippo.ehviewer.spider.readFromUniFile
import com.hippo.network.StatusCodeException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Finds downloaded galleries that have a newer version (as reported by the
 * site's "Newer Version" list) which is also downloaded, so the old entries
 * can be cleaned up.
 *
 * The scan is throttled: it reuses the configured download delay and stops
 * asking the site as soon as the quota is hit (509).
 */
object OldVersionCleaner {
    private const val TAG = "OldVersionCleaner"
    private const val MAX_CONCURRENT = 2

    /**
     * An old-version download that has a newer version downloaded as well.
     * [oldInfo] is the entry to clean, [newInfo] the one that stays.
     */
    class OldVersionItem(
        val oldInfo: DownloadInfo,
        val newInfo: DownloadInfo,
    )

    /**
     * Result of a scan. [items] is what could be determined before
     * [quotaReached] cut the scan short.
     */
    class ScanResult(
        val items: List<OldVersionItem>,
        val quotaReached: Boolean,
    )

    /**
     * Scans the download list and returns the old-version entries whose newer
     * version is also in the download list.
     */
    suspend fun findOldVersions(): ScanResult = coroutineScope {
        val all = DownloadManager.allDownloadInfoList.toList()
        if (all.size < 2) return@coroutineScope ScanResult(emptyList(), false)

        // When an offline pre-analysis has written the OLD_VERSION_CANDIDATE
        // table, only that subset needs to be checked against the site.
        val candidateGids = EhDB.oldVersionCandidateGids()
        val scanTargets = if (candidateGids != null) all.filter { it.gid in candidateGids } else all
        if (scanTargets.isEmpty()) return@coroutineScope ScanResult(emptyList(), false)

        val byGid = all.associateBy { it.gid }

        // Network throttle shared by all workers: global request pacing plus a
        // small concurrency limit. Download delay is in milliseconds.
        val delayMs = Settings.downloadDelay.coerceAtLeast(0).toLong()
        val pace = Mutex()
        var lastRequest = TimeSource.Monotonic.markNow()
        val quotaReached = AtomicBoolean(false)
        val semaphore = Semaphore(MAX_CONCURRENT)

        /** Calls the site, throttled; returns null on failure. Never throws
         *  except cancellation. */
        suspend fun requestNewerGids(info: DownloadInfo): List<Long>? {
            // Reuse the detail page already in memory when possible
            galleryDetailCache.get(info.gid)?.let { return it.newerVersions.map { it.gid } }
            if (quotaReached.get()) return null
            val token = info.token ?: return emptyList()
            return semaphore.withPermit {
                pace.withLock {
                    val wait = delayMs - lastRequest.elapsedNow().inWholeMilliseconds
                    if (wait > 0) delay(wait)
                    lastRequest = TimeSource.Monotonic.markNow()
                }
                if (quotaReached.get()) return@withPermit null
                try {
                    EhEngine.getGalleryNewerVersions(info.gid, token).map { it.gid }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (isQuotaExceeded(e)) quotaReached.set(true)
                    Log.w(TAG, "Failed to get newer versions of ${info.gid}", e)
                    null
                }
            }
        }

        // gid -> gids of its newer versions, only those also downloaded
        val newerByGid = scanTargets.map { info ->
            async {
                val newerGids = requestNewerGids(info)
                    ?.filter { it != info.gid && byGid.containsKey(it) }
                    ?: emptyList()
                info.gid to newerGids
            }
        }.awaitAll().toMap()

        // gid -> gid of the newer gallery it was upgraded to, from spider info
        val upgradeByOldGid = mutableMapOf<Long, Long>()
        for (info in all) {
            val upgradeFrom = readSpiderInfoUpgradeFrom(info.gid) ?: continue
            if (upgradeFrom != info.gid && byGid.containsKey(upgradeFrom)) {
                upgradeByOldGid[upgradeFrom] = info.gid
            }
        }

        // A gallery is old if it lists a newer version that is also downloaded,
        // or if another downloaded gallery was upgraded from it.
        val oldGids = mutableSetOf<Long>()
        for ((gid, newerGids) in newerByGid) {
            if (newerGids.isNotEmpty()) oldGids.add(gid)
        }
        oldGids.addAll(upgradeByOldGid.keys)

        val items = oldGids.mapNotNull { oldGid ->
            val oldInfo = byGid[oldGid] ?: return@mapNotNull null
            val newGid = newerByGid[oldGid]?.firstOrNull()
                ?: upgradeByOldGid[oldGid]
                ?: return@mapNotNull null
            val newInfo = byGid[newGid] ?: return@mapNotNull null
            OldVersionItem(oldInfo, newInfo)
        }
        ScanResult(items, quotaReached.get())
    }

    /** 509 error / quota exceeded, as thrown by [EhEngine]. */
    private fun isQuotaExceeded(e: Throwable): Boolean {
        if (e is QuotaExceededException) return true
        if (e is StatusCodeException && e.responseCode == 509) return true
        val message = e.message ?: return false
        return message.contains("509")
    }

    private fun readSpiderInfoUpgradeFrom(gid: Long): Long? {
        val dir = SpiderDen.getGalleryDownloadDir(gid)
        val file = dir?.findFile(SpiderQueen.SPIDER_INFO_FILENAME)
        val spiderInfo = file?.let { readFromUniFile(it) } ?: readFromCache(gid)
        return spiderInfo?.upgradeFrom
    }

    /**
     * Deletes the old-version entries from the download list and, when
     * [deleteFiles] is true, also deletes their downloaded files.
     */
    fun clean(items: List<OldVersionItem>, deleteFiles: Boolean) {
        for (item in items) {
            val gid = item.oldInfo.gid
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
