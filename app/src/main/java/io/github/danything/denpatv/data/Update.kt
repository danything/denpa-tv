package io.github.danything.denpatv.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest

/**
 * アプリの中から新しいバージョンに上げる。**scripts/install.sh と同じ選び方・確かめ方**: GitHub のリリース (プレリリースも含む) の
 * `denpa-tv-<バージョン>.apk` を取り、同じリリースの `SHA256SUMS` とハッシュが合わなければ (無ければ) 入れない。
 * Android の部分 (PackageInstaller・覚えておくところ) は `Updater`
 */

/** バージョン (semver)。`v0.4.0`・`0.4.0-rc.1` を読む。比べ方は semver の決まりどおり (プレリリースは同じ数字の正式リリースより前) */
data class Version(val major: Int, val minor: Int, val patch: Int, val pre: List<String> = emptyList()) : Comparable<Version> {
    override fun compareTo(other: Version): Int {
        compareValues(major, other.major).let { if (it != 0) return it }
        compareValues(minor, other.minor).let { if (it != 0) return it }
        compareValues(patch, other.patch).let { if (it != 0) return it }
        // プレリリースの印が無いほうが新しい
        if (pre.isEmpty() || other.pre.isEmpty()) return compareValues(other.pre.size.coerceAtMost(1), pre.size.coerceAtMost(1))
        for (i in 0 until minOf(pre.size, other.pre.size)) {
            val a = pre[i]
            val b = other.pre[i]
            val an = a.toLongOrNull()
            val bn = b.toLongOrNull()
            val c = when {
                an != null && bn != null -> compareValues(an, bn)
                // 数だけの印は文字の印より前
                an != null -> -1
                bn != null -> 1
                else -> a.compareTo(b)
            }
            if (c != 0) return c
        }
        return compareValues(pre.size, other.pre.size)
    }

    override fun toString() = "$major.$minor.$patch" + if (pre.isEmpty()) "" else "-" + pre.joinToString(".")

    companion object {
        private val PATTERN = Regex("""v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?""")

        fun parse(text: String): Version? {
            val m = PATTERN.matchEntire(text.trim()) ?: return null
            val (major, minor, patch, pre) = m.destructured
            return Version(
                major.toIntOrNull() ?: return null,
                minor.toIntOrNull() ?: return null,
                patch.toIntOrNull() ?: return null,
                if (pre.isEmpty()) emptyList() else pre.split('.'),
            )
        }
    }
}

/** 手元でビルドしたもの (`0.0.0-dev`)。リリースの鍵と署名が違うので上げない */
fun isDevBuild(versionName: String): Boolean = Version.parse(versionName)?.let { it.major == 0 && it.minor == 0 && it.patch == 0 } ?: true

/** `sha256sum` の出力 (`<hash>  <name>`、バイナリ扱いなら `<hash> *<name>`) を名前 → ハッシュ (小文字) に */
fun parseSha256Sums(text: String): Map<String, String> = text.lineSequence().mapNotNull { line ->
    val m = SUM_LINE.matchEntire(line.trim()) ?: return@mapNotNull null
    m.groupValues[2] to m.groupValues[1].lowercase()
}.toMap()

private val SUM_LINE = Regex("""([0-9A-Fa-f]{64}) [ *](.+)""")

@Serializable
data class GitHubRelease(
    @SerialName("tag_name") val tagName: String,
    val draft: Boolean = false,
    val assets: List<GitHubAsset> = emptyList(),
)

@Serializable
data class GitHubAsset(
    val name: String,
    @SerialName("browser_download_url") val url: String,
    val size: Long = 0,
)

/** 上げる先。覚えておいて、次に開いたときも (確かめ直す前でも) 通知を出す */
@Serializable
data class Update(
    val version: String,
    val apkName: String,
    val apkUrl: String,
    val sumsUrl: String?,
    val size: Long = 0,
) {
    val label: String get() = "v$version"
}

/**
 * リリースの中から、**いまより新しい中でいちばん新しいバージョン** を選ぶ。プレリリースも含む (install.sh と同じ)。
 * `-debug` の APK (鍵が無いときに debug の署名で出したもの) は上書きできないので選ばない。新しいものが無ければ null
 */
