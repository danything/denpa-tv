package io.github.danything.denpatv.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.ts.TsExtractor
import io.github.danything.denpatv.data.CaptionCue
import io.github.danything.denpatv.data.CaptionFeed
import io.github.danything.denpatv.data.CaptionFrame
import io.github.danything.denpatv.data.CaptionPage
import io.github.danything.denpatv.data.CaptionPages
import io.github.danything.denpatv.data.CaptionPaths
import io.github.danything.denpatv.data.ClockNotice
import io.github.danything.denpatv.data.CueTimeline
import io.github.danything.denpatv.data.Http
import io.github.danything.denpatv.data.CODEC_HEADER
import io.github.danything.denpatv.data.LiveQuality
import io.github.danything.denpatv.data.ORIGIN_HEADER
import io.github.danything.denpatv.data.Pts
import io.github.danything.denpatv.data.Unauthorized
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.IOException
import java.net.URI

/**
 * **TsExtractor が 0 に寄せた幅を覚えておく** (元の TS の字幕を放送の PTS で突き合わせるため。`Pts.broadcast`)。
 *
 * Media3 の TsExtractor は、最初の PTS を 0 に寄せた時刻でサンプルを出す。寄せ幅は渡した `TimestampAdjuster` が持って
 * いるので、**Extractor を作るところで自分の `TimestampAdjuster` を渡して控えておく**。中身は `DefaultExtractorsFactory` と
 * 同じ作り方の TsExtractor (ほかの形式はそのまま)。AAC だけは、形式が途中で替わったら `Format` を出し直す (`RawTsPayloadReaderFactory`)。
 * 映像をリクエストし直すたびに Extractor も作り直されるので、最後に作ったものを見る。
 *
 * `mp4` なら、fragmented MP4 の Extractor にも同じように渡す (変換したライブと、録画を denpa に流してもらうとき。denpa は塊の時刻を録画の時刻のまま書くので、
 * 寄せた幅から録画の時刻に戻せる。`StreamClock`)。応答の `X-Denpa-Origin` (元の TS のストリームで、録画の時刻の 0 にあたる PTS) も控える。
 *
 * **応答の `X-Denpa-Codec` (denpa が選んだ形式) も読んで `onCodec` に渡す** (`rememberPlayer` が溜め方を替える)。読むのは Extractor を作るとき、
 * つまり応答が届いて中身を読みはじめる前なので、溜めはじめる前に溜め方を替えられる
 */
