# 使っているライブラリと、選んだ理由

選んだ日: 2026-10-04 (エミュレータで動かすテストは 2026-10-05)。**依存は少なく**を基本にして、入れるものは1つずつ理由を書く。
いま使っているバージョンは `gradle/libs.versions.toml` と `gradle/wrapper/gradle-wrapper.properties` にあり、Renovate が上げる (ここには書かない)。

## 土台 (Android / AndroidX)

| もの | メモ |
| --- | --- |
| Android Gradle Plugin | AGP 9 は Kotlin を内蔵しているので `org.jetbrains.kotlin.android` は付けない。JDK 17 以上 |
| Gradle | |
| Kotlin (Compose / serialization のコンパイラプラグイン) | Kotlin 本体と同じバージョンにそろえる (`renovate.json`) |
| Compose BOM | |
| Compose for TV (`androidx.tv:tv-material`) | TV 向けのフォーカスの見せ方 (拡大・縁取り) を持つ Card / Button / ListItem / Surface と、いちばん上の **NavigationDrawer** を使う ([リリースノート](https://developer.android.com/jetpack/androidx/releases/tv))。Android TV のデザインの指針は、行き先を 5〜6 までのナビゲーション ドロワーにまとめ、畳んだ状態 (アイコンだけの列) も見せるよう勧めていて、NavigationDrawer / ModalNavigationDrawer はどちらも実験扱いではない ([ナビゲーション ドロワーの指針](https://developer.android.com/design/ui/tv/guides/components/navigation-drawer)、2026-10-04 に確認)。メニューの3つのアイコンは Material Symbols、再生の操作ボタンのアイコンは Material Icons (どちらも Apache License 2.0) を vector drawable として置いた (アイコンのライブラリは入れない) |
| `androidx.tv:tv-foundation` | **使わない**。TV 用の Lazy レイアウトは alpha11 で非推奨、alpha12 で削除済み。普通の Compose の `LazyRow` / `LazyColumn` で足りる (同ノート) |
| Navigation 3 (`androidx.navigation3`) | 戻る履歴をただのリストとして持つ Compose 向けの新しい Navigation。行き先は `@Serializable` のクラス。**minSdk 24 を求める** ので、アプリの minSdk もこれに合わせた |
| DataStore Preferences | 繋ぐ先 (とアクセストークン)・ライブの画質と最後に観た局・CM を飛ばすか・録画の速さ・字幕・実況を流すか・コメントの一覧を出すか・音声 (名前とデュアルモノの側)・データ放送を自動で受信するか・アップデートを確かめた時刻と、許可の画面へ送ったバージョンを覚える。SharedPreferences の後継 |
| Media3 (ExoPlayer) | minSdk 23 ([リリースノート](https://developer.android.com/jetpack/androidx/releases/media3))。入れるのは `media3-exoplayer` と、映像の面 (`PlayerSurface`) の `media3-ui-compose` だけ (View の `media3-ui` は入れない。字幕は自分で描く) |

### minSdk 24 (Android 7.0)

Media3 と AndroidX の下限は 23 だが、Navigation 3 が 24 を求める。Android TV で 7.0 より前の
端末はもう少なく、23 のために Navigation を古い作りにする値打ちは無いと判断した。

### Media3 で何が再生できるか

- **fragmented MP4 (H.264 / AV1 / H.265)** — denpa のライブ (`api/services/<id>/live`)・追っかけ (`api/recordings/<id>/chase`)・
  録画を流してもらうとき (`api/recordings/<id>/stream`)。ExoPlayer の `FragmentedMp4Extractor` が読む。流しっぱなし (長さ不明) でもそのまま再生できる。
  録画のストリームは、denpa が塊の時刻 (tfdt) を録画の時刻のまま書く。`FragmentedMp4Extractor` にも自分の `TimestampAdjuster` を渡して頭を 0 に寄せ、
  寄せ幅から録画の時刻に戻す (`TsClock` の `mp4`。下の TS の字幕の時計と同じ仕組み。リクエストした位置ちょうどからは始まらないので、リクエストした位置では数えない)
- **Matroska (.mkv)** — denpa のエンコード済みの録画。`MatroskaExtractor` が読む。字幕 (`S_ARIBSUB`、放送の字幕のまま) は読まないので、
  denpa の `captions.json` (下の文字の配置) で出す
- **MPEG-TS (MPEG-2)** — 録画の元の TS (`stream?codec=mpeg2`。録画の時刻の 0 にあたる PTS を `X-Denpa-Origin` で受け取る) と、ライブ・追っかけの MPEG-2 (`?codec=raw`、いちばん遅れが少ない)。MPEG-2 をハードでデコードできる端末だけ ([playback.md](playback.md#mpeg-2-いちばん遅れが少ない))
- **ARIB の字幕は Media3 ではデコードしない。** Media3 に ARIB の字幕のパーサは無く、libaribcaption を NDK で抱えるのは重い。
  denpa がデコードして置き場所まで決めた**文字の配置** (放送の PTS 付き) を受け取り、android の Canvas で描いて重ねる
  (`ui/RawCaptions.kt`・`ui/TextCaptions.kt`。描き方は denpa のブラウザの `caption-draw.ts` に揃える。字は丸ゴシックを APK に入れて
  `Typeface.createFromAsset` で読む。下の「字幕と放送の字」)。
  時計は **TsExtractor に自分の `TimestampAdjuster` を渡して**控え、寄せ幅 (`getTimestampOffsetUs`) で再生位置を放送の
  PTS に戻す。Extractor は `DefaultExtractorsFactory` と同じ作りで、ほかの形式はそのまま (`TsClock`)。
  PES を自分で覗いて最初の PTS を読み取る手もあるが、Media3 がどの PES の PTS を 0 にしたかと食い違いうる (映像と音声で数百 ms 違う)。
  寄せ幅そのものを読めばシーク (寄せ直し) も一周 (Media3 は伸ばし続ける) もそのまま合う
- **チャプター** — Matroska の Chapters を `Chapter` として track の `Metadata` に出す (1.11.0 から。
  [リリースノート](https://github.com/androidx/media/blob/release/RELEASENOTES.md))。エンコード済みのファイルの CM 飛ばしはこれを読むので、
  自前の EBML 読みは要らない。denpa に流してもらう録画 (エンコード前など) はストリームにチャプターが無いので、denpa の `api/recordings/<id>/chapters` を読む
- **AV1 のソフトデコードは入れない。** Media3 1.9 から dav1d ベースの `decoder_av1` があるが、
  **Maven には出ておらず、NDK でソースからビルドする決まり** ([decoder_av1 の README](https://github.com/androidx/media/tree/release/libraries/decoder_av1)、
  [Media3 1.9.0 の紹介](https://android-developers.googleblog.com/2025/12/media3-190-whats-new.html))。
  `playable` に入れる AV1 は**端末がハードでデコードできるときだけ** (MediaCodecList で調べる)。入れなければ denpa はほかの形式を選ぶ。
  録画で denpa が選べなかったときだけ、端末にあるソフトのデコーダ (AV1・MPEG-2) を足して聞き直す ([playback.md](playback.md#録画))。
  denpa はほかの形式も出せるので、ソフトデコードを抱える理由が無い
- **二か国語 (デュアルモノ) の片側を両耳へ配るのは、音の出口の手前に挟む自前の `AudioProcessor`** (`ui/DualMono.kt`。
  混ぜ方は Media3 の `ChannelMixingMatrix` / `AudioMixingUtil`)。元の TS だけで、変換したライブ・追っかけは denpa にリクエストし直す (`?audio=<id>`)

## AndroidX 以外に入れたもの

### HTTP: 入れない (映像は Media3 の HttpEngine / DefaultHttpDataSource、API は HttpURLConnection)

**2026-10-04 に OkHttp を外した。** 「ライブラリはできるだけ少なく、最新のドキュメントの勧めどおりに」
という方針で見直した。

Media3 の [ネットワーク スタックのページ](https://developer.android.com/media/media3/exoplayer/network-stacks?hl=ja)
(2026-10-04 に確認) の勧めは次の順:

| 候補 | 見たところ |
| --- | --- |
| **HttpEngine** | いちばんの勧め。Android 14 (S 拡張 7) から OS に入っていて APK が増えない。HTTP/2・HTTP/3 (QUIC)。Media3 の `HttpEngineDataSource` は `media3-datasource` (ExoPlayer が既に引いている) にあり、**依存が増えない** |
| Cronet (Google Play 開発者サービス経由) | 2番目。HTTP/3 を話し APK は 100 KB 未満だが、**Play 開発者サービスが要る** (Fire TV には無い)。`media3-datasource-cronet` と Play 開発者サービスの依存が増える |
| Cronet (同梱) | Play 開発者サービスが無くても動くが APK が約 8 MB 増える |
| OkHttp | HTTP/2 まで。APK 1 MB 未満。`media3-datasource-okhttp` と OkHttp が増える |
| **DefaultHttpDataSource** | OS の HttpURLConnection。APK が増えない |

→ **映像は Android 14 からは HttpEngine、それより前は DefaultHttpDataSource** (どちらも Media3 の中の
もので依存は増えない)。どちらもページの推奨どおり `DefaultDataSource.Factory` で包み、HttpEngine は
アプリで1つを使い回す (`DenpaApp.engineHttp`)。

→ **API の JSON は OS の HttpURLConnection** (`data/Http.kt`、IO の上で呼ぶ。時間切れは接続 10 秒・
読み 30 秒と書いてある)。呼ぶのは局と録画の一覧・録画の観方とチャプターと状態・番組の中身・番組表と予約・観た位置・録画の削除・観るときの決まり (`api/playback/options`)・実況の NG ワードと勢い・`health`・テレビの登録とデータ放送の Cookie (`api/device/*`) など。
元の TS の字幕 (`api/…/captions`、長さ付きのフレームが続く本文) も同じ HttpURLConnection で読み続ける (`data/Captions.kt`)。エンコード済みの録画の字幕 (`captions.json`) も同じ。

→ **アプリの中のアップデート (GitHub のリリースを引く・APK を取る) も HttpURLConnection** (`data/Update.kt`)。入れるのは OS の
`PackageInstaller` のセッション (`Updater.kt`)。アップデートのライブラリは入れない。

→ **denpa の通知 (`api/events`、Server-Sent Events) も HttpURLConnection** で読む (`data/Sse.kt`)。EventSource の
ライブラリ (OkHttp の `okhttp-sse` など) は入れない。行の読み分けは数十行で、60 秒何も届かなければ切れた接続とみなすのは
読みの時間切れ (`readTimeout`) で足りる。繋ぐのはアプリが前に出ている間だけで、Compose の `LifecycleStartEffect`
(`androidx.lifecycle:lifecycle-runtime-compose`。Compose UI が既に引いているので依存は増えない) で Activity に沿わせる
(`ProcessLifecycleOwner` の `lifecycle-process` は使わない)。

→ **実況のコメント (`api/jikkyo/feed`・`api/jikkyo/kakolog`) も HttpURLConnection** で読む (`data/JikkyoServer.kt`)。どちらも denpa の受け口で、
テレビは外 (NX-Jikkyo・過去ログ API) へ繋がない (2026-11-28 に、denpa v2.64.0 に合わせて自前の WebSocket から替えた)。ライブはロングポーリングで、
denpa が 20 秒まで返事を待つのは読みの時間切れ (`READ_TIMEOUT_MS`、30 秒) に収まる。局を替えたときは待っている繋ぎを `disconnect` で切る

OkHttp (と Retrofit / Ktor) を採らない理由:

- **denpa は家の LAN の素の HTTP/1.1。** HTTP/2・HTTP/3 が効くのは CDN 越しの適応配信で
  (同じページもそう書いている)、LAN の1本のストリームでは OkHttp でも OS の HTTP でも同じ
- 画像のライブラリも入れない (下記) ので、OkHttp を分け合う相手が無い。Media3 の推奨 (HttpEngine) に従うほうが依存が少ない

**キャッシュ (`CacheDataSource`) は使わない。** ライブは流しっぱなしの1本で、溜めても二度と読まない。
録画は LAN の denpa から読むので、端末に溜めても速くならず、テレビの少ない容量を食うだけ。

### JSON: kotlinx.serialization

| 候補 | バージョン (日付) | 見たところ |
| --- | --- | --- |
| **kotlinx.serialization** | 1.11.0 (2026-10-04 に調べたとき) | Kotlin のコンパイラプラグインで直列化のコードを作る。反射も KSP も要らない。**Navigation 3 の行き先にも同じ `@Serializable` を使う**ので、どのみち入る |
| Moshi | 1.15.2 (2024-12) | codegen には KSP が要る。最後のリリースから2年近く動いていない |

→ **kotlinx.serialization**。知らない鍵は無視する設定にしてある (denpa は JSON に鍵を足すことがある)。

### 画像: 入れない (HttpURLConnection + BitmapFactory + LruCache)

**2026-10-04 に Coil を外した。** 出すのは局ロゴと録画のポスターだけ (小さい画像) で、
要るのは「出す大きさに縮めて読む」と「読んだものを覚えておく」の2つ。どちらも Android の
[大きな画像を効率よく読み込む](https://developer.android.com/topic/performance/graphics/load-bitmap) の
やり方 (`inSampleSize` で 2 の冪に縮める) と `LruCache` で足りる (`data/Images.kt`、
`ui/RemoteImage.kt`)。Coil 3.6.3 / Glide 5 の持つディスクキャッシュ・変換・GIF などは使わない。

録画の一覧の上に敷く大きな画像 (フォーカスしている録画のポスター) と、詳細の後ろのうすい画像も同じもので出す。
どちらもぼかして暗くするので、**読むときに 64×36 まで縮めて箱でぼかし、描くときは引き伸ばすだけ** (`Images.loadBlurred`)。
描くたびにぼかす RenderEffect (`Modifier.blur`、Android 12 から) は使わない — 軽く、Android のバージョンで見た目も変わらない。
ほかに、**出す大きさちょうどに読む** (2 の冪で縮めたあと BitmapFactory の拡大率で)、**ポスターは RGB_565**
(透けないので ARGB の半分)、覚えておく量は端末のメモリの級の 1/8 (8〜64MB)。どれも BitmapFactory だけで足りる。
一覧の上の段の組み方は Google TV の「没入型の一覧」に倣ったが、その部品 (`ImmersiveList`) は
tv-material 1.1.0 には無い (alpha の頃にあって外された) ので、Box に画像と見出しと格子を重ねて組んだ (`ui/RecordingsScreen.kt`)

### Baseline Profile: 入れない (手で書いた `app/src/main/baseline-prof.txt`)

入れたときに、よく通るコードを先に機械語にしておく ([Baseline Profile](https://developer.android.com/topic/performance/baselineprofiles/overview))。
**ライブラリは足していない。** APK に入った profile を端末に置く `androidx.profileinstaller` は Compose がもともと連れてきていて
(Play ストアを通さずに入れても効く)、Compose・tv-material・Media3 は自分の profile を持っている。足したのはアプリの分だけで、
`app/src/main/baseline-prof.txt` に起動・録画の一覧・ライブで通るクラス (`ui/**`・`data/**`・`DenpaApp`・`MainActivity`) を書いた。
AGP がライブラリの分とまとめ、R8 で縮めた名前に書き換えて `assets/dexopt/baseline.prof` に入れる (縮めた APK で確かめた)。

`androidx.baselineprofile` (Gradle の plugin と、Macrobenchmark で端末を動かして profile を作る組) は入れない。
作るには root の取れる (userdebug の) エミュレータで Macrobenchmark を走らせる別のモジュールが要り、CI の手間に見合わない。
アプリのコードは小さいので、包みごと書いておけば足りる

### QR コード: Project Nayuki の QR Code generator を同梱する (MIT)

繋ぐ画面で、スマホに読ませる QR を出すのに使う (2026-10-04 に決めた)。

| 候補 | バージョン (日付) | 見たところ |
| --- | --- | --- |
| ZXing (`com.google.zxing:core`) | 3.5.4 (2025-11) | 定番。読み取り (カメラ) まで入った大きなライブラリで、要るのは書き出しの一部だけ。依存が1つ増える |
| **[QR Code generator](https://github.com/nayuki/QR-Code-generator) (Project Nayuki)** | main 3c6d0b3 (2026-08-31) | 書き出しだけの小さなもの。Java 実装は依存なしの 4 ファイル (約 1,300 行)。MIT |

→ **Nayuki の Java 実装を `app/src/main/java/io/nayuki/qrcodegen/` に同梱**
(`QrCode` / `QrSegment` / `BitBuffer` / `DataTooLongException`。漢字向けの `QrSegmentAdvanced` は使わないので入れない)。
依存を増やさず、描くのは Compose の Canvas (`ui/QrCodeView.kt`)。各ファイルの頭に元の著作権表示と MIT の許諾文を残してある。
更新は Renovate では追えないので、上流に直しが入ったら手で写す。

### アクセストークンの置き場: 暗号化しない DataStore

テレビを denpa に登録して受け取るアクセストークンは、ほかの設定と同じ DataStore (アプリの領域) に置く。
EncryptedSharedPreferences (`androidx.security:security-crypto`) は 1.1.0-beta01 (2025-06) で**全部非推奨**になり、
「プラットフォームの API と Android Keystore を直に使え」とされている
([リリースノート](https://developer.android.com/jetpack/androidx/releases/security))。アプリの領域は他のアプリから読めず、
アクセストークンは denpa の画面から (またはこのアプリの設定の「接続先」のボタンで) いつでも無効にできるので、暗号化の仕組みは足さない。

### ホームの「続きを視聴」: 入れない (OS の `TvContract.WatchNextPrograms`)

2026-10-05 に決めた。録画を途中で閉じたら、Google TV / Android TV のホームの「続きを視聴」に出す (`data/WatchNext.kt`、`data/WatchNextRows.kt`)。

| 候補 | 見たところ |
| --- | --- |
| `androidx.tvprovider` (`TvContractCompat` / `WatchNextProgram.Builder`) | 列の名前と ContentValues を組む Builder。API 26 未満でも呼べる形だが、**Watch Next そのものが Android 8.0 (API 26) からで、7.x では何も出せない**のは同じ。依存が1つ増える |
| **OS の `TvContract.WatchNextPrograms` を ContentResolver で直に** | API 26 から OS にある。書くのは十数列の ContentValues・読むのは自分の行 (TvProvider がパッケージで絞る) だけ。**依存が増えない** |

→ **OS の API を直に**。Android 7.x (minSdk 24・25) では何もしない。権限は要らない (自分の行だけ)。何を書く・直す・消すかは
素の関数にして単体テストで確かめ (`WatchNextTest`)、ContentResolver に書く所は薄くした。

**ポスターはアプリが取って `content://` で渡す** (`WatchNextPosters`、読むだけの ContentProvider)。denpa のポスターの URL を
そのまま渡すと、ログインが要る denpa (アクセストークンが要る) ではホームが読めず、家の LAN でもホームのアプリが素の HTTP を読むとは限らない。
ホームが読めるよう exported にしてあり、ほかのアプリからも「続きを視聴」に出ている録画のポスターは読める (出すのはそれだけ)。

### 再生中の表示と外からの操作: 入れない (OS の `android.media.session.MediaSession`)

2026-12-12 に決めた。録画の再生と追っかけ再生の間、番組名・長さ・位置を外 (Google Home・音声) に見せ、外からの再生・一時停止・シーク・チャプター送りを受ける (denpa-tv#171、[controls.md](controls.md#外からの操作))。

| 候補 | 見たところ |
| --- | --- |
| `androidx.media3:media3-session` (`MediaSession` に ExoPlayer を渡す) | 渡した ExoPlayer を外からの操作で直に動かす。録画の位置はプレーヤーの位置と違う (流してもらうときは `from` + プレーヤーの位置) し、シークはリクエストし直しになる。合わせるには `ForwardingPlayer` で位置とシークを差し替えることになり、依存も1つ増える |
| **OS の `android.media.session.MediaSession` を直に** | API 21 から OS にある。状態 (`PlaybackState`) と番組名・長さ (`MediaMetadata`) を自分で送り、操作は Callback で受ける。**依存が増えない** |

→ **OS の API を直に**。外からの操作は、リモコンのキーと同じ関数 (左右の 10 秒・決定・チャプター送り) へつなぐ。元の TS から流しているときのリクエストし直しと、
戻して観に行った CM を飛ばし返さない決まりをそのまま通すため。状態とできる操作の決め方は素の関数にして単体テストで確かめた (`data/MediaControl.kt`、`MediaControlTest`)。
Cast と Google Play 開発者サービスは入れない。

### データ放送: 入れない (OS の WebView で denpa のページを開く)

2026-11-22 に決めた。データ放送 (BML) は、ブラウザの denpa と同じエンジンを動かす denpa のページ (`/embed/data`) を、
OS の `android.webkit.WebView` で映像の上に透明に重ねて出す (`ui/DataBroadcast.kt`。約束は denpa の docs/api.md「データ放送のページ `/embed/data`」)。
映像はプレーヤー (Media3) のまま、ページが言う場所に縮める。

| 候補 | 見たところ |
| --- | --- |
| エンジンを Kotlin で作り直す | BML・ECMAScript のサブセット・カルーセルの組み立てを二重に持つことになる。ブラウザと動きがずれる |
| 映像も WebView に任せる | MPEG-2 を Media3 のデコーダで観られなくなり、ライブの遅れ・字幕・実況の作りを二重に持つ |
| `androidx.webkit` | WebView の新しい API (`WebViewCompat` の `addWebMessageListener` など) を古い端末でも呼べる。使うのはどれも API 23 からの OS の API (`createWebMessageChannel`・`postWebMessage`) で足り、依存が増える |
| **OS の WebView に denpa のページ** | エンジンは denpa と 1 つ。依存が増えない |

→ **OS の WebView**。決めたこと:

- **JavaScript と Kotlin の間は MessagePort 1 本** (`createWebMessageChannel` の片方を `postWebMessage` で、相手のオリジンを denpa にしてメインフレームへ渡す)。
  `addJavascriptInterface` は使わない。WebView の中では放送の文書と Hybridcast のアプリ (別のオリジンの iframe) が動くので、どのフレームからも Kotlin を呼べないようにする
- メインフレームが denpa のオリジンの外へ移る読み込みは断る (`shouldOverrideUrlLoading`)。ファイルと content:// は読ませない
- WebView は `Authorization` を付けられないので、アクセストークンと引き換えた Cookie (`POST api/device/web`) を `CookieManager` に入れる。WebView を作るたびに取り直す
- WebView はフォーカスを取らない。キーは映像が受けて、ARIB のキーコードに直してページへ渡す
- WebView を作るのは開いている・自動で受信している間だけ。メモリの少ない端末 (`isLowRamDevice`) は、自動で受信するのを既定でオフにする
  (繋いだときに数十 MB のモジュールが届き、WebView を裏で動かし続けるため)
- ライブのデータ (`GET api/services/<id>/data`) は 1 通ずつ、ページへ送り終えてから次を読む (メインスレッドのキューに溜め込まない)
- WebView の描く側が落ちても (`onRenderProcessGone`)、アプリは落とさずデータ放送だけやめる

### DI: 入れない (手で渡す)

| 候補 | バージョン | 見たところ |
| --- | --- | --- |
| Hilt | 2.60.1 | KSP とアノテーション処理が要り、ビルドが重くなる。画面が数枚のアプリには大きすぎる |
| Koin | 4.2.2 (2026-06) | 軽いが、実行時に解決するので間違いがビルドで見つからない |
| **手で渡す** | — | `DenpaApp` (Application) が HttpEngine・設定・デコーダの情報を、`Repository` が繋ぐ先ごとの API を持ち、画面に渡す |

→ **入れない**。持つものが数個しかなく、追いやすさを取った。

### コルーチン: kotlinx-coroutines-android

DataStore と通信の待ちに使う。AndroidX が既に依存しているので、バージョンを明示しているだけ。

### 字幕と放送の字: 丸ゴシックを APK に入れる ([danything/denpa-font](https://github.com/danything/denpa-font)、SIL OFL 1.1)

字幕の文字の配置は、ブラウザの denpa と同じ字 (Denpa Font。BIZ UDゴシックを丸めたもの。等幅で ARIB の外字を持つ)
で描かないと、ブラウザと字の幅や形が揃わない。**放送から来た字 (番組名・説明・局名・いまの番組) も同じ字で出す**
(番組表の記号 = 外字がテレビと同じく白黒で出る)。アプリのボタン・見出し・設定は端末の字のまま。

- 字は `ui/DenpaFont.kt` の1つだけ (`DenpaApp.denpaFont`)。字幕は `typeface` を、画面は `DenpaTheme` が渡す
  放送の字を `TextStyle.broadcast()` で当てる。太さは1つだけで、Typeface から作った字体は `fontWeight` を見ないので、
  太い番組名 (カード) は端末が太らせた字 (`Typeface.create(…, BOLD)`) にする。こちらの字と混ざる1行 (操作バーの「局名 画質」「番組名 あと 12 分」・「局 ・ 日時」の行) は、
  放送の字に `appendBroadcast` で印を付けて、描くときに字体を当てる (`TitleLines`)
- 放送の字 (画面のほう) は OpenType の `palt` を入れて組む (`BROADCAST_FEATURES`)。詰まるのは全角の英数字・記号 (U+FF01–FF5E) だけで、
  「ＮＨＫ総合１」「（再）」が間延びしない。字 (全角のまま) は替えない。**字幕には当てない** (ARIB が字の間と表示区画を決めている。
  字幕は `typeface` を Paint に渡して描き、`palt` を入れない)。読めずに端末の字で描くときも入れない (かなまで詰まる)

- **ビルドのときに取ってきて assets に入れる** (`app/build.gradle.kts` の `fetchCaptionFont`)。ttf は 4.2MB あるのでリポジトリには置かない。
  リリースの ttf をバージョン (タグ) で留めて取り、同じリリースの SHA256SUMS で照らす。バージョンは denpa の Dockerfile の `DENPA_FONT_VERSION` と揃え、
  Renovate が新しいリリースのタグを上げる (`renovate.json` の customManagers)
- APK には縮めずに入れる (`noCompress += "ttf"`)。`Typeface.createFromAsset` が APK の中をそのまま mmap し、展開した写しをメモリに持たない。
  読むのはアプリを開いたときに1度だけ、メインスレッドの外で。読み終えるまで・読めなければ (取ってこずにビルドしたもの) 端末の字で描く
- denpa の `api/font/denpa-font.woff2` からは取らない (配っているのはブラウザ向けの woff2 で、Android の Typeface は読めない)
- 許諾は SIL OFL 1.1 (元の BIZ UDゴシック (モリサワ) と同じ。原文は denpa-font の README)。
  字幕・データ放送・番組表で使う字 (denpa の字の表から作る) に絞ってある

### ライセンスの表示: 入れない (assets の一覧と全文を自分で出す)

2026-10-25 に足した。Apache License 2.0 (AndroidX・Kotlin・kotlinx・Guava・Okio・JSpecify・JetBrains の注釈・Material のアイコン)、
MIT (QR Code generator)、SIL OFL 1.1 (Denpa Font) は、配る写しにライセンスの全文 (と著作権表示) を付ける決まりなので、
アプリの **設定 → ライセンス** で読めるようにした (`ui/LicensesScreen.kt`)。いちばん上はこのアプリ (AGPL-3.0 とソースコードの置き場)。

| 候補 | 見たところ |
| --- | --- |
| `com.google.android.gms:play-services-oss-licenses` | Play 開発者サービスの依存と Gradle の plugin が増える。Fire TV には Play 開発者サービスが無い |
| AboutLibraries | Gradle の plugin とライブラリ (Compose の画面) が増える。TV のフォーカスの見せ方はアプリのものに揃わない |
| **assets に一覧と全文を置いて自分で出す** | 依存が増えない。画面は設定と同じ幅いっぱいのボタン (`WideButton`) で、全文は上下キーで 1 画面ずつ送る |

- 一覧は `app/src/main/assets/licenses/licenses.json`。もの (`components`) ごとに名前・ライセンスの ID (SPDX)・全文のファイル
  (同じ所)・あれば NOTICE (`notice`)・Maven のグループ (`groups`) を書く。Apache License 2.0 の全文は1つを使い回す。
  MIT と OFL は著作権表示の入った全文を置く (MIT は同梱したソースの頭の表示のまま、OFL は denpa-font の LICENSE のまま)。
  このアプリの AGPL はリポジトリの頭の `LICENSE` をビルドのときに写す (`copyAppLicense`)。
  いま入っている依存には NOTICE を付けているものが無い (jar・aar の中を見た) ので、`notice` はまだどれにも無い
- **`./gradlew checkLicenses`** (`app/build.gradle.kts`。CI の build の列と `check` で走る) が、リリースの APK に入る依存
  (推移的なものも) の Maven のグループを集め、一覧の `groups` と突き合わせる。`androidx.*` は前方一致、ほかは完全一致。
  一覧に無いグループがあれば止まる (依存を足したら、ライセンスを確かめて `components` に足す)。どの依存にも当たらない `groups` も止まる (外した依存の書き残し)
- 依存ではないもの (同梱したソース・ビルドのときに取ってくる字・アイコン) は `groups` を持たず、突き合わせの外。足したら手で載せる
- 一覧の形と全文のファイルがあるかは単体テスト (`LicensesTest`) が見る

## まとめ: AndroidX / Kotlin の外から入れているもの

なし。kotlinx.serialization と kotlinx.coroutines は Kotlin 公式 (JetBrains) のライブラリで、
Navigation 3 と DataStore が既に使っている。QR の符号化だけはソースを、字幕と放送の字はフォントを同梱している (上の「QR コード」「字幕と放送の字」)。

## テストだけで使うもの

- JUnit 4.13.2 — Android のローカルテストの標準
- kotlinx-coroutines-test — `runTest`
- 偽の denpa は JDK の `com.sun.net.httpserver.HttpServer` (依存を足さない)

### エミュレータで動かすテスト (`smoke/`)

**R8 で縮めた APK を古い Android で動かしたときだけ**出る落ち方 (Android TV 12 で再生を始めた瞬間の `HttpEngine` の NoClassDefFoundError、#24) は、
debug の APK の単体テストでは見つからない。そこで release と同じ縮め方の APK を、CI で API 24・28・31・34・36 の Android TV のエミュレータに入れて
ライブと録画を映す (`.github/workflows/ci.yml` の `emulator`)。

| 決めたこと | 理由 |
| --- | --- |
| **縮めた APK は `minified` の build type** (`initWith(release)`、署名だけ debug の鍵) | Macrobenchmark の `benchmark` と同じ作り。release の鍵は CI のシークレットにしか無く、PR では使えない。R8 の設定は release そのまま |
| **テストはアプリと別の APK・別のプロセス** (`com.android.test` の self-instrumenting。これも Macrobenchmark と同じ) | アプリの `androidTest` は縮めたアプリと同じプロセスで動き、テストが使うクラス (Kotlin の標準ライブラリ・`androidx.tracing`) を R8 が消してしまう (試したら `ClassNotFoundException: androidx.tracing.Trace` で起き上がらなかった)。アプリに keep を足すと縮め方が release とずれる。外から触れば縮め方はそのままで、アプリが落ちてもテストは生き残り、落ちた記録 (logcat の crash) を失敗の文に入れられる |
| **アプリのクラスには触らない** | 縮めると名前が変わり、使わないものは消える。触るのは Android の API だけ: 起動とリンク (`denpa://…`) は Intent、見るのは画面の文字 (アクセシビリティツリー) とスクリーンショット (`UiAutomation.takeScreenshot`)、キーは `UiAutomation`。繋ぐ先も DataStore に直に書けない (別のプロセスで、アプリは debuggable でない) ので、繋ぐ画面の欄に URL を入れて「接続」を押す |
| **映像が出たかはスクリーンショットの色で見る** | 偽の映像は地を1色にしてあり (`scripts/smoke-media.sh`)、画面を撮ってその色の点が 3 割を超えたら出ている。Player の状態は外から読めない |
| **偽の denpa はテストのプロセスで 127.0.0.1 に立てる** (`java.net.ServerSocket` で HTTP/1.1 を数十行) | Android には `com.sun.net.httpserver` が無い。MockWebServer (OkHttp) は Range・SSE を出し分けるのに Dispatcher を書くことになり、手で書くのと手間が変わらないので足さない |
| **映像は H.264 だけ** (fragmented MP4 と Matroska、合わせて約 100 KB をリポジトリに置く) | Android TV のエミュレータは MPEG-2 のデコーダを有効にしていない (`c2.android.mpeg2.decoder` は `domain="tv"` で、エミュレータでは使えない)。元の TS (MPEG-2) の再生は確かめられない |

入れたもの (テストの APK だけ。アプリには入らない):

- **`androidx.test:runner` 1.7.0** — `AndroidJUnitRunner` (端末で JUnit 4 を走らせる標準)。`InstrumentationRegistry` (`androidx.test:monitor`) もこれが引く
- **JUnit 4.13.2** — 単体テストと同じ

入れなかったもの: `androidx.test.ext:junit` (`@RunWith(AndroidJUnit4::class)` は無くても `AndroidJUnitRunner` が JUnit 4 のクラスを走らせる)・
`androidx.test:core` (`ActivityScenario` は同じプロセスのアプリにしか使えない)・UiAutomator (要るのは文字を探す・押す・キーを送るだけで、
OS の `UiAutomation` で足りる)・Compose の `ui-test` (縮めたアプリの Compose には外から繋げない)