fun selectUpdate(releases: List<GitHubRelease>, current: Version): Update? = releases.asSequence()
    .filter { !it.draft }
    .mapNotNull { release ->
        val version = Version.parse(release.tagName) ?: return@mapNotNull null
        val apk = release.assets.firstOrNull { it.name == "denpa-tv-$version.apk" }
            ?: release.assets.firstOrNull { it.name.endsWith(".apk") && !it.name.endsWith("-debug.apk") }
            ?: return@mapNotNull null
        val sums = release.assets.firstOrNull { it.name == "SHA256SUMS" }
        version to Update(version.toString(), apk.name, apk.url, sums?.url, apk.size)
    }
    .filter { (version, _) -> version > current }
    .maxByOrNull { (version, _) -> version }
    ?.second

/** 入れずに断る (ハッシュが合わない・無い)。1行で出す */
open class UpdateRejected(message: String) : IOException(message)

/** 取ってきた APK のハッシュが SHA256SUMS と合わない (消してある。次に確かめたときに取り直す) */
class HashMismatch(message: String) : UpdateRejected(message)

/** ファイルの SHA-256 (小文字の16進) */
private fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().toHex()
}

private fun ByteArray.toHex() = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

/**
 * 新しいバージョンが見えたときにどうするか。**確かめた APK が手元にあればそれを使う** (取り直さない)。
 * 無ければ裏で取ってくる。ただし SHA256SUMS の無いリリースは取っても入れられないので、通知だけ出す
 * (押すと断る文が出る)。裏で何度も取れないときも通知だけ出し、押したら取ってくる。
 * `fresh` は GitHub をいま引いた (開いたときの 12 時間ごと・設定の「バージョン」を押した) とき。そのときは数えずにもう一度取りに行く
 */
enum class Prefetch { Reuse, Download, Offer }

fun prefetchPlan(cached: Boolean, hasSums: Boolean, failures: Int, fresh: Boolean): Prefetch = when {
    cached -> Prefetch.Reuse
    !hasSums -> Prefetch.Offer
    fresh || failures < MAX_SILENT_FAILURES -> Prefetch.Download
    else -> Prefetch.Offer
}

/**
 * 裏で取れなかったあと、通知 (「アップデート (v0.4.0)」、押すと取ってくる) を出すか。
 * 黙っているのは、開いたときの裏の取り込みが続けて [MAX_SILENT_FAILURES] 回より少なく失敗したときだけ
 * (次に確かめたときに取り直す)。設定で「確かめる」を押したときは、見ているので出す
 */
fun offerAfterFailure(failures: Int, manual: Boolean): Boolean = manual || failures >= MAX_SILENT_FAILURES

const val MAX_SILENT_FAILURES = 3

/**
 * 押して「不明なアプリのインストール」の許可の画面へ送った。**許可して戻ったら、もう一度押さなくても続けて入れる。**
 * テレビによっては許可の画面にいる間・許可したときにアプリが閉じられ、戻ると開き直しになるので、覚えておく (Settings)。
 * 古いリクエスト (許可せずに戻って、ずっと後に開いた) では勝手に入れ始めない
 */
data class InstallRequest(val version: String, val at: Long) {
    /** リクエストしてから間もない (時計が戻ったときは古いとみなす) */
    fun fresh(now: Long): Boolean = now - at in 0..INSTALL_REQUEST_TTL_MS
}

const val INSTALL_REQUEST_TTL_MS = 30 * 60 * 1000L

/**
 * 確かめた APK をバージョンごとに置くところ (`<root>/<バージョン>/<APK>`)。APK の隣に、照らした SHA256SUMS の行 (`<APK>.sha256`) と
 * 裏で取れなかった回数 (`failures`) を置く。開き直したときは隣の行とハッシュを計り直して照らし、合えば取り直さない
 */
class ApkCache(private val root: File) {
    fun dir(update: Update) = File(root, update.version)

    /** 確かめた APK。無い・途中まで・合わない (中身が変わった) ときは null (合わないものは消す) */
    fun verified(update: Update): File? {
        val dir = dir(update)
        val apk = File(dir, update.apkName)
        val sum = File(dir, sumName(update.apkName))
        if (!apk.isFile || !sum.isFile) return null
        val expected = parseSha256Sums(sum.readText())[update.apkName]
        if (expected != null && sha256Hex(apk) == expected) return apk
        apk.delete()
        sum.delete()
        return null
    }