@OptIn(UnstableApi::class, ExperimentalApi::class)
class TsClock(
    private val mp4: Boolean = false,
    private val inner: DefaultExtractorsFactory = DefaultExtractorsFactory(),
) : ExtractorsFactory {
    @Volatile
    private var adjuster: TimestampAdjuster? = null

    /** 最後の応答の `X-Denpa-Origin` (90kHz)。無ければ null */
    @Volatile
    var origin: Long? = null
        private set
    private var subtitleParserFactory: SubtitleParser.Factory = DefaultSubtitleParserFactory()
    private var transcoding = true
    /** `DefaultExtractorsFactory` の既定と同じ (H.264・H.265 は GOP の中の参照を読む)。fragmented MP4 の Extractor に渡す */
    private var gopCodecs = C.VIDEO_CODEC_FLAG_H264 or C.VIDEO_CODEC_FLAG_H265
    private var parseHagc = true

    /**
     * 応答ヘッダの `X-Denpa-Codec` を受け取る (読み込みのスレッドから呼ぶ)。音声だけ・知らない値・無ければ null。
     * 応答ごとに呼ぶので、リクエストし直したときも呼ぶ
     */
    @Volatile
    var onCodec: ((LiveQuality?) -> Unit)? = null

    /** いまの寄せ幅 (マイクロ秒)。まだ PTS を1つも読んでいなければ null */
    fun offsetUs(): Long? = adjuster?.timestampOffsetUs?.takeIf { it != C.TIME_UNSET }

    override fun createExtractors(): Array<Extractor> = swap(inner.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        origin = header(responseHeaders, ORIGIN_HEADER)?.trim()?.toLongOrNull()
        onCodec?.invoke(LiveQuality.ofHeader(header(responseHeaders, CODEC_HEADER)))
        return swap(inner.createExtractors(uri, responseHeaders))
    }

    private fun header(headers: Map<String, List<String>>, name: String): String? =
        headers.entries.firstOrNull { (key, _) -> key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    /** リクエストし直す前に、前のストリームの寄せ幅と origin を捨てる (新しいストリームを読みはじめるまで、前のもので数えないように) */
    fun reset() {
        adjuster = null
        origin = null
    }

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
        this.subtitleParserFactory = subtitleParserFactory
        inner.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    @Deprecated("Media3 で非推奨。呼ばれたら中へそのまま渡す")
    override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
        transcoding = textTrackTranscodingEnabled
        @Suppress("DEPRECATION")
        inner.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
        return this
    }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int): ExtractorsFactory {
        gopCodecs = codecsToParseWithinGopSampleDependencies
        inner.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies)
        return this
    }

    override fun setParseHagcMetadata(parseHagcMetadata: Boolean): ExtractorsFactory {
        parseHagc = parseHagcMetadata
        inner.setParseHagcMetadata(parseHagcMetadata)
        return this
    }

    /**
     * Extractor の候補は形式ごとに1つずつ並んで来て、中身を嗅いだ1つだけが使われる。**どれに渡す `TimestampAdjuster` も同じ1つにする**
     * (使われたものの幅が控えに残るように)
     */
    private fun swap(extractors: Array<Extractor>): Array<Extractor> {
        val made = TimestampAdjuster(0)
        adjuster = made
        return extractors.map {
            when {
                it is TsExtractor -> ts(made)
                mp4 && it is FragmentedMp4Extractor -> fragmentedMp4(made)
                else -> it
            }
        }.toTypedArray()
    }

    /**
     * `DefaultExtractorsFactory` の fragmented MP4 と同じ作り。違うのは `TimestampAdjuster` を渡すことと、MFRA (シークの索引) を読まないこと
     * (流しっぱなしのストリームには無い)
     */
    private fun fragmentedMp4(made: TimestampAdjuster) = FragmentedMp4Extractor(
        subtitleParserFactory,
        FragmentedMp4Extractor.codecsToParseWithinGopSampleDependenciesAsFlags(gopCodecs) or
            (if (transcoding) 0 else FragmentedMp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA) or
            (if (parseHagc) 0 else FragmentedMp4Extractor.FLAG_DISABLE_HAGC_METADATA),
        made,
        null,
        emptyList(),
        null,
    )

    /**
     * `DefaultExtractorsFactory` の TS と同じ作り。違うのは `TimestampAdjuster` を控えることと、AAC の形式が途中で替わったら
     * 出し直すこと (`RawTsPayloadReaderFactory`)
     */
    private fun ts(made: TimestampAdjuster): TsExtractor {
        return TsExtractor(
            TsExtractor.MODE_SINGLE_PMT,
            if (transcoding) 0 else TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
            subtitleParserFactory,
            made,
            RawTsPayloadReaderFactory(),
            TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES,
        )
    }
}

/**
 * denpa から受け取る字幕 (Media3 は ARIB の字幕を読まない) の、画面に出すぶん。元の TS の字幕のエンドポイント
 * (`rememberRawCaptions`) と、エンコード済みの録画の `captions.json` (`rememberCaptionPages`)。描くのは `CaptionLayer`
 */
