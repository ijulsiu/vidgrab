package app.vidgrab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMuxer
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Foreground service: downloads one video at a time, saves it to shared storage, records history. */
class DownloadService : Service() {

    private val executor = Executors.newSingleThreadExecutor()
    private val cancelled: MutableSet<Long> = Collections.synchronizedSet(HashSet())
    /** Jobs asked to pause: they stop like a cancel but keep what they downloaded. */
    private val paused: MutableSet<Long> = Collections.synchronizedSet(HashSet())
    private val queued = AtomicInteger(0)
    @Volatile private var currentId = 0L
    private lateinit var nm: NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        DownloadStore.init(this)
        nm = getSystemService(NotificationManager::class.java)
        // Half-downloaded files of entries no longer in the list.
        Thread { runCatching {
            val keep = DownloadStore.all().map { it.id }.toSet()
            partsDir(this).listFiles()?.forEach { f ->
                val id = f.name.removePrefix("job_").substringBefore('_').toLongOrNull()
                if (id != null && id !in keep) f.delete()
                if (f.name.startsWith("rebuild_")) f.delete() // left by a stop mid-way; nothing is writing yet

            }
        } }.start()
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getLongExtra(EXTRA_ID, 0L) ?: 0L
        if (intent?.action == ACTION_PAUSE) {
            val target = if (id != 0L) id else currentId
            val e = DownloadStore.get(target)
            if (e != null && e.status == DownloadStore.QUEUED) {
                DownloadStore.update(target, DownloadStore.PAUSED, "Paused. Tap to resume.")
            } else if (e != null && e.active) {
                paused += target
            }
            if (queued.get() == 0) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CANCEL) {
            val target = if (id != 0L) id else currentId
            cancelled += target
            DownloadStore.get(target)?.takeIf { it.status == DownloadStore.QUEUED }?.let {
                DownloadStore.update(target, DownloadStore.CANCELLED, "Cancelled")
            }
            if (queued.get() == 0) stopSelf()
            return START_NOT_STICKY
        }
        val fg = progressNotification("Starting download…", 0, 0, true)
        if (Build.VERSION.SDK_INT >= 29) startForeground(FG_ID, fg, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(FG_ID, fg)
        if (id == 0L || DownloadStore.get(id) == null) {
            if (queued.get() == 0) stopSelf()
            return START_NOT_STICKY
        }
        cancelled -= id
        paused -= id
        DownloadStore.requeue(id)
        queued.incrementAndGet()
        // Each start adds one turn; a turn runs whichever download is first in line, so the queue can be reordered.
        executor.execute {
            val next = DownloadStore.nextQueued()
            if (next == null) finishOne() else runJob(next.id)
        }
        return START_NOT_STICKY
    }

    /* ----------------------------------------------------------------------- */

