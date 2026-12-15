# Arrows Adaptive Bar

[English](README.en.md)

arrows Alpha（M08）のステータスバーを背景に合わせて白と黒に配色する Vector モジュールです。Galaxy Adaptive Bar の配色処理と設定画面を、M08 の SystemUI と FjHome に移植しました。

## 対応環境

- arrows Alpha（M08）、Android 16（SDK 36）、arm64-v8a
- libxposed API 102 に対応する Vector
- SystemUI（`com.android.systemui`）と、アニメーション追従用の FjHome（`com.fujitsu.mobile_phone.fjhome`）

最小 SDK は 35 です。Android 17 用の画面取得方式にも対応していますが、他の機種や OS バージョンでの動作は未確認です。

## 導入手順

1. APK をインストールし、Vector で Arrows Adaptive Bar を有効にします。
2. SystemUI と FjHome を対象に指定して、両プロセスを再読み込みするか端末を再起動します。
3. 初回ロック解除後に設定アプリを開き、上部のスイッチをオンにします。初回や OS 更新後は DexKit の解析に時間がかかる場合があります。
4. 「状態」で SystemUI からの応答を確認します。「開発・検証ツール」のテスト背景を切り替えると、時計とアイコンの色を確認できます。

オフにすると純正表示に戻ります。クラッシュ保護が作動した場合は「状態」から保護を解除してください。再読み込みには root 権限を使用します。権限がなければ解除予約後に端末を再起動してください。設定アプリを開けない場合は Vector でモジュールを無効にして再起動してください。

## 機能

- **配色**　日付・時刻、通知、通信・状態アイコン、電池の対象を個別に選べます。文字ごと、パーツごと、自動の配色単位に加え、判定方式、切り替えの抑制、フェード時間、更新頻度を調整できます。電池アイコンと残量テキストはそれぞれの背景に合わせます。
- **表示・動作**　ステータスバーとクイックパネルの残量表示を個別にアイコンだけにします。端末の電池設定は変更しません。通知アイコンの文字・モノクロ補正と FjHome のアプリ起動・ジェスチャー追従を設定できます。
- **状態**　動作状況、詳細コピー、テスト背景、診断ログ、クラッシュ保護の解除を利用できます。
- **情報**　起動時の準備、Material You、自動・ライト・ダークのテーマ、システム言語・日本語・英語の選択、ライセンス一覧を提供します。

## 制限事項

通常の向きのメイン画面で動作します。消灯・ロック中は取得を停止し、保護画面を検出したときは純正色に戻します。画面取得ではセキュアレイヤーと保護コンテンツを除外します。診断用の画像保存をオンにした場合のみ、SystemUI のキャッシュに背景の切り抜きが保存されます。FjHome からは位置や透明度などの数値だけを送信します。

ROM 更新後に対象を検出できない場合、該当機能が無効になることがあります。Samsung 固有の充電演出、プライバシー表示の移動、Compose 電池、One UI 7 専用処理は対応する実装が M08 にないため除外しました。M08 の通信速度表示は画像として通常の状態アイコンと一緒に配色するため、文字の行間調整はありません。

## ビルド

JDK 21 と Android SDK Platform 37 を用意し、SDK のパスを ANDROID_HOME または local.properties に設定します。

```sh
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

APK は `app/build/outputs/apk/` 以下に生成されます。release は R8 とリソース縮小を使用します。署名設定がない場合は未署名です。

署名設定は `ARROWS_BAR_SIGNING_PROPS` または既定の `~/.android/keystores/arrows-m08-adaptive-statusbar-signing.properties` から読み込みます。設定項目は `storeFile`、`storePassword`、`keyAlias`、`keyPassword` です。鍵と設定はリポジトリの外に保管してください。

## ライセンス

本プロジェクトは [MIT License](LICENSE) です。依存ライブラリのライセンスと著作権表示は [legal](app/src/main/assets/legal/) および設定アプリから確認できます。
