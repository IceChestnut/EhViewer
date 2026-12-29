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
import com.hippo.ehviewer.client.exception.QuotaExceededException
import com.hippo.ehviewer.client.parser.GalleryDetailParser
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.network.StatusCodeException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
 * Scans the download list for galleries that have a newer version, records the
 * result on the download entries (DownloadInfo.updateState / newerGid) and
 * cleans the old versions the user selected.
 *
 * The scan is throttled: it reuses the configured download delay and stops
 * asking the site as soon as the quota is hit (509).
 */
object OldVersionCleaner {
    private const val TAG = "OldVersionCleaner"
    private const val MAX_CONCURRENT = 2
    private const val MAX_TITLE_CANDIDATES = 16

    /** A newest downloaded gallery and the older versions found for it. */
    class OldVersionGroup(
        val newest: DownloadInfo,
        val oldVersions: List<DownloadInfo>,
    )

    class ScanSummary(
        val total: Int,
        val found: Int,
        val quotaReached: Boolean,
    )

    /** Builds the groups (newest + its old versions) from the persisted state. */
    fun loadGroups(): List<OldVersionGroup> {
        val all = DownloadManager.allDownloadInfoList.toList()
        val byGid = all.associateBy { it.gid }
        return all
            .filter { it.updateState == DownloadInfo.UPDATE_STATE_HAS_NEWER }
            .groupBy { it.newerGid }
            .mapNotNull { (newerGid, olds) ->
                val newest = newerGid?.let(byGid::get) ?: return@mapNotNull null
                OldVersionGroup(newest, olds)
            }
            .sortedBy { it.newest.time }
    }

    /**
     * Scans all download entries that have not been analyzed yet
     * (updateState == UPDATE_STATE_UNKNOWN) and records what it finds.
     * [onProgress] is called after each entry; [onFound] when something new
     * was marked as an old version. Both are called on a coroutine thread.
     */
    suspend fun scanPending(
        onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
        onFound: suspend () -> Unit = {},
    ): ScanSummary = coroutineScope {
        val all = DownloadManager.allDownloadInfoList.toList()
        val byGid = all.associateBy { it.gid }
        val pending = all.filter { it.updateState == DownloadInfo.UPDATE_STATE_UNKNOWN }
        if (pending.isEmpty()) return@coroutineScope ScanSummary(0, 0, false)

        val total = pending.size
        val done = AtomicInteger(0)
        val found = AtomicInteger(0)
        val quotaReached = AtomicBoolean(false)

        // Network throttle shared by all workers: global request pacing plus a
        // small concurrency limit. Download delay is in milliseconds.
        val delayMs = Settings.downloadDelay.coerceAtLeast(0).toLong()
        val pace = Mutex()
        var lastRequest = TimeSource.Monotonic.markNow()
        val semaphore = Semaphore(MAX_CONCURRENT)

        suspend fun requestScanInfo(info: DownloadInfo): GalleryDetailParser.ScanInfo? {
            if (quotaReached.get()) return null
            val token = info.token ?: return null
            return semaphore.withPermit {
                pace.withLock {
                    val wait = delayMs - lastRequest.elapsedNow().inWholeMilliseconds
                    if (wait > 0) delay(wait)
                    lastRequest = TimeSource.Monotonic.markNow()
                }
                if (quotaReached.get()) return@withPermit null
                try {
                    EhEngine.getGalleryScanInfo(info.gid, token)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (isQuotaExceeded(e)) quotaReached.set(true)
                    Log.w(TAG, "Failed to scan ${info.gid}", e)
                    null
                }
            }
        }

        fun markOld(old: DownloadInfo, newerGid: Long): Boolean {
            if (old.updateState == DownloadInfo.UPDATE_STATE_HAS_NEWER && old.newerGid == newerGid) return false
            old.updateState = DownloadInfo.UPDATE_STATE_HAS_NEWER
            old.newerGid = newerGid
            EhDB.putDownloadInfo(old)
            found.incrementAndGet()
            return true
        }

        // normalized title -> downloads, for the reverse lookup fallback
        val byNormalizedTitle = HashMap<String, MutableList<DownloadInfo>>()
        for (item in all) {
            for (key in normalizedTitles(item)) {
                byNormalizedTitle.getOrPut(key) { mutableListOf() }.add(item)
            }
        }

        val jobs = pending.map { info ->
            async {
                val scan = requestScanInfo(info)
                var changed = false
                if (scan != null) {
                    val newerGids = scan.newerVersions.map { it.gid }
                        .filter { it != info.gid && byGid.containsKey(it) }
                    if (newerGids.isNotEmpty()) {
                        changed = markOld(info, newerGids.first()) || changed
                    } else if (info.updateState == DownloadInfo.UPDATE_STATE_UNKNOWN) {
                        info.updateState = DownloadInfo.UPDATE_STATE_NONE
                        EhDB.putDownloadInfo(info)
                    }
                    // The Parent field of a newly downloaded gallery points to
                    // the older version it is an upgrade of.
                    scan.parentGid?.let { byGid[it] }?.let { parent ->
                        if (parent.gid != info.gid &&
                            parent.updateState != DownloadInfo.UPDATE_STATE_HAS_NEWER
                        ) {
                            changed = markOld(parent, info.gid) || changed
                        }
                    }
                    // Fallback: an already-analyzed gallery with the same
                    // normalized title might actually point to this one.
                    if (newerGids.isEmpty()) {
                        val candidates = normalizedTitles(info)
                            .flatMap { byNormalizedTitle[it].orEmpty() }
                            .filter { it.gid != info.gid && it.updateState == DownloadInfo.UPDATE_STATE_NONE }
                            .distinctBy { it.gid }
                            .take(MAX_TITLE_CANDIDATES)
                        for (candidate in candidates) {
                            val candidateScan = requestScanInfo(candidate) ?: continue
                            if (candidateScan.newerVersions.any { it.gid == info.gid }) {
                                changed = markOld(candidate, info.gid) || changed
                            }
                        }
                    }
                }
                if (changed) onFound()
                onProgress(done.incrementAndGet(), total)
            }
        }
        jobs.awaitAll()
        ScanSummary(total, found.get(), quotaReached.get())
    }

    private val PATTERN_TAG = Regex("""\[[^\]]*]|\([^()]*\)|【[^】]*】|（[^）]*）""")
    private val PATTERN_SPACE = Regex("""\s+""")

    private fun normalizeTitle(title: String?): String = title
        ?.let { PATTERN_TAG.replace(it, " ") }
        ?.let { PATTERN_SPACE.replace(it, " ") }
        ?.trim()
        ?.lowercase()
        .orEmpty()

    private fun normalizedTitles(info: DownloadInfo): List<String> = buildList {
        normalizeTitle(info.title).takeIf { it.isNotEmpty() }?.let(::add)
        normalizeTitle(info.titleJpn).takeIf { it.isNotEmpty() }?.let(::add)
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