    /** `keep` のバージョンのほかは捨てる (古いバージョン・入れ終えたバージョン・もっと新しいバージョンが出て要らなくなったバージョン)。null なら全部 */
    fun prune(keep: Update?) {
        root.listFiles()?.forEach { if (keep == null || it.name != keep.version) it.deleteRecursively() }
    }

    fun failures(update: Update): Int =
        File(dir(update), FAILURES).takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: 0

    /** 裏で取れなかった。数えた回数を返す */
    fun recordFailure(update: Update): Int {
        val count = failures(update) + 1
        dir(update).mkdirs()
        File(dir(update), FAILURES).writeText(count.toString())
        return count
    }

    fun clearFailures(update: Update) {
        File(dir(update), FAILURES).delete()
    }

    companion object {
        private const val FAILURES = "failures"

        fun sumName(apkName: String) = "$apkName.sha256"
    }
}

/**
 * GitHub のリリースを引き、APK を取ってくる。`api` は `BuildConfig.UPDATE_API` (debug では差し替えられる)・手元のテストの偽物
 */
class UpdateSource(private val api: String) {
    /** いちばん新しいバージョンの候補 (プレリリースも含めて新しい順に何本か)。並びは作った順なので、バージョンで選び直す */
    fun releases(): List<GitHubRelease> {
        val url = URI("$api/releases?per_page=$RELEASES")
        val res = Http.request(url, headers = GITHUB_HEADERS)
        if (!res.ok) throw IOException("${res.code} $url")
        return lenientJson.decodeFromString(ListSerializer(GitHubRelease.serializer()), res.text())
    }

    /**
     * APK を `dir` に取ってきて、SHA256SUMS と照らす。合わなければ (無ければ) 消して `UpdateRejected`。
     * 合えば隣に照らした行 (`<APK>.sha256`) を置く (`ApkCache.verified` が開き直したときに照らし直す)。
     * 途中は `<APK>.part` に書くので、落ちても半端な APK は残らない。`progress` は 0..100 (大きさが分からなければ呼ばない)
     */
    fun download(update: Update, dir: File, progress: (Int) -> Unit): File {
        // 先にハッシュを取る (無いリリースのために大きな APK を落とさない)
        val sumsUrl = update.sumsUrl ?: throw UpdateRejected("リリースに SHA256SUMS がありません")
        val sums = Http.request(URI(sumsUrl), headers = DOWNLOAD_HEADERS)
        if (!sums.ok) throw IOException("SHA256SUMS を取得できません (${sums.code})")
        val expected = parseSha256Sums(sums.text())[update.apkName]
            ?: throw UpdateRejected("SHA256SUMS に ${update.apkName} がありません")

        dir.mkdirs()
        val file = File(dir, update.apkName)
        val sum = File(dir, ApkCache.sumName(update.apkName))
        val part = File(dir, "${update.apkName}.part")
        sum.delete()
        file.delete()
        val digest = MessageDigest.getInstance("SHA-256")
        val connection = Http.connection(URI(update.apkUrl), headers = DOWNLOAD_HEADERS)
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("APK を取得できません ($code)")
            val total = connection.contentLengthLong.takeIf { it > 0 } ?: update.size
            connection.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        done += n
                        if (total > 0) {
                            val percent = (done * 100 / total).toInt().coerceIn(0, 100)
                            if (percent != last) progress(percent).also { last = percent }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            part.delete()
            throw e
        } finally {
            connection.disconnect()
        }
        val actual = digest.digest().toHex()
        if (actual != expected) {
            part.delete()
            throw HashMismatch("APK のハッシュが一致しません")
        }
        if (!part.renameTo(file)) {
            part.delete()
            throw IOException("APK を保存できません")
        }
        sum.writeText("$expected  ${update.apkName}\n")
        return file
    }

    private companion object {
        const val RELEASES = 10
        val GITHUB_HEADERS = mapOf("Accept" to "application/vnd.github+json", "User-Agent" to "denpa-tv")
        val DOWNLOAD_HEADERS = mapOf("User-Agent" to "denpa-tv")
    }
}
