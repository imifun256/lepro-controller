# Lepro Controller

**日本語** | [English](README.en.md)

[![CI](https://github.com/imifun256/lepro-controller/actions/workflows/ci.yml/badge.svg)](https://github.com/imifun256/lepro-controller/actions/workflows/ci.yml)
[![Latest release](https://img.shields.io/github/v/release/imifun256/lepro-controller)](https://github.com/imifun256/lepro-controller/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

Unofficial Android client for Lepro smart bulbs: login, control,
animations, and BLE Wi-Fi pairing — no official app needed.

Leproスマート電球（B1など）用の**非公式**Androidクライアントです。
公式「Lepro」アプリの代わりに、ログイン・点灯操作・アニメーション・
Wi-Fiペアリングをこのアプリだけで行えます。

> ⚠️ 非公式アプリです。Lepro社とは関係ありません。自己責任で使ってください。

## 機能

- ログイン（リージョン自動判定／手動選択、認証情報はAndroidKeyStoreで暗号化保存、自動ログイン）
- オン／オフ、明るさ、色（スウォッチ＋色相／彩度スライダー）、白色2700〜6500K
- MQTTでリアルタイム状態表示。未接続の間は全画面ローディング表示
- アニメーションエディタ（ステップ：色・明るさ・秒数・フェード／切替、ループ、速度、更新回数、保存／読み込み）
- プリセット：呼吸（水色）／虹色サイクル／夕焼け／キャンドル
  - アニメーションはフォアグラウンドサービスで実行（画面OFFでも継続、通知から停止可、最大5回/秒）
  - 色はHSV補間＋固定レートのタイムライン計算で滑らかに遷移
- **Wi-Fi設定（ペアリング）**：BLEスキャンでペアリング中の電球を見つけ、
  SSID／パスワードを送ってアカウントに登録まで行う（新方式の電球のみ。後述）

## インストール（Obtainium / ObtainX）

<a href="https://apps.obtainium.imranr.dev/redirect.html?r=obtainium://add/https://github.com/imifun256/lepro-controller"><img src="docs/badge_obtainium.png" alt="Get it on Obtainium" width="161"></a>

スマホで上のバッジをタップすると、Obtainiumの「アプリを追加」にこのリポジトリが入力された状態で開きます（ObtainXでも同じURLを手動追加できます）。

1. [ObtainX](https://github.com/bikram-agarwal/ObtainX)（またはObtainium）をインストール
2. 「アプリを追加」でこのリポジトリのURLを入力：
   `https://github.com/imifun256/lepro-controller`
3. Releasesの最新版APKが検出されるのでインストール。以後はObtainXが更新を通知します

手動の場合は [Releases](https://github.com/imifun256/lepro-controller/releases)
から `lepro-controller-vX.Y.apk` をダウンロードして開いてください。

## 注意

- **Leproは1アカウント1セッション**です。公式アプリ／Web版と同じアカウントで
  ログインすると互いにログアウトし合います。2つ目のアカウントを作って
  デバイスを共有し、このアプリではそちらでログインするのがおすすめです。
- 通信はLeproクラウド経由（REST＋MQTT）です。インターネット接続が必要です。
  スマホと電球が同じWi-Fiにいる必要はありません（ペアリング時を除く）。

## Wi-Fi設定（ペアリング）の使い方

1. 電球をペアリングモードにする：壁スイッチを約2秒間隔でOFF→ONを4回。
   青く点滅したらペアリングモードです。
   - ⚠️ リセットすると現在のWi-Fi設定が消えます。設定し直す準備ができてから行ってください。
2. アプリの「📶 Wi-Fi設定」→「ペアリング中の電球をスキャン」
   （Bluetooth権限の許可が必要）
3. 見つかった電球を選び、2.4GHz帯Wi-FiのSSIDとパスワードを入力
   （電球は2.4GHzのみ対応。SSIDは現在の接続先が自動入力されます）
4. 「この電球にWi-Fiを設定する」→ 接続完了まで自動で進みます

対応範囲：Wi-Fi+Bluetooth両対応の新方式電球（広告versionCode > 1）。
旧方式（versionCode = 1）の電球は未対応で、その旨が画面に表示されます。

⚠️ **リセット状態はタイムアウトで元に戻ります。** 青く点滅したら、
時間を置かずにすぐスキャン→設定してください。

## 対応デバイス

| モデル | 操作 | ペアリング | 備考 |
|---|---|---|---|
| B1（pid=49, v2） | ✅ 実機確認 | ✅ 実機確認（2026-12-16） | 開発者の電球 |
| その他の新方式（v>1） | 未確認 | 未確認 | 動いたら[報告](https://github.com/imifun256/lepro-controller/issues/new?template=device_report.md)歓迎 |
| 旧方式（v=1） | クラウド操作のみ可の可能性 | ❌ 未対応 | LampUX系は対象外 |

## プライバシー

- 認証情報は端末内のみにAndroidKeyStoreで暗号化保存。開発者サーバーへの送信なし
- アナリティクス／トラッキングなし。通信先はLeproクラウドのみ
- スクリーンショットは現在未掲載（メールアドレス等が写るため）。用意できたら追加予定

## ビルド

正直な前提：**このリポジトリだけでは、実際に電球へ繋がるAPKは作れません。**
MQTT接続に公式アプリ由来のクライアント鍵
（`app/src/main/assets/mqtt_client_key.pem`）が必要で、再配布できないため
リポジトリに含めていないからです。鍵を自分で用意できる場合のみ動作します。
ユニットテスト（プロトコル／ペアリングのバイト一致ベクタ）は鍵なしで実行でき、
CIでも回しています。

- ユニットテスト：`./gradlew testDebugUnitTest`（要Android SDK）
- APK（通常環境）：`./gradlew assembleRelease`
  （`local.properties` に `sdk.dir`、鍵アセット配置、自分の署名鍵
  `keystore/keystore.properties` に `storePassword` / `keyPassword` / `keyAlias`）
- 公式リリースAPKは開発環境の都合で `./build-manual.sh`
  （kotlinc + aapt2 + d8 + apksigner）でビルドしています

### リリース手順（メンテナ向け）

1. `app/build.gradle` と `build-manual.sh` の versionCode / versionName を上げる
2. `./build-manual.sh` でビルド・署名（同じ鍵を使うこと。鍵を失うと
   アップデートインストールができなくなります）
3. `gh release create vX.Y build/manual/lepro-controller.apk`（資産名は
   `lepro-controller-vX.Y.apk` にリネーム）

## プロトコルについて

クラウド／MQTTプロトコルはMITライセンスの
[Wheemer/lepro-cloud](https://github.com/Wheemer/lepro-cloud) の解析を参考にしています
（`LICENSE.lepro-cloud` 参照）。BLEプロビジョニングは公式アプリの解析に基づく
自前実装です。

## ライセンス

MIT License（`LICENSE`）。第三者コンポーネントは `NOTICE.md` 参照。

変更履歴は `CHANGELOG.md`、脆弱性報告は `SECURITY.md` を参照してください。