class CaptionState(
    /** 文字の配置を描く字 (`DenpaApp.denpaFont`。アプリを開いたときに読む) */
    val font: DenpaFont,
) {
    /** 選べる字幕があるか。操作の列の「字幕」のボタンを出すかに使う */
    var available by mutableStateOf(false)
    /** 音声から作った字幕か (`CaptionPages.generated`)。聞き間違いがあるので、操作の列と通知で「自動生成」と出す */
    var generated by mutableStateOf(false)
    /** いま重ねている文字の配置 */
    var page by mutableStateOf<CaptionPage?>(null)
    /**
     * データ放送の入口に自動起動の指定があるか (ライブの `autoStart` の通知)。局を替えたら、次の局の通知が来るまで false
     * (denpa の docs/stream.md「自動で受信する端末」)
     */
    var autoStart by mutableStateOf(false)
    /** 元の TS のライブの時計 (`clock` の通知)。実況の放送時刻に使う。まだ届いていなければ null */
    @Volatile
    var clock: ClockNotice? = null
        internal set
    internal val timeline = CueTimeline()
    internal var key: Any? = null
}

/**
 * **字幕のストリーム (元の TS と、変換したライブ) を受け取って、出す番のものを選ぶ。** 描くのは `CaptionLayer`。
 *
 * - 字幕のオン・オフはエンコード済みの録画の字幕と同じ設定 (端末ごと)。オフにしてある間も、選べる字幕があるかだけは訊く
 *   (ボタンを出すため。分かったら切る)
 * - **映像が流れはじめてからリクエストする** — TsExtractor が最初の PTS を読むまで時計が無く、ライブは映像のエンドポイントが
 *   開いていないと字幕のエンドポイントが 404 を返す (denpa は字幕のためにチューナーを使わない)
 * - `generation` が変わったら (局を替えた・リクエストし直した・シークした) リクエストし直す。録画はリクエストするときの位置 (`fromMs`) から読ませる
 * - ライブは切れたら繋ぎ直す。録画は読み切ったら終わり
 *
 * @param path 字幕のエンドポイント (denpa のルートからの相対、`?from=` は付けない)。null なら受け取らない (エンコード済みのファイルなど)
 * @param fromMs 録画で読ませる位置 (ミリ秒、頭から)。ライブは null
 * @param keepOpen 字幕をオフにしていても読み続ける (実況がオンのライブ・データ放送を受信するライブ。時計の通知 (`clock`) で放送時刻を出し、`autoStart` の通知を受けるため)
 */
