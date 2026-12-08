# 貢献の手引き

興味を持ってくれてありがとうございます。denpa TV は [denpa](https://github.com/danything/denpa) を
テレビで観るためのアプリです。画面の作りは ブラウザの denpaに合わせています
(よく使うものが先、押せばその場で再生、詳しいことは畳む、視聴の好みは再生画面で決めて端末ごとに覚える)。

## Issue

- **バグ報告**は再現手順とログを添えてください。テレビの機種・Android のバージョン・
  denpa TV と denpa のバージョンが分かると早く辿れます。
  落ちるときは PC から `adb logcat -b crash` を取ってもらえると、ほぼ一発で原因が分かります
  (下のバグ報告のひな形に手順があります)。
- **サーバ側 (denpa) の不具合**は [denpa の Issue](https://github.com/danything/denpa/issues) へ。
  迷ったらこちらで構いません。
- **機能要望**は「何がしたいか」から書いてください。実装方法の提案より、
  困りごとのほうが議論しやすいです。

## Pull Request

1. 方針に合わないものを作り込む前に、まず Issue で相談してもらえると
   無駄がありません。
2. `./gradlew testDebugUnitTest lintDebug assembleDebug` が通ることを確かめてください
   (lint は指摘 0 のまま)。CI では Android TV のエミュレータ (いくつかのバージョン) でも起動して試します。
3. **ライブラリは増やさない方向**です。足すなら理由と、比べたものを
   [docs/libraries.md](../docs/libraries.md) に書いてください。
4. コードのコメント・コミットメッセージは日本語で、**なぜそうしたか**を
   書く流儀に合わせてください (既存コードを見れば雰囲気が分かります)。
5. リモコンだけで操作できること (十字キーと決定、長押し) を崩さないでください。
   メニューキーやチャンネルキーの無いリモコンが多いです。

マージした PR を書いてくれた人は、README の「謝辞」に名前を載せます。

## 開発環境

JDK 17 以上と Android SDK があれば、`./gradlew assembleDebug` で組めます。
Android TV のエミュレータ (または実機に adb で) 入れて、手元の denpa に繋いで試せます。
詳しくは [docs/development.md](../docs/development.md) へ。