    private fun runJob(id: Long) {
        val entry = DownloadStore.get(id)
        if (entry == null || id in cancelled) {
            finishOne(); return
        }
        currentId = id
        val spec = entry.spec
        if (spec.convert != null) {
            try { convert(id, spec) } finally { finishOne() }
            return
        }
        val isCancelled = { id in cancelled || id in paused }
        val name = sanitize(spec.title)
        val tmpDir = File(getExternalFilesDir(null) ?: filesDir, "tmp").apply { mkdirs() }
        val temps = mutableListOf<File>()
        fun tmp(prefix: String) = File(tmpDir, "${prefix}_${System.nanoTime()}").also { temps += it }
        var lastUpdate = 0L
        val speed = SpeedMeter()
        fun progress(text: String, done: Long, total: Long, bytes: Long) {
            val now = SystemClock.elapsedRealtime()
            speed.add(now, bytes)
            if (now - lastUpdate < 500 && done != total) return
            lastUpdate = now
            val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else -1
            val line = listOfNotNull(text, if (pct >= 0) "$pct%" else null, speed.text()).joinToString(" · ")
            nm.notify(FG_ID, progressNotification("$name\n$line", pct.coerceAtLeast(0), 100, pct < 0))
            DownloadStore.update(id, detail = line, percent = pct)
        }
        val hlsProgress = { label: String -> HlsDownloader.Progress { d, t, b -> progress("$label${mb(b)} (part $d/$t)", d.toLong(), t.toLong(), b) } }

        DebugLog.log("Job start: ${DebugLog.clean(spec.url)} audioOnly=${spec.audioOnly} dash=${spec.isDash} subs=${spec.subs.size}")
        try {
            waitForWifi(id, isCancelled)
            DownloadStore.update(id, DownloadStore.RUNNING, "Connecting…", -1)
            val http = Http(spec.headers)

            // Subtitles first (small); they're saved next to the video in Download/VidGrab.
            val subtitleFiles = if (spec.audioOnly) emptyList() else downloadSubtitles(http, spec, name)

            var video: File? = null
            var vType = Container.MP4
            var audio: File? = null
            var aType = Container.M4A
            var saved: PendingFile? = null

            if (spec.isDash || MediaUtil.isDash(spec.url)) {
                val (xml, finalUrl) = http.text(spec.url)
                val m = DashParser.parse(xml, finalUrl)
                if (m.live) throw IOException("Live streams can't be downloaded")
                if (m.protectedOnly) throw IOException("This video is DRM-protected, which isn't supported")
                val v = m.videos.firstOrNull { it.id == spec.dashVideo } ?: m.videos.firstOrNull()
                val a = m.audios.firstOrNull { it.id == spec.dashAudio } ?: m.audioFor(v)
                DebugLog.log("DASH: video=${v?.id} ${v?.height}p audio=${a?.id}")
                val dash = DashDownloader(http)
                if (v != null && !spec.audioOnly) {
                    video = tmp("v")
                    video.outputStream().buffered().use { dash.download(v, it, hlsProgress("video "), isCancelled) }
                    vType = if (v.ext == "webm") Container.WEBM else Container.MP4
                }
                if (a != null) {
                    audio = tmp("a")
                    audio.outputStream().buffered().use { dash.download(a, it, hlsProgress("sound "), isCancelled) }
                    aType = if (a.ext == "webm") Container.WEBM else Container.M4A
                }
                if (video == null && audio == null) throw IOException("The manifest lists no usable streams")
            } else {
                val resp = http.open(spec.url)
                val input = BufferedInputStream(resp.stream, 64 * 1024)
                val head = peek(input, 1024)
                val headText = String(head, Charsets.UTF_8)
                when {
                    HlsParser.isPlaylist(headText) || resp.contentType?.contains("mpegurl", true) == true -> {
                        resp.close()
                        DebugLog.log("HLS stream")
                        val hls = HlsDownloader(http)
                        if (!(spec.audioOnly && spec.audioUrl != null)) {
                            video = tmp("v")
                            vType = video.outputStream().buffered().use { hls.download(spec.url, it, hlsProgress(""), isCancelled) }
                        }
                        spec.audioUrl?.let { au ->
                            audio = tmp("a")
                            aType = audio!!.outputStream().buffered().use { hls.download(au, it, hlsProgress("sound "), isCancelled) }
                        }
                    }
                    DashParser.isManifest(headText) -> {
                        resp.close()
                        throw IOException("This is a DASH stream: open the page again and tap Download")
                    }
                    spec.audioUrl == null && !spec.audioOnly -> {
                        // Plain video file: straight into shared storage, resuming if the connection drops.
                        // Into a file of its own first, so a pause or a lost connection can continue later.
                        val ext = guessExt(spec.url, resp.contentType)
                        DebugLog.log("Direct file .$ext ${resp.length} bytes")
                        val part = partFile(id, "v")
                        Fetch.toFile(http, spec.url, part, resp, input, { b, t -> progress(mb(b), b, t, b) }, isCancelled)
                        DownloadStore.update(id, detail = "Saving…", percent = -1)
                        saved = copyToShared(name, part, ext, mimeFor(ext))
                    }
                    else -> {
                        // Separate sound file (Instagram/Facebook), or sound-only from a normal file.
                        video = partFile(id, "v")
                        Fetch.toFile(http, spec.url, video, resp, input, { b, t -> progress("video ${mb(b)}", b, t, b) }, isCancelled)
                        spec.audioUrl?.let { au ->
                            audio = partFile(id, "a")
                            Fetch.toFile(http, au, audio!!, null, null, { b, t -> progress("sound ${mb(b)}", b, t, b) }, isCancelled)
                        }
                        if (spec.audioOnly && audio != null) { video = null } // the sound file alone is enough
                    }
                }
            }

            if (saved == null) {
                DownloadStore.update(id, detail = if (spec.audioOnly) "Extracting the sound…" else "Converting…", percent = -1)
                nm.notify(FG_ID, progressNotification("$name\n${if (spec.audioOnly) "Extracting the sound…" else "Converting…"}", 0, 0, true))
                saved = if (spec.audioOnly) finishAudio(name, video, audio, aType)
                else finish(name, video!!, vType, audio, aType)
            }
            val uri = saved.commit()
            DebugLog.log("Saved ${saved.displayName}")
            if (Prefs.saveCaption && !spec.caption.isNullOrBlank()) saveCaption(saved.displayName.substringBeforeLast('.'), spec)
            DownloadStore.update(id, DownloadStore.DONE, "Saved" + if (subtitleFiles.isNotEmpty()) " with ${subtitleFiles.size} subtitle file(s)" else "",
                100, savedUri = uri?.toString() ?: "", savedName = saved.displayName, subs = subtitleFiles)
            notifyDone("Saved ${saved.displayName}", "Download/VidGrab", uri, id)
            discardParts(this, id)
        } catch (e: CancelledException) {
            if (paused.remove(id)) {
                val pct = DownloadStore.get(id)?.percent ?: -1
                val kept = partsDir(this).listFiles()?.any { it.name.startsWith("job_${id}_") } == true
                DownloadStore.update(id, DownloadStore.PAUSED,
                    (if (pct >= 0) "Paused at $pct%" else "Paused") + if (kept) ". Tap to resume." else ". Tap to start again.", pct)
                nm.cancel(id.toInt())
            } else {
                DownloadStore.update(id, DownloadStore.CANCELLED, "Cancelled", -1)
                notifyDone("Download cancelled", name, null, id)
                discardParts(this, id)
            }
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            DebugLog.log("Job failed: ${e.javaClass.simpleName}: $msg")
            DownloadStore.update(id, DownloadStore.FAILED, msg, -1)
            notifyDone("Download failed", "$name: $msg", null, id)
        } finally {
            temps.forEach { it.delete() }
            finishOne()
        }
    }

