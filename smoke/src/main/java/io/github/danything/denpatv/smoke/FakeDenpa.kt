package io.github.danything.denpatv.smoke

import android.content.res.AssetManager
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * エミュレータの中 (テストのプロセス) で動かす偽の denpa (`SmokeTest`)。**HTTP/1.1 を ServerSocket で数十行だけ話す** — Android に JDK の
 * `com.sun.net.httpserver` は無く、MockWebServer (OkHttp) を足すほどのことはしない (docs/libraries.md)。
 *
 * 答えるのは denpa の docs/api.md のうちアプリが呼ぶエンドポイントだけ。映像はテストの APK の assets (`scripts/smoke-media.sh` で作る)。
 * 1つの要求ごとに繋ぎを閉じる (`Connection: close`)。映像は Range に答える。`api/events` (SSE) は閉じるまで開けておく。
 * 届いた要求は `requests` に `GET /api/…` の形式で、クエリも付けたものを `targets` に溜める。
 * ライブ・追っかけ・録画を流すときは、denpa と同じく選んだ形式を応答ヘッダ `X-Denpa-Codec` で返す (映像はどれも H.264)。
 * 録画の観方は `playable` に `h264` があれば、選んだ観方 (`auto`) を付ける
 */
class FakeDenpa(
    private val assets: AssetManager,
    /** スクリーンショットを撮るときの作り物の録画・局・番組を返す (`Showcase`。`Screenshots`) */
    private val showcase: Boolean = false,
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool()
    val requests = ConcurrentLinkedQueue<String>()

    /** 届いた要求のパスとクエリ (`/api/services/1/live?codec=auto&playable=h264`) */
    val targets = ConcurrentLinkedQueue<String>()

    /**
     * この数だけ、次のライブの要求に 503 を返す (denpa が入れ替わっている最中のつもり。アプリが待ってリクエストし直すかを見る)。
     * ライブの映像 (live.mp4) は 10 秒で終わる — denpa がストリームを閉じた (番組の境目での再エンコード・再起動) のと同じに見える
     */
    val failLive = AtomicInteger(0)

    /** この数だけ、次のライブの要求で映像を半分だけ送って黙る (チューナーのドライバが止まったつもり。アプリが見張りで気付くかを見る) */
    val stallLive = AtomicInteger(0)

    /**
     * この数だけ、次のライブの要求に 200 を返して何も送らずに閉じる (denpa が選局・エンコードに失敗したときと同じ。
     * Media3 は「形式が分からない」と言うので、アプリがそれを見分けて言い換えるかを見る)
     */
    val emptyLive = AtomicInteger(0)

    /**
     * true の間、追っかけの要求に 503 `{"message":"サーバが混んでいます"}` を返す (denpa の変換の枠が埋まっているつもり。
     * アプリが何度かだけリクエストし直して「サーバが混んでいます」と言うかを見る)
     */
    val busyChase = AtomicBoolean(false)

    /**
     * true なら、追っかけの録画 [CHASE_ID] のエンコードが終わっている: 録画の一覧で録り終えてエンコード済みのファイル (録画の映像) を持ち、
     * 録画の状態 (`api/recordings/<id>`) も録り終えた `available`。`encodeChase` で入れる
     */
    private val chaseEncoded = AtomicBoolean(false)

    /** スクリーンショットのライブで、選局にかかったつもりで待つ長さ (`Screenshots` が選局の間を撮るときだけ延ばす) */
    @Volatile
    var tuneMs = 300L

    /** アプリに覚えさせる繋ぐ先 */
    val url = "http://127.0.0.1:${server.localPort}/"

    init {
        thread(name = "FakeDenpa", isDaemon = true) {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                try {
                    pool.execute { socket.use(::handle) }
                } catch (_: RejectedExecutionException) {
                    // 閉じている途中
                    socket.close()
                    break
                }
            }
        }
    }

    private fun handle(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        try {
            val (method, target) = readLine(input)?.split(' ')?.takeIf { it.size >= 2 } ?: return
            val headers = generateSequence { readLine(input)?.takeIf { it.isNotEmpty() } }
                .mapNotNull { line -> line.indexOf(':').takeIf { it > 0 }?.let { line.take(it).trim().lowercase() to line.substring(it + 1).trim() } }
                .toMap()
            // 本文 (観た位置・実況のライブの受け口の POST) は読む (readNBytes は Android 13 からなので1つずつ)
            val body = ByteArrayOutputStream()
            repeat(headers["content-length"]?.toIntOrNull() ?: 0) { input.read().takeIf { it >= 0 }?.let(body::write) ?: return }
            val path = target.substringBefore('?')
            requests += "$method $path"
            targets += target
            route(method, path, target.substringAfter('?', ""), headers["range"], body.toString("UTF-8"), out)
        } catch (_: SocketException) {
            // アプリが先に閉じた (局を替えた・画面を離れた)
        } catch (_: InterruptedException) {
            // 閉じている途中 (実況のライブの受け口が待たせている間)
        }
    }

    private fun route(method: String, path: String, query: String, range: String?, body: String, out: OutputStream) {
        // 実況のコメント (smoke もスクリーンショットも同じ。作り物の過去ログは `showcase` で替える)
        when (path) {
            "/api/jikkyo/kakolog" -> return json(out, FakeJikkyo.kakolog(query, showcase))
            "/api/jikkyo/feed" -> return json(out, FakeJikkyo.feed(body))
        }
        if (showcase && showcaseRoute(method, path, query, range, out)) return
        val recording = Regex("/api/recordings/(\\d+)/(detail|resume|file|poster)").matchEntire(path)
        val live = Regex("/api/services/(\\d+)/live").matchEntire(path)?.groupValues?.get(1)?.toLong()
        val reserve = Regex("/api/programs/(\\d+)/record").matchEntire(path)?.groupValues?.get(1)?.toLong()
        when {
            path == "/api/health" -> json(out, """{"ok":true,"version":"v2.64.0"}""")
            // 番組表 (地上波だけ。局の一覧と同じ2局)
            path == "/api/programs" -> json(out, guide(query))
            reserve != null -> reserveRoute(method, reserve, out)
            path == "/api/services" -> json(out, services())
            // 局の勢い。いま映している局 (勢いの小さい [SERVICE_ID]) より隣の局が上
            path == "/api/jikkyo/ranking" -> json(out, if (showcase) Showcase.ranking() else """{"at":${System.currentTimeMillis()},"channels":[{"serviceId":$SERVICE_ID,"force":3},{"serviceId":$NEXT_SERVICE_ID,"force":36}]}""")
            // 局の切り替えの行き先も同じ映像を流す
            live == SERVICE_ID || live == NEXT_SERVICE_ID ->
                // 黙るのが先 (黙らせてから 503 を返し続ける並びを作れるように)
                if (emptyLive.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) {
                    empty(out, "video/mp4")
                } else if (stallLive.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) {
                    stall(out, "live.mp4", "video/mp4")
                } else if (failLive.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) {
                    respond(out, 503, "text/plain", "restarting".toByteArray())
                } else {
                    media(out, "live.mp4", "video/mp4", range, H264)
                }
            path == "/api/services/$SERVICE_ID/record" && method == "POST" ->
                json(out, """{"recorded":"$PROGRAM_TITLE","programId":1,"reserved":true}""")
            path == "/api/programs/$PROGRAM_ID" ->
                json(out, """{"name":"$PROGRAM_TITLE[字]","service_name":"$SERVICE_NAME","description":"$PROGRAM_DESCRIPTION","extended":{"出演者":"偽の人"},"genre_detail":[{"lv1":0,"lv2":0}],"audios":[{"componentType":3,"langs":["jpn"]}],"video_type":"mpeg2","video_resolution":"1080i","is_free":true}""")
            path == "/api/recordings" -> json(out, recordings())
            path == "/api/events" -> events(out)
            recording != null && method == "POST" -> respond(out, 204, "text/plain", ByteArray(0))
            recording?.groupValues?.get(2) == "detail" -> json(out, """{"description":"$RECORDING_DESCRIPTION","extended":{}}""")
            // 録画の観方。エンコード済みのファイル (H.264) をそのまま開く
            path == "/api/recordings/$RECORDING_ID/playback" ->
                json(out, """{"duration":10,"axis":"encoded","audios":[],"offers":[{"codec":"h264","way":"file","source":"encoded","codecs":"avc1.42c00d,mp4a.40.2"},{"codec":"h264","way":"stream","codecs":"avc1.42c00d,mp4a.40.2"}],"ruler":{"kept":null,"skip":0},"auto":${auto(query, FILE_H264)}}""")
            // 録画の状態。実況のチャンネルと元の TS の頭の放送時刻 (コメントは作り物の過去ログ。`FakeJikkyo`)
            path == "/api/recordings/$RECORDING_ID" ->
                json(out, """{"id":$RECORDING_ID,"encoded":true,"state":"available","durationMs":10000,"jikkyo":{"channel":"jk1","head":$JIKKYO_HEAD,"end":${JIKKYO_HEAD + 10_000}}}""")
            path == "/api/recordings/$RECORDING_ID/file" -> media(out, "recording.mkv", "video/x-matroska", range)
            // エンコード前の録画: ファイルは元の TS だけなので、変換して流してもらう (エミュレータは MPEG-2 をデコードできない)。
            // ストリームはライブと同じ fMP4 (塊の時刻は 0 から)。CM は 4〜6 秒 (CM 飛ばしでリクエストし直す)
            path == "/api/recordings/$RAW_ID/playback" ->
                json(out, """{"duration":10,"axis":"ts","audios":[],"offers":[{"codec":"h264","way":"stream","codecs":"avc1.42c00d,mp4a.40.2"},{"codec":"av1","way":"stream"},{"codec":"mpeg2","way":"raw"}],"auto":${auto(query, STREAM_H264)}}""")
            path == "/api/recordings/$RAW_ID/chapters" ->
                json(out, """{"chapters":[{"start":0,"end":4,"title":"本編"},{"start":4,"end":6,"title":"CM"},{"start":6,"end":10,"title":"本編"}]}""")
            path == "/api/recordings/$RAW_ID/stream" -> media(out, "live.mp4", "video/mp4", range, H264)
            // エンコード済みの録画の字幕 (文字の配置)
            path == "/api/recordings/$RECORDING_ID/captions.json" -> json(out, FakeCaptions.smoke)
            // 追っかけはライブと同じエンコード方式の fMP4 (10 秒で閉じる。録り終える前に閉じたので、アプリはいた位置からリクエストし直す)
            path == "/api/recordings/$CHASE_ID/chase" ->
                if (busyChase.get()) {
                    respond(out, 503, "application/json", """{"message":"サーバが混んでいます"}""".toByteArray())
                } else {
                    media(out, "live.mp4", "video/mp4", range, H264)
                }
            // 録画の状態 (追っかけの画面がエンコードが終わったかを聞く)
            path == "/api/recordings/$CHASE_ID" ->
                json(
                    out,
                    if (chaseEncoded.get()) """{"id":$CHASE_ID,"encoded":true,"state":"available","durationMs":10000}"""
                    else """{"id":$CHASE_ID,"encoded":false,"state":"recording","durationMs":null}""",
                )
            // 録画の観方。エンコードが終わっていればファイル (H.264) をそのまま開ける。録画中は 404 (denpa と同じ)
            path == "/api/recordings/$CHASE_ID/playback" ->
                if (chaseEncoded.get()) {
                    json(out, """{"duration":10,"axis":"encoded","audios":[],"offers":[{"codec":"h264","way":"file","source":"encoded","codecs":"avc1.42c00d,mp4a.40.2"}],"auto":${auto(query, FILE_H264)}}""")
                } else {
                    respond(out, 404, "text/plain", "not found".toByteArray())
                }
            // エンコードが終わったあとのファイル (録画と同じ映像。色で移ったのが分かる)。録画中に戻したあとの読み足しでも映せるよう、いつでも返す
            path == "/api/recordings/$CHASE_ID/file" -> media(out, "recording.mkv", "video/x-matroska", range)
            else -> respond(out, 404, "text/plain", "not found".toByteArray())
        }
    }

    /**
     * スクリーンショットを撮るときのエンドポイント (`Showcase`)。答えたら true (ほかは smoke と同じエンドポイントへ)。
     * ライブは**選局に [tuneMs] かかったつもりで待ってから、放送と同じ速さで**流す (`paced`)。作り物の録画は、どれも同じ映像と字幕
     */
    private fun showcaseRoute(method: String, path: String, query: String, range: String?, out: OutputStream): Boolean {
        val (serviceId, servicePart) = Regex("/api/services/(\\d+)/(live|logo|record)").matchEntire(path)?.destructured
            ?.takeIf { (id, _) -> Showcase.hasService(id.toLong()) }?.let { (id, part) -> id.toLong() to part } ?: (null to null)
        val (recordingId, recordingPart) = Regex("/api/recordings/(\\d+)/(detail|file|poster|chase|playback|captions\\.json)").matchEntire(path)?.destructured
            ?.takeIf { method == "GET" }?.let { (id, part) -> id.toLong() to part } ?: (null to null)
        val program = Regex("/api/programs/(\\d+)").matchEntire(path)?.groupValues?.get(1)?.toLong()
        when {
            path == "/api/programs" -> json(out, Showcase.guide(query))
            path == "/api/services" -> json(out, Showcase.services())
            path == "/api/recordings" -> json(out, Showcase.recordings())
            program != null -> Showcase.program(program)?.let { json(out, it) } ?: respond(out, 404, "text/plain", "not found".toByteArray())
            // 録画の状態。実況のチャンネルと元の TS の頭の放送時刻 (コメントは作り物の過去ログ。`FakeJikkyo`)
            path.matches(Regex("/api/recordings/\\d+")) ->
                json(out, """{"id":${path.substringAfterLast('/')},"encoded":true,"state":"available","durationMs":30000,"jikkyo":{"channel":"jk5","head":$JIKKYO_HEAD,"end":${JIKKYO_HEAD + 30_000}}}""")
            serviceId != null -> when (servicePart) {
                "live" -> {
                    try {
                        Thread.sleep(tuneMs)
                    } catch (_: InterruptedException) {
                        return true
                    }
                    paced(out, Showcase.liveAsset(serviceId))
                }
                "logo" -> respond(out, 200, "image/png", Showcase.logo(serviceId) ?: ByteArray(0))
                else -> json(out, """{"recorded":"","programId":${serviceId * 10},"reserved":true}""")
            }
            recordingId == null -> return false
            else -> when (recordingPart) {
                "detail" -> json(out, Showcase.detail(recordingId))
                "poster" -> respond(out, 200, "image/jpeg", Showcase.poster(recordingId))
                "file" -> media(out, "showcase.mkv", "video/x-matroska", range)
                "chase" -> paced(out, Showcase.liveAsset(recordingId))
                // どの録画も、エンコード済みのファイル (H.264。showcase.mkv) をそのまま開く
                "playback" -> json(out, """{"duration":30,"axis":"encoded","audios":[],"offers":[{"codec":"h264","way":"file","source":"encoded","codecs":"avc1.42c00d,mp4a.40.2"}],"ruler":{"kept":null,"skip":0},"auto":${auto(query, FILE_H264)}}""")
                else -> json(out, FakeCaptions.showcase)
            }
        }
        return true
    }

    /** 番組表で予約した番組 (番組 ID → 状態)。番組表の答えに載せる */
    private val reservations = java.util.concurrent.ConcurrentHashMap<Long, String>()

    /**
     * 番組表 (`api/programs?type=GR&from=&to=`)。地上波の2局に、1時間ごとの番組を `from` から `to` まで。
     * [SERVICE_ID] のいまの番組は [PROGRAM_ID] (ライブと同じ番組。詳細の中身が引ける)。
     * 地上波のほかの種別は局が無い
     */
    private fun guide(query: String): String {
        val params = query.split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val type = params["type"].orEmpty()
        val from = params["from"]?.toLongOrNull() ?: 0L
        val to = params["to"]?.toLongOrNull() ?: 0L
        if (type != "GR") return """{"type":"$type","from":$from,"to":$to,"until":null,"services":[]}"""
        val nowHour = System.currentTimeMillis() / HOUR_MS * HOUR_MS
        fun programs(service: Long, title: String): String = (from / HOUR_MS * HOUR_MS until to step HOUR_MS).joinToString(",") { start ->
            val (id, name) = when {
                service == SERVICE_ID && start == nowHour -> PROGRAM_ID to PROGRAM_TITLE
                else -> service * 1_000_000 + start / HOUR_MS % 1_000_000 to "$title ${start / HOUR_MS % 24}"
            }
            val reservation = reservations[id]?.let { """{"state":"$it","reason":null,"ruleId":null}""" } ?: "null"
            """{"id":$id,"name":"$name","startAt":$start,"endAt":${start + HOUR_MS},"description":"","genre":[{"lv1":0,"lv2":0}],"copyNever":false,"reservation":$reservation,"recordingId":null}"""
        }
        return """{"type":"GR","from":$from,"to":$to,"until":null,"services":[
            {"id":$SERVICE_ID,"name":"$SERVICE_NAME","remoteControlKey":1,"logo":null,"programs":[${programs(SERVICE_ID, PROGRAM_TITLE)}]},
            {"id":$NEXT_SERVICE_ID,"name":"$NEXT_SERVICE_NAME","remoteControlKey":2,"logo":null,"programs":[${programs(NEXT_SERVICE_ID, NEXT_PROGRAM_TITLE)}]}]}"""
    }

    /** 番組の予約 (`POST`) と取消 (`DELETE`)。予約は「予約済み」、取消は予約が無ければ 404 */
    private fun reserveRoute(method: String, id: Long, out: OutputStream) {
        when (method) {
            "POST" -> {
                reservations[id] = "scheduled"
                pendingEvents += "event: reservations\ndata: 1\n\n"
                json(out, """{"recorded":"","programId":$id,"reserved":true,"state":"scheduled","reason":null}""")
            }
            "DELETE" -> if (reservations.remove(id) != null) {
                pendingEvents += "event: reservations\ndata: 1\n\n"
                json(out, """{"stopped":false}""")
            } else {
                respond(out, 404, "application/json", """{"message":"予約がありません"}""".toByteArray())
            }
            else -> respond(out, 404, "text/plain", "not found".toByteArray())
        }
    }

    /** 局は2つ (左右の局の切り替えで行き来する)。どちらも放送中 (番組名がある。サブチャンネルとして飛ばされない) */
    private fun services(): String {
        val now = System.currentTimeMillis()
        fun service(id: Long, name: String, key: Int, title: String) =
            """{"id":$id,"type":"GR","name":"$name","remoteControlKey":$key,"live":"api/services/$id/live","jikkyo":"jk$key",
            "now":{"id":${id * 10},"title":"$title","startAt":${now - 600_000},"endAt":${now + 3_000_000}}}"""
        return "[${service(SERVICE_ID, SERVICE_NAME, 1, PROGRAM_TITLE)},${service(NEXT_SERVICE_ID, NEXT_SERVICE_NAME, 2, NEXT_PROGRAM_TITLE)}]"
    }

    /**
     * 録り終えた録画と、録っている最中の録画 (追っかけ。1時間後まで録る)。後者はエンコードが終わっていれば (`encodeChase`)、ファイルを持つ録り終えた録画。
     * エンコード前の録画 [RAW_ID] は [RECORDING_ID] の1時間あと (一覧はいちばん古い録画にフォーカスして開くので、[RECORDING_ID] をいちばん古いままにする)
     */
    private fun recordings(): String {
        val now = System.currentTimeMillis()
        val start = now - 86_400_000
        val chase = if (chaseEncoded.get()) {
            """"recording":false,"chase":null,"files":[{"source":"encoded","codec":"h264","url":"api/recordings/$CHASE_ID/file"}]"""
        } else {
            """"recording":true,"chase":"api/recordings/$CHASE_ID/chase","files":[]"""
        }
        return """[{"id":$RECORDING_ID,"title":"$RECORDING_TITLE","serviceName":"$SERVICE_NAME","startAt":$start,"durationMs":10000,"watchedAt":null,
            "files":[{"source":"encoded","codec":"h264","url":"api/recordings/$RECORDING_ID/file"}]},
            {"id":$CHASE_ID,"title":"$CHASE_TITLE","serviceName":"$SERVICE_NAME","startAt":${now - 120_000},"endAt":${now + 3_600_000},$chase},
            {"id":$RAW_ID,"title":"$RAW_TITLE","serviceName":"$SERVICE_NAME","startAt":${start + 3_600_000},"durationMs":10000,"watchedAt":null,
            "files":[{"source":"ts","codec":"mpeg2","url":"api/recordings/$RAW_ID/file?source=ts"}]}]"""
    }

    /**
     * 追っかけの録画のエンコードが終わった (`done`) か、録画中に戻す。どちらも denpa と同じく `recordings` を知らせる
     * (アプリは通知のたびに録画の状態を聞き、一覧を読み直す)
     */
    fun encodeChase(done: Boolean) {
        chaseEncoded.set(done)
        pendingEvents += "event: recordings\ndata: 1\n\n"
    }

    /** 次の通知で送るもの (`yieldLive`・`eew`)。通知に繋いでいるストリームが取り出して送る */
    private val pendingEvents = ConcurrentLinkedQueue<String>()

    /**
     * **ライブがチューナーを録画に譲った**ことを知らせる (denpa の `yielded`)。局は [SERVICE_ID]、譲った録画は追っかけの [CHASE_ID]。
     * ライブのストリームは閉じない — 偽のライブは 10 秒で閉じるので、それを、チューナーを取り上げられて閉じたものに見立てる
     */
    fun yieldLive() {
        val endAt = System.currentTimeMillis() + 3_600_000
        pendingEvents += "event: yielded\ndata: {\"serviceId\":$SERVICE_ID,\"recording\":{\"id\":$CHASE_ID,\"title\":\"$CHASE_TITLE\",\"serviceName\":\"$NEXT_SERVICE_NAME\",\"endAt\":$endAt}}\n\n"
    }

    /**
     * **緊急地震速報 (警報) を受けた**ことを知らせる (denpa の `eew`)。切り替える先と NHK総合は、どちらも [SERVICE_ID] (偽の総合)。
     * 発表の時刻はいま (`replay` ではないので、アプリは鳴らして切り替える)
     */
    fun eew(tag: String) {
        val at = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        pendingEvents += "event: eew\ndata: {\"tag\":\"$tag\",\"state\":\"warning\",\"body\":\"$EEW_BODY\",\"serviceId\":$SERVICE_ID,\"nhk\":[$SERVICE_ID]," +
            "\"tune\":true,\"reason\":null,\"replay\":false,\"at\":\"$at\"}\n\n"
    }

    /**
     * 通知 (SSE)。頭に書き添えを1行送り、閉じられるまで 5 秒おきに `ping` を送る。作り物の録画を返すときは、エンコードの進み (`encode`) も一緒に。
     * リクエストされた通知 (`yieldLive`・`eew`) は待たずに送る
     */
    private fun events(out: OutputStream) {
        out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n: connected\n\n".toByteArray())
        out.flush()
        try {
            while (!server.isClosed) {
                if (showcase) out.write("event: encode\ndata: {\"recordingId\":${Showcase.ENCODING_ID},\"percent\":${Showcase.ENCODING_PERCENT}}\n\n".toByteArray())
                out.flush()
                val until = System.currentTimeMillis() + 5_000
                while (System.currentTimeMillis() < until && !server.isClosed) {
                    generateSequence { pendingEvents.poll() }.forEach { out.write(it.toByteArray()) }
                    out.flush()
                    Thread.sleep(EVENT_POLL_MS)
                }
                out.write("event: ping\ndata: {}\n\n".toByteArray())
                out.flush()
            }
        } catch (_: InterruptedException) {
        }
    }

    /** 長さを言わずに (denpa のライブと同じ) 200 を返し、何も送らずに閉じる */
    private fun empty(out: OutputStream, type: String) {
        out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\n$CODEC_HEADER: $H264\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }

    /** 長さを言わずに (denpa のライブと同じ) 半分だけ送り、閉じずに黙る */
    private fun stall(out: OutputStream, asset: String, type: String) {
        val bytes = assets.open(asset).use(InputStream::readBytes)
        out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\n$CODEC_HEADER: $H264\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(bytes, 0, bytes.size / 2)
        out.flush()
        try {
            Thread.sleep(STALL_HOLD_MS)
        } catch (_: InterruptedException) {
        }
    }

    /**
     * 長さを言わずに (denpa のライブと同じ)、**放送と同じ速さで**送る (頭の [HEAD_START_MS] ぶんだけは先に)。まとめて送ると、
     * アプリは溜まりすぎ (遅れ) とみなして先へ飛び、すぐ終わりまで観て繋ぎ直してしまう (`CatchUp`)。速さは大きさを長さで割って見積もる
     */
    private fun paced(out: OutputStream, asset: String) {
        val bytes = assets.open(asset).use(InputStream::readBytes)
        out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\n$CODEC_HEADER: $H264\r\nConnection: close\r\n\r\n".toByteArray())
        val start = System.nanoTime()
        var sent = 0
        try {
            while (sent < bytes.size && !server.isClosed) {
                val elapsed = (System.nanoTime() - start) / 1_000_000 + HEAD_START_MS
                val due = (bytes.size * elapsed / SHOWCASE_LIVE_MS).coerceAtMost(bytes.size.toLong()).toInt()
                if (due > sent) {
                    out.write(bytes, sent, due - sent)
                    out.flush()
                    sent = due
                }
                Thread.sleep(PACE_MS)
            }
        } catch (_: InterruptedException) {
        }
    }

    /** `codec` は応答ヘッダ `X-Denpa-Codec` に入れる形式 (ライブ・追っかけ・録画のストリーム。ファイルは付けない) */
    private fun media(out: OutputStream, asset: String, type: String, range: String?, codec: String? = null) {
        val bytes = assets.open(asset).use(InputStream::readBytes)
        val named = codec?.let { arrayOf("$CODEC_HEADER: $it") } ?: emptyArray()
        val match = range?.let { Regex("bytes=(\\d*)-(\\d*)").matchEntire(it.trim()) }
        val (first, last) = match?.destructured ?: return respond(out, 200, type, bytes, "Accept-Ranges: bytes", *named)
        // bytes=N- / bytes=N-M / bytes=-N (後ろから N バイト)
        val from = if (first.isEmpty()) (bytes.size - (last.toIntOrNull() ?: 0)).coerceAtLeast(0) else first.toInt()
        val to = if (first.isEmpty()) bytes.size - 1 else last.toIntOrNull()?.coerceAtMost(bytes.size - 1) ?: (bytes.size - 1)
        if (from >= bytes.size || from > to) return respond(out, 416, type, ByteArray(0), "Content-Range: bytes */${bytes.size}")
        respond(out, 206, type, bytes.copyOfRange(from, to + 1), "Content-Range: bytes $from-$to/${bytes.size}", *named)
    }

    /**
     * 録画の観方の `auto`。`playable` (`,` 区切り) に `h264` があれば `chosen` (映像はどれも H.264)、無ければ選べない (`null`)。
     * `playable` を付けずに聞かれたら `null` (アプリはいつも付けて聞く)
     */
    private fun auto(query: String, chosen: String): String {
        val playable = query.split('&').firstOrNull { it.startsWith("playable=") }?.substringAfter('=') ?: return "null"
        return if ("h264" in playable.split(',')) chosen else "null"
    }

    private fun json(out: OutputStream, body: String) = respond(out, 200, "application/json", body.toByteArray())

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray, vararg extra: String) {
        val head = buildString {
            append("HTTP/1.1 $code ${REASONS[code] ?: "OK"}\r\n")
            append("Content-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n")
            extra.forEach { append(it).append("\r\n") }
            append("\r\n")
        }
        out.write(head.toByteArray())
        out.write(body)
        out.flush()
    }

    /** 1行 (CRLF まで) を ISO-8859-1 で。繋ぎが閉じていれば null */
    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (line.size() == 0) null else line.toString("ISO-8859-1")
            if (b == '\n'.code) return line.toString("ISO-8859-1").trimEnd('\r')
            line.write(b)
        }
    }

    override fun close() {
        server.close()
        pool.shutdownNow()
    }

    companion object {
        /** 応答ヘッダの名前と、偽の映像の形式 (どれも H.264) */
        private const val CODEC_HEADER = "X-Denpa-Codec"
        private const val H264 = "h264"
        /** 録画の観方の `auto`: エンコード済みのファイル (H.264) をそのまま、変換して流す H.264 */
        private const val FILE_H264 = """{"way":"file","codec":"h264","source":"encoded"}"""
        private const val STREAM_H264 = """{"way":"stream","codec":"h264"}"""
        const val SERVICE_ID = 3273601024L
        const val SERVICE_NAME = "偽の総合"
        const val PROGRAM_TITLE = "偽の番組"
        /** いまの番組の番組 ID (`now.id`。局の id × 10) と、その説明 (`api/programs/<id>`。ライブの詳細に出る) */
        const val PROGRAM_ID = SERVICE_ID * 10
        const val PROGRAM_DESCRIPTION = "偽の番組の説明"
        private const val HOUR_MS = 3_600_000L
        /** 左右の切り替えで次に来る局 */
        const val NEXT_SERVICE_ID = 3273601032L
        const val NEXT_SERVICE_NAME = "偽の教育"
        const val NEXT_PROGRAM_TITLE = "偽の講座"
        const val RECORDING_ID = 1L
        const val RECORDING_TITLE = "偽の録画"
        /** 録画の説明 (`detail`)。詳細に出る */
        const val RECORDING_DESCRIPTION = "偽の denpa の録画"
        /** 録画 [RECORDING_ID] の元の TS の頭の放送時刻 (実況のコメントはここから) */
        const val JIKKYO_HEAD = 1_790_000_000_000L
        /** 録っている最中の録画 (追っかけで観る) */
        const val CHASE_ID = 2L
        const val CHASE_TITLE = "偽の録画中"
        /** エンコード前の録画 (元の TS だけ。denpa に変換して流してもらう) */
        const val RAW_ID = 3L
        const val RAW_TITLE = "偽のエンコード前"
        /** 緊急地震速報の文 (sonae の `body` にあたる) */
        const val EEW_BODY = "偽の地方で強い揺れ"
        /** 黙っている長さ (アプリが見張りで気付いてリクエストし直すより十分長く) */
        private const val STALL_HOLD_MS = 60_000L
        /** スクリーンショットのライブ・追っかけの映像の長さ (`scripts/smoke-media.sh` の showcase-live) と、先に送るぶん・送る間 */
        private const val SHOWCASE_LIVE_MS = 120_000L
        private const val HEAD_START_MS = 2_000L
        private const val PACE_MS = 200L
        /** 通知のストリームが、リクエストされた通知 (`yieldLive`) を見に行く間 */
        private const val EVENT_POLL_MS = 200L
        private val REASONS = mapOf(200 to "OK", 204 to "No Content", 206 to "Partial Content", 404 to "Not Found", 503 to "Service Unavailable", 416 to "Range Not Satisfiable")
    }
}