@OptIn(UnstableApi::class)
@Composable
fun rememberRawCaptions(
    repo: Repository,
    player: ExoPlayer,
    clock: TsClock,
    path: String?,
    generation: Any?,
    fromMs: (() -> Long)? = null,
    keepOpen: Boolean = false,
    onUnauthorized: () -> Unit = {},
): CaptionState {
    val state = remember { CaptionState(repo.app.denpaFont) }
    val enabled by repo.app.settings.subtitles.collectAsState(initial = true)
    /** 読み続けるか (字幕か実況) */
    val reading = enabled || keepOpen

    LaunchedEffect(path, generation, reading) {
        // 選べる字幕は局 (録画) ごと。再リクエスト・シークでは消さない (ボタンがちらつく)
        if (state.key != path) {
            state.key = path
            state.available = false
            state.clock = null
            state.autoStart = false
        }
        state.timeline.clear()
        state.page = null
        if (path == null) return@LaunchedEffect
        // オフにしてあって、選べる字幕があるかはもう分かっている
        if (!reading && state.available) return@LaunchedEffect
        /** 続けて断られた回数。元の TS が無い・映像が開かないままのときにリクエストし続けない */
        var refused = 0
        while (true) {
            // 映像が流れはじめる (リクエストし直した映像を TsExtractor が読みはじめる) まで待つ。
            // 局を替えた直後は前の Extractor の時計が残っているので、流れているかも見る
            delay(WAIT_MS)
            while (clock.offsetUs() == null || !player.isPlaying) delay(WAIT_MS)
            val query = CaptionPaths.query(fromMs?.invoke()?.let { it.coerceAtLeast(0) / 1000 })
            val url = repo.url(path + query)?.let { URI(it) } ?: return@LaunchedEffect
            state.timeline.clear()
            // 繋ぎ直したストリームは時刻の起点が替わりうる (変換したライブは映像をリクエストし直すと fMP4 の時刻が替わる)。新しい時計が届くまで前のもので数えない
            state.clock = null
            val finished = try {
                follow(url, repo.token, state, keepGoing = { reading }, keepCues = { enabled }).also { refused = 0 }
            } catch (_: Unauthorized) {
                return@LaunchedEffect onUnauthorized()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: CaptionFeed.Refused) {
                // 404 (映像のエンドポイントがまだ開いていない・繋ぎ直しの間)。少し待ってリクエストし直す。
                // 続くなら、録画はやめる (元の TS が無い)。ライブは間を空けてリクエストし続ける (チューナーの立ち上がりが遅いこともある)
                if (++refused >= MAX_REFUSED) {
                    if (fromMs != null) return@LaunchedEffect
                    delay(SLOW_RETRY_MS)
                }
                false
            } catch (_: Exception) {
                // 読みの途切れ。少し待ってリクエストし直す
                refused = 0
                false
            }
            // オフにしてある間に選べる字幕が分かった・録画を読み切った
            if (!reading && state.available) return@LaunchedEffect
            if (finished && fromMs != null) return@LaunchedEffect
            delay(RETRY_MS)
        }
    }

    // 出す番のものを選ぶ。**時計は再生位置を放送の PTS に戻したもの**
    LaunchedEffect(state, enabled) {
        if (!enabled) {
            state.page = null
            return@LaunchedEffect
        }
        var shown: CaptionCue? = null
        var candidate: CaptionCue? = null
        while (true) {
            delay(TICK_MS)
            val offset = clock.offsetUs() ?: continue
            val cue = state.timeline.at(Pts.broadcast(player.currentPosition, offset))
            if (cue === shown) continue
            /*
             * **2回 (`TICK_MS` ごと) 続けて同じなら出す。** リクエストし直した直後はリクエストした位置の手前のぶんがまとめて届き、そのままだと
             * 過ぎた字幕が1つずつ一瞬ずつ映る (届いた順に「いまの1枚」が入れ替わる)
             */
            if (cue !== candidate) {
                candidate = cue
                continue
            }
            shown = cue
            state.page = cue?.page?.takeIf { it.runs.isNotEmpty() }
        }
    }
    return state
}

/**
 * **エンコード済みの録画の字幕を、文字の配置で丸ごと受け取る** (`GET api/recordings/<id>/captions.json`)。再生位置を追い越していない
 * 中の最後の1枚を出す (シークしてもリクエストし直さない)。字幕を持たない録画は 404 で、そのときは何もしない。
 * `positionMs` は録画の時刻 (`playback` の物差し)。ファイルはプレーヤーの位置そのもの、denpa に流してもらうときは物差しに戻したもの
 */
@Composable
fun rememberCaptionPages(
    repo: Repository,
    path: String,
    onUnauthorized: () -> Unit,
    positionMs: () -> Long,
): CaptionState {
    val state = remember { CaptionState(repo.app.denpaFont) }
    val enabled by repo.app.settings.subtitles.collectAsState(initial = true)
    var pages by remember { mutableStateOf<CaptionPages?>(null) }

    LaunchedEffect(path) {
        // 前の録画の印を残さない
        state.generated = false
        val url = repo.url(path)?.let { URI(it) } ?: return@LaunchedEffect
        repeat(PAGES_TRIES) {
            val response = try {
                withContext(Dispatchers.IO) { Http.request(url, token = repo.token) }
            } catch (_: IOException) {
                null
            }
            when {
                response == null -> delay(RETRY_MS)
                response.code == 401 -> return@LaunchedEffect onUnauthorized()
                // 字幕を持たない録画。読み直しても同じ
                !response.ok -> return@LaunchedEffect
                else -> {
                    val read = withContext(Dispatchers.Default) { CaptionPages.parse(response.text()) }
                    pages = read
                    state.available = (read?.size ?: 0) > 0
                    state.generated = read?.generated == true
                    return@LaunchedEffect
                }
            }
        }
    }

    LaunchedEffect(pages, enabled) {
        val all = pages
        if (all == null || !enabled) {
            state.page = null
            return@LaunchedEffect
        }
        // 同じ1枚なら置き直しても描き直さない (State は同じものの代入では知らせない)
        while (true) {
            state.page = all.at(positionMs())
            delay(TICK_MS)
        }
    }
    return state
}

