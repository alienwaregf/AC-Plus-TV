<div align="center">

<img src="screenshot/app_icon.png" width="96" alt="AC+ TV Launcher アイコン">

# AC+ TV Launcher

[简体中文](README.md) · [繁體中文](README.zh-TW.md) · [English](README.en.md) · **日本語** · [한국어](README.ko.md) · [العربية](README.ar.md)

**Aerial + CleanYourTV。2 つを 1 つに、一度で完結。**

テレビをつければ見たいものがすぐそこに。不要なシステムアプリもテレビ上でそのまま軽量化。<br>
広告なし・おすすめフィードなし。シネフィル予告編自動再生、Top Shelf 大カード、天気予報、システム軽量化を内蔵。

</div>

> [!IMPORTANT]
> **無料オープンソース · 個人・家庭での非商用利用限定**：作者の書面許可なく APK の転売、営利再配布、商用機器へのプリインストール販売等を行うことを固く禁じます。詳細は [ライセンスおよび商用利用禁止について](#ライセンスおよび商用利用禁止について) をご確認ください。

<div align="center">

[4 つのオリジナル機能](#4-つのオリジナル機能) · [比較](#比較) · [インストール](#インストール) · [コミュニティ](#コミュニティと支援-) · [謝辞](#謝辞)

<a href="https://acplus-tv.github.io"><img alt="公式サイト" src="https://img.shields.io/badge/Website-2997ff?style=for-the-badge&logo=safari&logoColor=white"></a>
<a href="https://github.com/alienwaregf/AC-Plus-TV/releases/latest"><img alt="APK ダウンロード" src="https://img.shields.io/badge/Download%20APK-34a853?style=for-the-badge&logo=android&logoColor=white"></a>
<a href="https://t.me/AC_Plus_TV"><img alt="Telegram グループ" src="https://img.shields.io/badge/Telegram-Join%20Group-2AABEE?style=for-the-badge&logo=telegram&logoColor=white"></a>
<a href="#インストール"><img alt="インストール" src="https://img.shields.io/badge/Install-d97757?style=for-the-badge&logo=gnubash&logoColor=white"></a>

<a href="https://github.com/alienwaregf/AC-Plus-TV/releases/latest"><img alt="Release" src="https://img.shields.io/github/v/release/alienwaregf/AC-Plus-TV?style=flat-square&label=Release&color=2997ff"></a>
<img alt="Package com.acplus.tv" src="https://img.shields.io/badge/Package-com.acplus.tv-555555?style=flat-square">
<img alt="Android TV 5.0+" src="https://img.shields.io/badge/Android%20TV-5.0%2B-3ddc84?style=flat-square&logo=android&logoColor=white">
<a href="#謝辞"><img alt="Credits Aerial & CleanYourTV" src="https://img.shields.io/badge/Credits-Aerial%20%C2%B7%20CleanYourTV-555555?style=flat-square"></a>
<a href="#ライセンスおよび商用利用禁止について"><img alt="非商用利用限定" src="https://img.shields.io/badge/License-Non--Commercial-d93025?style=flat-square"></a>

![AC+ TV Launcher ホーム画面：YouTube Top Shelf カード](screenshot/TopShelf_YouTube_115XR90M2.png)

*テレビをつけるとこの画面：上に YouTube 登録チャンネルカード、下にすりガラスの Dock*

</div>

---

## 「AC+」の由来

- **A** = **[Aerial](https://github.com/pengchujin/aerial-tv)**：Apple TV 風のクリーンな Android TV ランチャー基盤
- **C** = **[CleanYourTV](https://github.com/Gathin23/cleanyourtv)**：機種別プリインストール整理リストをランチャー内に統合
- **+** = **独自機能**：シネフィル予告編自動再生、Top Shelf カード、全画面天気、テレビ上で完結するシステム軽量化

---

## 4 つのオリジナル機能

いずれもオリジナルの Aerial や CleanYourTV にはない、AC+ TV Launcher 独自の機能です。

### 1. 🎬 シネフィル：人気映画・ドラマ＆予告編の自動再生

本日のトレンド映画・ドラマの高解像度スチールを全画面スライド表示し、ホーム画面を離れることなく字幕付き予告編を自動再生します。TMDB / IMDb / Rotten Tomatoes の評価や配信サービスも表示し、OK キーで YouTube のフル予告編へ移動可能。ポスタータイル型スクリーンセーバーにも対応しています。

| ![シネフィル壁紙](screenshot/%E8%B5%84%E6%B7%B1%E5%BD%B1%E8%BF%B7%E5%A3%81%E7%BA%B8_115XR90M2.png) | ![シネフィル予告編再生中](screenshot/%E8%B5%84%E6%B7%B1%E5%BD%B1%E8%BF%B7%E5%A3%81%E6%A1%8C-%E6%92%AD%E6%94%BE%E4%B8%AD_115XR90M2.png) | ![シネフィルスクリーンセーバー](screenshot/%E8%B5%84%E6%B7%B1%E5%BD%B1%E8%BF%B7%E5%B1%8F%E4%BF%9D_115XR90M2.png) |
| :---: | :---: | :---: |
| ホーム画面：Dock とステータス表示付き | ホーム画面：予告編自動再生中 | スクリーンセーバー：全画面スライド |

> スマホ設定ページで TMDB API Key を入力すると有効になります。表示言語や予告編字幕はテレビのシステム言語に自動追従します。

### 2. 🍎 Top Shelf：アプリを開く前にコンテンツを一覧

Apple TV のように、最上段のアプリにフォーカスすると Dock の上にコンテンツカードを展開します：

- **YouTube 登録チャンネル**：登録チャンネルやキーワードの最新動画を一覧し、OK で直接再生
- **Bilibili / Huya / AfuseKtV**：人気動画、ライブ配信、メディアライブラリのポスターをホーム画面に表示
- **自由なカスタマイズ**：スマホからフォーカス背景、アプリアイコン、天気タイルを自由にカスタマイズ可能

| ![YouTube Top Shelf](screenshot/TopShelf_YouTube_115XR90M2.png) | ![Bilibili Top Shelf](screenshot/TopShelf_%E4%BA%91%E8%A7%86%E5%90%AC%E5%B0%8F%E7%94%B5%E8%A7%86_115XR90M2.png) |
| :---: | :---: |
| YouTube 登録チャンネル | Bilibili トレンド |
| ![MyBV Top Shelf](screenshot/TopShelf-MyBV_115XR90M2.png) | ![Huya Top Shelf](screenshot/TopShelf_%E4%BA%91%E8%A7%86%E5%90%AC%E8%99%8E%E7%94%B5%E7%AB%9E_115XR90M2.png) |
| MyBV | Huya ライブ |
| ![AfuseKtV Top Shelf 1](screenshot/TopShelf_AfuseKtV-1_115XR90M2.png) | ![AfuseKtV Top Shelf 2](screenshot/TopShelf_AfuseKtV-2_115XR90M2.png) |
| AfuseKtV 1 | AfuseKtV 2 |
| ![BrowseHere Top Shelf](screenshot/TopShelf_BrowseHere_115XR90M2.png) | ![ポスターウォール](screenshot/%E6%B5%B7%E6%8A%A5%E5%A2%99%E5%B1%8F%E4%BF%9D_115XR90M2.png) |
| BrowseHere | ポスターウォール |

### 3. 🌦️ 天気：ステータス表示＋全画面予報

右上に現在時刻と天気をすっきり表示。内蔵の天気タイルを開くと、ダーク基調の全画面予報（現在気温・体感温度・空気質 AQI・警報・時間別＆7 日間予報・日の出/日の入り・生活指数）を表示します。

![天気 Top Shelf](screenshot/TopShelf_%E5%A4%A9%E6%B0%94_115XR90M2.png)

<p align="center"><em>天気 Top Shelf：上に 7 日間予報、下に AQI バーを表示</em></p>

### 4. 🧹 システム軽量化：テレビ上でワンクリック整理

PC やターミナル不要。テレビのリモコンだけで不要なシステムアプリを安全に整理できます。テレビ機種に合わせた推奨リストを自動取得し、一括無効化・個別切替・ワンクリック復元に対応（アンインストールではなく無効化のため安全）。

![システム軽量化画面](screenshot/%E7%B3%BB%E7%BB%9F%E7%98%A6%E8%BA%AB%E9%A1%B5_115XR90M2.png)

<p align="center"><em>機種別リスト自動マッチ：一括無効化・個別オンオフ・いつでも復元可能</em></p>

---

## その他の特徴

- **🛍️ 内蔵アプリストア**：Emotn Store / Open Shelf / Aptoide TV の公式直リンクと自動更新確認に対応
- **📡 入力ソースのライブプレビュー**：最上段の HDMI / テレビ放送タイルにフォーカスするだけで全画面プレビュー
- **📱 スマホ Web 設定**：同じ Wi-Fi から `http://<テレビIP>:8799` を開き、並び替え・アイコン変更・API Key 入力・Android 11+ ワイヤレスデバッグペアリングが可能
- **📦 2 種類の APK＋アプリ内 OTA 更新**：通常版（Standard）とホーム権限制限ファームウェア向け（NoHome Guard）を提供
- **🖼️ 空撮壁紙＆ポスタータイルスクリーンセーバー**：Apple TV 風の空撮映像（1080p / 4K / 4K Dolby Vision）、マイ動画、シネフィル、macOS 風ポスタータイルに対応
- **📺 多機種対応**：Sony / Xiaomi / TCL / Hisense / Philips / XGIMI など多数の機種に継続対応

---

## 比較

| ![標準ホーム](screenshot/%E8%87%AA%E5%B8%A6%E6%A1%8C%E9%9D%A2_115XR90M2.png) | ![AC+ TV Launcher](screenshot/%E8%88%AA%E6%8B%8D%E5%A3%81%E7%BA%B8_115XR90M2.png) |
| :---: | :---: |
| 標準ホーム画面 | AC+ TV Launcher |

|  | AC+ TV Launcher | Aerial | CleanYourTV |
|---|---|---|---|
| **シネフィル＆予告編自動再生** | ✅ | ❌ | ❌ |
| **Top Shelf カスタムカード** | ✅ | ❌ | ❌ |
| **天気＋全画面予報** | ✅ | ✅（内蔵ソース） | プラグイン |
| **内蔵システム軽量化（テレビ上）** | ✅ | ❌ | ✅（別アプリ） |
| **TV ランチャー＋スクリーンセーバー** | ✅ | ✅ | ✅ |
| **Standard / NoHome 2 版提供** | ✅ | — | — |
| **アプリ内 OTA 更新** | ✅ | 手動上書き | — |

---

## インストール

Root 不要、**インストール方法は自由**です。USB メモリ、スマホからの転送、クラウド経由、ブラウザ取得、PC の ADB など、どの方法でも**テレビ・TV ボックス・プロジェクター**に APK をインストールすればそのまま使えます。

### 1. APK を選んでインストール

| デバイスの種類 | ダウンロード |
|---|---|
| 📺 一般的な Android TV（Sony / Xiaomi / 各種ボックス・プロジェクター） | [![APK](https://img.shields.io/badge/APK-ARMv7%20%7C%20ARMv8-green?logo=android)](https://github.com/alienwaregf/AC-Plus-TV/releases/latest/download/ACPlus-TV-Launcher.apk) |
| 📺 HOME アプリのインストールを制限する機種（一部 TCL / Hisense） | [![APK](https://img.shields.io/badge/APK-ARMv7%20%7C%20ARMv8-green?logo=android)](https://github.com/alienwaregf/AC-Plus-TV/releases/latest/download/ACPlus-TV-Launcher-NoHome.apk) |

> **任意（ADB で導入する場合）**：端末の「設定 → 端末情報 → ビルド番号を 7 回押す」で USB／ワイヤレスデバッグを有効化し、以下を実行します。
> ```bash
> adb kill-server && adb start-server && adb connect <TV-IP>:5555
> adb -s <TV-IP>:5555 install -r ACPlus-TV-Launcher.apk
> ```

アプリを起動し、コントロールセンターの **ホーム画面に設定** を押すと、デフォルトホーム・ユーザー補助・通知権限・0.5x アニメーション速度を一括設定できます。

---

## 謝辞

- **[pengchujin/aerial-tv](https://github.com/pengchujin/aerial-tv)**：Aerial TV Launcher 基盤（MIT License）
- **[Gathin23/cleanyourtv](https://github.com/Gathin23/cleanyourtv)**：CleanYourTV 機種別軽量化リストおよび設計
- **TMDB / OMDb / Trakt / QWeather**：映画データ・評価・予告編・天気データ

---

## ライセンスおよび商用利用禁止について

- 本プロジェクトは [pengchujin/aerial-tv](https://github.com/pengchujin/aerial-tv)（MIT License）をベースにしており、上流コードは元の MIT 著作権・許諾表示を保持しています（詳細は [LICENSE](LICENSE) を参照）。
- **AC+ TV Launcher 独自の機能コード、UI リソース、ブランド名および公式ビルド APK は、個人の学習・家庭での非商用利用に限られます。**
- **作者の書面による事前許可なく、いかなる商用利用も固く禁じます**（APK やまとめパックの転売、クレジット削除やリブランドによる営利配布、商用 TV ボックスやハードウェアへのプリインストール販売等を含む）。
- 上記に違反した営利行為については、法令に基づき法的責任を追及する権利を留保します。

---

## コミュニティと支援 ☕️

> 💬 **公式 Telegram グループ**：[**t.me/AC_Plus_TV**](https://t.me/AC_Plus_TV) — 更新通知、機種対応のフィードバック、リビング環境の共有など、どなたでもお気軽に参加ください！

AC+ TV Launcher は永久無料・オープンソースです。気に入っていただけたら任意でコーヒー 1 杯分の応援をいただけると励みになります：

<div align="center">

| グループ参加 / 有料リモート設定 | 応援（WeChat） | 応援（Alipay） |
| :---: | :---: | :---: |
| <img src="app/src/main/res/drawable-nodpi/qr_author_wechat.png" width="160" alt="Author WeChat"> | <img src="app/src/main/res/drawable-nodpi/qr_buy_coffee.png" width="160" alt="WeChat Coffee"> | <img src="app/src/main/res/drawable-nodpi/qr_buy_coffee_alipay.png" width="160" alt="Alipay Coffee"> |

</div>