    /** Re-encodes a saved file (see [ConvertOptions]) into a new file beside it. */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    private fun convert(id: Long, spec: JobSpec) {
        val opt = ConvertOptions.decode(spec.convert)
        val name = sanitize(spec.title)
        val tmpDir = File(getExternalFilesDir(null) ?: filesDir, "tmp").apply { mkdirs() }
        val out = File(tmpDir, "convert_${System.nanoTime()}.${opt?.ext ?: "mp4"}")
        val thread = android.os.HandlerThread("convert").apply { start() }
        val handler = android.os.Handler(thread.looper)
        DebugLog.log("Convert start: ${spec.convert}")
        try {
            if (opt == null) throw IOException("Unknown conversion")
            DownloadStore.update(id, DownloadStore.RUNNING, "Preparing…", -1)
            nm.notify(FG_ID, progressNotification("$name\nPreparing…", 0, 0, true, "Converting video"))
            val src = Uri.parse(spec.url)
            val size = Converter.videoSize(this, src)
            if (size == null && opt.format != ConvertOptions.Format.SOUND) {
                runCatching { contentResolver.openInputStream(src)?.close() ?: throw IOException() }
                    .onFailure { throw IOException("The original file is gone. It may have been deleted.") }
            }
            val outHeight = size?.let { ConvertOptions.outputHeight(it.first, it.second, opt.shortSide) }
            val latch = java.util.concurrent.CountDownLatch(1)
            val failure = java.util.concurrent.atomic.AtomicReference<String?>(null)
            var transformer: androidx.media3.transformer.Transformer? = null
            val holder = androidx.media3.transformer.ProgressHolder()
            val tick = object : Runnable {
                override fun run() {
                    val t = transformer ?: return
                    if (t.getProgress(holder) == androidx.media3.transformer.Transformer.PROGRESS_STATE_AVAILABLE) {
                        val pct = holder.progress.coerceIn(0, 100)
                        DownloadStore.update(id, detail = "Converting · $pct%", percent = pct)
                        nm.notify(FG_ID, progressNotification("$name\nConverting · $pct%", pct, 100, false, "Converting video"))
                    }
                    handler.postDelayed(this, 700)
                }
            }
            handler.post {
                try {
                    transformer = Converter.start(this, thread.looper, src, opt, outHeight, out.absolutePath, object : Converter.Done {
                        override fun ok() = latch.countDown()
                        override fun failed(message: String) { failure.set(message); latch.countDown() }
                    })
                    handler.postDelayed(tick, 700)
                } catch (e: Exception) {
                    failure.set(e.message ?: "Couldn't start the conversion")
                    latch.countDown()
                }
            }
            while (!latch.await(300, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (id in cancelled) {
                    handler.post { runCatching { transformer?.cancel() } }
                    throw CancelledException()
                }
            }
            handler.removeCallbacks(tick)
            failure.get()?.let { throw IOException(it) }
            DownloadStore.update(id, detail = "Saving…", percent = 100)
            val saved = copyToShared(name, out, opt.ext, opt.mime)
            val uri = saved.commit()
            DebugLog.log("Converted: ${saved.displayName} (${out.length()} bytes)")
            // The original's subtitles still fit the new file (same timing).
            val subs = if (opt.format == ConvertOptions.Format.SOUND) null else DownloadStore.get(spec.sourceId)?.subs
            DownloadStore.update(id, DownloadStore.DONE, "Converted", 100, savedUri = uri?.toString() ?: "", savedName = saved.displayName, subs = subs)
            notifyDone("Converted ${saved.displayName}", "Download/VidGrab", uri, id)
        } catch (e: CancelledException) {
            DownloadStore.update(id, DownloadStore.CANCELLED, "Cancelled", -1)
            notifyDone("Conversion cancelled", name, null, id)
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            DebugLog.log("Convert failed: $msg")
            DownloadStore.update(id, DownloadStore.FAILED, msg, -1)
            notifyDone("Conversion failed", "$name: $msg", null, id)
        } finally {
            handler.removeCallbacksAndMessages(null)
            thread.quitSafely()
            out.delete()
        }
    }

    /** Where half-downloaded files wait: kept on pause and failure, so the download can continue. */
    private fun partFile(id: Long, kind: String) = File(partsDir(this), "job_${id}_$kind.part")

    private fun finishOne() {
        currentId = 0L
        if (queued.decrementAndGet() <= 0) {
            queued.set(0)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun waitForWifi(id: Long, isCancelled: () -> Boolean) {
        if (!Prefs.wifiOnly) return
        val cm = getSystemService(ConnectivityManager::class.java)
        var told = false
        while (cm.isActiveNetworkMetered || cm.activeNetwork == null) {
            if (isCancelled()) throw CancelledException()
            if (!told) {
                DownloadStore.update(id, DownloadStore.WAITING, "Waiting for Wi-Fi (see Settings)", -1)
                nm.notify(FG_ID, progressNotification("Waiting for Wi-Fi…", 0, 0, true))
                told = true
            }
            Thread.sleep(5000)
        }
    }

    /** The post's text, with where it came from, as a .txt beside the video. */
    private fun saveCaption(base: String, spec: JobSpec) {
        runCatching {
            val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
            val text = "${spec.caption}\n\n--\n${spec.title}\nSource: ${spec.pageUrl}\nSaved: $date\n"
            val f = PendingFile.create(this, base, "txt", "text/plain")
            f.openStream().use { it.write(text.toByteArray()) }
            f.commit()
            DebugLog.log("Caption saved: ${f.displayName} (${spec.caption!!.length} chars)")
        }.onFailure { DebugLog.log("Caption not saved: ${it.message}") }
    }

    /** Fetches each subtitle track, converts it to .srt and saves it beside the video. */
    private fun downloadSubtitles(http: Http, spec: JobSpec, name: String): List<Pair<String, String>> {
        val saved = ArrayList<Pair<String, String>>()
        val usedLangs = HashSet<String>()
        for (sub in spec.subs.take(6)) {
            runCatching {
                val parts = if (sub.hls) {
                    val (text, finalUrl) = http.text(sub.url)
                    val pl = HlsParser.parse(text, finalUrl) as? Playlist.Media ?: return@runCatching
                    pl.segments.map { http.bytes(it.uri).toString(Charsets.UTF_8) }
                } else {
                    listOf(http.bytes(sub.url).toString(Charsets.UTF_8))
                }
                val cues = Subtitles.merge(parts)
                if (cues.isEmpty()) return@runCatching
                var lang = sanitize(sub.lang ?: "sub").take(12)
                if (!usedLangs.add(lang)) lang += usedLangs.size
                val f = PendingFile.create(this, "$name.$lang", "srt", "application/x-subrip")
                f.openStream().use { it.write(Subtitles.toSrt(cues).toByteArray()) }
                val u = f.commit() ?: f.file?.let { Uri.fromFile(it) }
                if (u != null) saved += (sub.lang ?: lang) to u.toString()
                DebugLog.log("Subtitles saved: ${f.displayName} (${cues.size} lines)")
            }.onFailure { DebugLog.log("Subtitles failed (${sub.lang}): ${it.message}") }
        }
        return saved
    }

    /** Turns the downloaded pieces into the friendliest file possible: MP4 (or WebM) with sound. */
    private fun finish(name: String, video: File, vType: Container, audio: File?, aType: Container): PendingFile {
        val needsMux = audio != null || vType == Container.TS || (vType == Container.MP4 && isFragmented(video))
        if (needsMux) {
            rebuild(name, "mp4", "video/mp4") { Mp4Rewriter.fromFiles(video, audio, it) }?.let { return it }
            // WebM, or a stream Media3 can't read: Android's own muxer.
            var out: PendingFile? = null
            val inputs = listOfNotNull(video.absolutePath, audio?.absolutePath)
            val fmt = Remuxer.mux(inputs, { f ->
                val webm = f == MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
                PendingFile.create(this, name, if (webm) "webm" else "mp4", if (webm) "video/webm" else "video/mp4")
                    .also { out = it }.newMuxer(f)
            })
            if (fmt != null) return out!!
            out?.abort()
        }
        // Couldn't convert: keep the original stream(s) as they are.
        if (audio != null) copyToShared("$name (sound)", audio, aType.ext, aType.mime).commit()
        return copyToShared(name, video, vType.ext, vType.mime)
    }

    private fun isFragmented(f: File): Boolean =
        runCatching { java.io.RandomAccessFile(f, "r").use { raf -> FastStart.boxes(raf).any { it.type == "moof" } } }.getOrDefault(false)

    /**
     * Builds the file with Media3's MP4 writer ([Mp4Rewriter]) in a private temporary file, then
     * copies it to Download/VidGrab with its index first ([FastStart]). Null if that failed.
     */
    private fun rebuild(name: String, ext: String, mime: String, make: (File) -> Mp4Rewriter.Result): PendingFile? {
        val tmp = File(partsDir(this), "rebuild_${System.nanoTime()}.$ext")
        try {
            val r = make(tmp)
            val f = PendingFile.create(this, name, ext, mime)
            try {
                f.openStream().use { FastStart.copy(tmp, it) }
            } catch (e: Exception) {
                f.abort(); throw e
            }
            DebugLog.log("Saved as standard MP4: ${r.describe()}")
            return f
        } catch (e: Exception) {
            DebugLog.log("Standard MP4 not possible (${e.javaClass.simpleName}: ${e.message}), using Android's muxer")
        } catch (e: OutOfMemoryError) {
            DebugLog.log("Standard MP4 not possible (out of memory), using Android's muxer")
        } finally {
            tmp.delete()
        }
        return null
    }

    private fun finishAudio(name: String, video: File?, audio: File?, aType: Container): PendingFile {
        val src = audio ?: video ?: throw IOException("Nothing was downloaded")
        rebuild(name, "m4a", "audio/mp4") { Mp4Rewriter.fromFiles(src, null, it, keepVideo = false) }?.let { return it }
        var out: PendingFile? = null
        val fmt = Remuxer.mux(listOf(src.absolutePath), { f ->
            val webm = f == MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            PendingFile.create(this, name, if (webm) "weba" else "m4a", if (webm) "audio/webm" else "audio/mp4")
                .also { out = it }.newMuxer(f)
        }, keepVideo = false)
        if (fmt != null) return out!!
        out?.abort()
        if (audio != null) return copyToShared(name, audio, aType.ext, aType.mime)
        throw IOException("Couldn't extract the sound from this video")
    }

    private fun copyToShared(name: String, src: File, ext: String, mime: String): PendingFile {
        val f = PendingFile.create(this, name, ext, mime)
        try {
            f.openStream().use { o -> src.inputStream().use { it.copyTo(o, 256 * 1024) } }
        } catch (e: IOException) {
            f.abort(); throw e
        }
        return f
    }

    /* ----------------------------- notifications --------------------------- */

    private fun notifyDone(title: String, text: String, saved: Uri?, id: Long) {
        // Players are handed the video library's address for the file when it has one (see FileCheck.videoUri).
        val uri = saved?.let { runCatching { FileCheck.videoUri(this, it) }.getOrNull() ?: it }
        val b = builder().setContentTitle(title).setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done).setAutoCancel(true)
        val tap = if (uri != null) Intent(Intent.ACTION_VIEW).setDataAndType(uri, contentResolver.getType(uri) ?: "video/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        else Intent(this, MainActivity::class.java)
        b.setContentIntent(PendingIntent.getActivity(this, id.toInt(), tap, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        nm.notify(nextId.incrementAndGet(), b.build())
    }

    private fun builder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)

    private fun progressNotification(text: String, progress: Int, max: Int, indeterminate: Boolean, title: String = "Downloading video"): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val more = if (queued.get() > 1) " (+${queued.get() - 1} waiting)" else ""
        return builder()
            .setContentTitle("$title$more")
            .setContentText(text.substringAfter('\n'))
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setColor(getColor(R.color.line_red))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(max, progress, indeterminate)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
            .build()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val FG_ID = 1
        private val nextId = AtomicInteger(100)

        const val ACTION_CANCEL = "app.vidgrab.CANCEL"
        const val ACTION_PAUSE = "app.vidgrab.PAUSE"

        fun partsDir(ctx: Context) = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "parts").apply { mkdirs() }

        /** Deletes [id]'s half-downloaded files (when it's done, cancelled or removed from the list). */
        fun discardParts(ctx: Context, id: Long) {
            partsDir(ctx).listFiles()?.filter { it.name.startsWith("job_${id}_") }?.forEach { it.delete() }
        }

        fun pause(ctx: Context, id: Long) {
            ctx.startService(Intent(ctx, DownloadService::class.java).setAction(ACTION_PAUSE).putExtra(EXTRA_ID, id))
        }
        const val EXTRA_ID = "id"

        /** Records the job in the history and starts it. */
        fun enqueue(ctx: Context, spec: JobSpec): Long {
            DownloadStore.init(ctx)
            val e = DownloadStore.add(spec)
            start(ctx, e.id)
            return e.id
        }

        fun start(ctx: Context, id: Long) {
            val i = Intent(ctx, DownloadService::class.java).putExtra(EXTRA_ID, id)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun cancel(ctx: Context, id: Long) {
            ctx.startService(Intent(ctx, DownloadService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_ID, id))
        }

        fun sanitize(s: String): String {
            val clean = s.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), " ").replace(Regex("\\s+"), " ").trim().trim('.')
            return clean.take(80).ifEmpty { "video" }
        }

        fun guessExt(url: String, contentType: String?): String {
            val path = Uri.parse(url).lastPathSegment?.lowercase().orEmpty()
            listOf("mp4", "webm", "mkv", "mov", "m4v", "jpg", "jpeg", "png", "webp", "gif", "heic").firstOrNull { path.endsWith(".$it") }
                ?.let { return if (it == "jpeg") "jpg" else it }
            val ct = contentType?.lowercase().orEmpty()
            return when {
                "image/jpeg" in ct -> "jpg"
                "image/png" in ct -> "png"
                "image/webp" in ct -> "webp"
                "image/gif" in ct -> "gif"
                "image/heic" in ct -> "heic"
                "image/" in ct -> "jpg"
                "webm" in ct -> "webm"
                "matroska" in ct -> "mkv"
                "quicktime" in ct -> "mov"
                else -> "mp4"
            }
        }

        fun mimeFor(ext: String) = when (ext) {
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "jpg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            else -> "video/mp4"
        }

        private fun mb(bytes: Long) = String.format(java.util.Locale.US, "%.1f MB", bytes / 1_048_576.0)
    }
}