/**
 * 字幕のエンドポイントを読み続ける。きれいに閉じたら true。`keepGoing` が false を返す間 (字幕をオフにしてある) は、
 * 選べる字幕が分かったところでやめる
 */
private suspend fun follow(url: URI, token: String?, state: CaptionState, keepGoing: () -> Boolean, keepCues: () -> Boolean): Boolean = coroutineScope {
    val connection = withContext(Dispatchers.IO) { CaptionFeed.connect(url, token) }
    // 読むのは止まったままになる (ブロックする) ので、取り消されたら繋がりごと切って抜けさせる
    val watcher = launch {
        try {
            awaitCancellation()
        } finally {
            connection.disconnect()
        }
    }
    try {
        withContext(Dispatchers.IO) {
            DataInputStream(connection.inputStream.buffered()).use { input ->
                var finished: Boolean? = null
                while (finished == null) {
                    ensureActive()
                    when (val frame = CaptionFeed.read(input)) {
                        null -> finished = true
                        is CaptionFrame.Cue -> {
                            // 字幕をオフにして実況のために読んでいる間は溜めない (出す側が捨てないので、溜まって読むのが止まる)
                            if (!keepCues()) continue
                            state.timeline.add(frame.cue)
                            // 先読みしすぎない (録画は denpa が倍速で先へ読む)。読まずに待てば denpa も録画を読むのを止める
                            while (state.timeline.size() > MAX_AHEAD) {
                                ensureActive()
                                Thread.sleep(WAIT_MS)
                            }
                        }
                        is CaptionFrame.Tracks -> {
                            state.available = frame.count > 0
                            if (!keepGoing()) finished = false
                        }
                        is CaptionFrame.Clock -> state.clock = frame.notice
                        is CaptionFrame.AutoStart -> state.autoStart = frame.on
                        CaptionFrame.Other -> Unit
                    }
                }
                finished
            }
        }
    } finally {
        watcher.cancel()
        connection.disconnect()
    }
}

/** 字幕を映像の枠に重ねる (`TextCaptionLayer`)。映像は枠いっぱいに伸ばして出している (`PlayerFrame`) ので、字幕も枠いっぱいに伸ばす */
@Composable
fun CaptionLayer(state: CaptionState, inset: () -> Float) {
    state.page?.let { TextCaptionLayer(it, state.font, inset) }
}

/** 出す番を見直す間 (ミリ秒)。字幕の時刻の細かさ (1 コマ 33ms) くらい */
private const val TICK_MS = 33L

/** 映像が流れはじめるのを待つ刻み (ミリ秒) */
private const val WAIT_MS = 200L

/** 続けて断られたらやめる (ライブは間を空ける) 回数 (再リクエストの間と掛けて 15 秒ほど) */
private const val MAX_REFUSED = 5

/** ライブで断られ続けたときの再リクエストの間 (ミリ秒) */
private const val SLOW_RETRY_MS = 30_000L

/** 先読みして持っておく字幕の枚数の上限 */
private const val MAX_AHEAD = 200

/** リクエストし直すまでの間 (ミリ秒) */
private const val RETRY_MS = 3_000L

/** `captions.json` をリクエストする回数 (繋がらなかったときだけリクエストし直す) */
private const val PAGES_TRIES = 3
