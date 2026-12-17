# プロジェクト設定

Kotlin で作る Android アプリ。AWS の DynamoDB に保存された温度・湿度・気圧のデータを Cognito の ID プールの未認証ロールで読み取って、表示する (AWS のクライアント)。
姉妹プロジェクト [esp32-thermo-system](https://github.com/sluchin/esp32-thermo-system) (ESP32 のノードとゲートウェイ) がデータを AWS IoT Core 経由で、DynamoDB に保存する。AWS 側の準備はこのリポジトリの `docs/aws_dynamodb.md`。

**Android Studio は使わない。** ビルド、テスト、整形、静的解析、ドキュメントの生成は全て Docker の中で、コマンドラインから実行する。環境構築の詳細と、検証の記録は `docs/setup.md`。

## コマンド

> **クラウドのセッション (claude.ai/code。スマホのアプリを含む。環境変数 `CLAUDE_CODE_REMOTE` が `true`) では、下の `docker compose run --rm <サービス>` を使わず、`scripts/cloud-docker.sh run <サービス>` で実行する** (`build`、`test`、`coverage`、`format`、`format-fix`、`analyze`、`docs`)。通常の `docker compose` はプロキシの設定がないため、curl の終了コード 60 や、Maven Central の 429 で失敗する。詳しくは下の「クラウドのセッション (claude.ai/code) で Docker を使うとき」。

### Docker (推奨)
- `docker compose run` には必ず `--rm` を付ける (終わったコンテナを残さないため)。
- `UID` と `GID` をシェルでエクスポートしておく (生成物が root 所有にならないように。`docs/setup.md` の「2. ホストのユーザー ID を環境変数にエクスポートする」)。
- イメージのビルド: `docker compose build` (`Dockerfile` を変えたときも)
- ビルド (デバッグ APK): `docker compose run --rm build` (`app/build/outputs/apk/debug/thermon-<版>-debug.apk`)
- 単体テスト: `docker compose run --rm test`
- カバレッジ (`core` の行と分岐が 100%): `docker compose run --rm coverage`
- 整形の確認: `docker compose run --rm format` / 整形して書き換える: `docker compose run --rm format-fix`
- 静的解析 (detekt と Android Lint): `docker compose run --rm analyze`
- ドキュメント (Dokka): `docker compose run --rm docs` (`core/build/dokka/html/index.html`)
- クリーン: `docker compose run --rm clean` (`build/`、`.gradle/`、`.kotlin/` を消す。Gradle のキャッシュは消さない)
- 開発シェル: `docker compose run --rm dev`
- エミュレータ (KVM。`export KVM_GID=$(getent group kvm | cut -d: -f3)` が要る。イメージは約 10.7 GB): `docker compose build emulator` → `docker compose up -d emulator` → `docker compose exec emulator scripts/emulator-wait.sh` → `docker compose exec emulator adb install -r app/build/outputs/apk/debug/thermon-*-debug.apk`。画面は <http://localhost:6080/vnc.html>、画像にするときは `adb exec-out screencap -p > build/emulator-screen.png`。止めるのは `docker compose down` (`docs/setup.md` の「エミュレータ (Docker)」) (中で `./gradlew ...` を直接実行できる)

### 実機への転送 (ホストの adb)
- `adb install -r app/build/outputs/apk/debug/thermon-*-debug.apk` (ホストに adb を入れる。`docs/setup.md` の「実機へのインストール」と「アプリを動かして確認する」)

### クラウドのセッション (claude.ai/code) で Docker を使うとき

**通常の `docker compose build` と `docker compose run` は使わない** (curl の終了コード 60 で失敗する。理由は下)。代わりに、`scripts/cloud-docker.sh` を使う (`docs/setup.md` の「クラウドのセッション」)。

```bash
scripts/cloud-docker.sh build          # 開発用のイメージ (thermon-dev) を作る (プロキシと CA の設定を足す)
scripts/cloud-docker.sh run build      # docker compose run --rm build (test, coverage, format, analyze, docs も同じ)
scripts/cloud-docker.sh start          # Docker のデーモンを起動する (起動済みなら, 何もしない)
```

- クラウドの VM には Docker (`dockerd`) が入っているが、デーモンは自動では起動しない。SessionStart フック (`.claude/settings.json`) がセッションの開始のときに、`scripts/cloud-docker.sh hook` で起動する (クラウドのときだけ)。起動していないときは `scripts/cloud-docker.sh start`。ログは `/tmp/dockerd.log`。
- VM の外への通信は全てAnthropic のプロキシを通る。通信できるドメインは環境の「Network access」で決まる (標準の Trusted の一覧にないドメインは「Custom」で足す。`dl.google.com` と `maven-central.storage-download.googleapis.com` が要る)。
- **curl の終了コード 60 の原因** (2026-10-11 に確認): VM の通信はプロキシと、そのプロキシの CA 証明書を使うが、**コンテナはどちらも引き継がない**。
  - VM には `HTTPS_PROXY=http://127.0.0.1:<ポート>` が設定されている。**ポートはセッションの途中でも変わる** (例: 37451、45999) ので、固定で書かず、実行のたびに `$HTTPS_PROXY` から読む。コンテナの中では、`127.0.0.1` はコンテナ自身を指す。
  - CA 証明書は `/root/.ccr/ca-bundle.crt` にある (`SSL_CERT_FILE` などが指す)。VM のシステムの信頼ストアには入っていない。
- **`cloud-docker.sh` がしていること**: `Dockerfile` を一時的にコピーして (リポジトリは変えない)、CA を**証明書ごとに 1 ファイルに分けて**、信頼ストアに入れる行を足す (束を 1 ファイルのまま入れると、Java の信頼ストアには最初の 1 枚しか入らず、Gradle が PKIX のエラーで落ちる)。`--network host` を付け、プロキシを `ARG` で渡す (`ENV` には焼き込まない)。**プロキシは HTTPS (`curl`、Java) だけに渡し、`HTTP_PROXY` は渡さない** (`apt` は Ubuntu のミラーに HTTP で接続するので、`HTTP_PROXY` を渡すと、プロキシに拒否されて失敗した。渡さなければ、プロキシを通さずに直接つながる)。`apt` がそれでも失敗するときは環境の「Allowed domains」に `archive.ubuntu.com` と `security.ubuntu.com` を足す。実行 (`run`) のときは `network_mode: host` と、プロキシの環境変数と、`JAVA_TOOL_OPTIONS` (Java のプロキシ) を足す。コンテナは root で動く (`build/` などは root 所有になる)。
- イメージに入った CA はセッションが変わって、プロキシの CA が変わったときは古くなる。TLS のエラーが出たら、`scripts/cloud-docker.sh build` で作り直す。
- **Maven Central の `429 Too Many Requests`** (共有の出口の IP が回数制限を受ける)。Google のミラー `maven-central.storage-download.googleapis.com` を先に参照する。`scripts/cloud-docker.sh run` がクラウドのときに毎回、`scripts/maven-mirror.init.gradle.kts` を Gradle のホーム (`/var/cache/thermon-gradle`。`GRADLE_HOME_DIR` で変えられる) の `init.d/` に置く (環境変数もセットアップスクリプトも要らない)。ミラーに届かないときは `WARNING` を出す (「Allowed domains」にミラーのドメインを足す)。初期化スクリプトを貼り付けで作ると、全角スペースが混ざって壊れたことがあるので、リポジトリのファイルにした。
- **クラウドでの結果**: `scripts/cloud-docker.sh build` と `scripts/cloud-docker.sh run build` が成功した (APK 4.7 MB)。クラウドのセッションのコミットの名前も、`Tetsuya Higashi` になった (環境変数 `GIT_AUTHOR_NAME` などが効く)。`test` (2 分 15 秒)、`coverage` (12 秒。`core` の行と分岐が 100%)、`analyze` (50 秒。detekt と Android Lint)、`format` (27 秒)、`docs` (32 秒。Dokka の警告なし) も成功する。
  - **`run build` が 2 回失敗した理由と、直し方**: ミラーに成果物がない (404) と、次の `repo.maven.apache.org` (Maven Central) が 429 を返す。Gradle は 429 で解決を打ち切り、後ろのリポジトリに進まない。ktlint のプラグインは Plugin Portal にしかないので、解決できなかった。`scripts/maven-mirror.init.gradle.kts` でプラグインの解決の順を「ミラー、`google()`、Plugin Portal (`https://plugins.gradle.org/m2/`)」にして、直した (ブランチ `ccr-b12f7fd7-cyffyr` のコミット `987e131`)。Portal だけを足すと、Portal が Maven Central に転送して、429 になり、`google()` にある AGP を解決できないので、`google()` を Portal の前に置く。
- **Docker Hub の `429`** (ベースのイメージ `ubuntu:26.04` の取得): `scripts/cloud-docker.sh build` が失敗したときは Google のミラー `mirror.gcr.io/library/ubuntu:26.04` から取って、`ubuntu:26.04` のタグを付けてから、ビルドする (スクリプトが自動でする。)。
- 同じ失敗を繰り返さない。Docker を使わずに、VM の上で、直接ビルドする方法も、ある。

## プロジェクト構成

- `core/`: 純粋な Kotlin (Android に依存しない)。AWS のクライアント (`CognitoUnauthenticatedCredentials`、`DynamoDbReadings`)、測定値 (`Reading`)、表示用の文字列 (`formatReading`、`formatTemperature`、`formatChartTime`、`formatChartValue`)、グラフ用のデータ (`ChartRange`、`buildChartSeries`)、画面に表示する内容 (`loadSnapshot`)。**単体テストで行と分岐のカバレッジ 100%。**
- `app/`: Android。画面と、設定の読み込み (`BuildConfig`) だけの、薄い層。ロジックは `core` に置く (UI は単体テストの対象外)。
- `gradle/libs.versions.toml`: ライブラリとプラグインの版 (版カタログ)。版を変えるときはここだけ。
- `config/detekt/detekt.yml`: detekt の規則 (既定に上書きするものだけ)。
- `Dockerfile` (2 段: dev と emulator) / `docker-compose.yml` / `scripts/` (エミュレータの起動と待ち合わせ、クラウドのセッションで Docker を使う補助 `cloud-docker.sh`、Maven のミラーの設定): 開発環境。`.github/`: GitHub Actions。`docs/setup.md`: 環境構築と、検証の記録。

## AWS の設定と、秘密情報

- 接続先 (`thermon.region`、`thermon.identityPoolId`、`thermon.table`、`thermon.nodes`) は `local.properties` (コミットしない) か、Gradle のプロパティ (`-Pthermon.table=...`) で渡す。リポジトリに実際の ID プール ID や MAC アドレスを書かない (文書の例はダミーの値にする)。
- **アクセスキーをアプリや、リポジトリに入れない。** 必ずCognito の一時的な認証情報を使う。署名の鍵 (`*.jks`、`*.keystore`) も、コミットしない。
- 未認証ロールの権限はそのテーブルの `dynamodb:Query` だけ。書き込み、削除、ほかのサービスの権限を前提にしたコードを書かない。

## ログ

- ログは `AppLog` (`AppLog.kt`) だけを使う (`android.util.Log` を直接呼ばない)。タグは、ファイルごとの `private const val TAG` (機能の名前)。
- `AppLog.d` はデバッグ版だけ出す (判定は、関数の中の `BuildConfig.DEBUG`。引数は、文字列を返す関数にして、リリース版では文字列も作らない)。`AppLog.i` (最低限の情報)、`AppLog.w` (失敗したが続けられる)、`AppLog.e` (利用者の操作が失敗した) は、リリース版でも出す。
- AWS の認証情報と、鍵は、どのレベルでも書かない。ログの文字は英語。
- `AppLog` は logcat に加えて、アプリのファイル (`files/logs/app.log`。1 MB で切り替えて、古いものを 3 つ残す) にも書く (`ThermonApp` の `AppLog.init`。書くのは別のスレッド 1 本)。ファイルの書き方と読み方 (`RotatingLogFile`、`formatLogEntry`、`parseLog`) は `core` の `LogFile.kt`。
- 落ちたときの例外も、`AppLog.init` がファイルに書いてから、Android の通常の処理に渡す。
- ログはアプリのメニューの「Log」(`LogActivity`) で見る。重大度で絞り込み、保存 (Android の保存の画面。Google Drive も選べる)、共有 (メールなど)、消すことができる。ファイルのログも、外に出るので、書かないものの決まりは同じ。

## コーディング規約

ktlint (Kotlin 公式のスタイル) と、detekt (既定の規則) に従う。迷ったら、ツールが正しい。Kotlin 公式のコーディング規約の日本語訳と、このプロジェクトでの違いは `docs/coding_style.md`。

- **インデントは空白 4 つ。1 行は 100 桁まで** (`.editorconfig`)。整形は `format-fix` が行う (手で、整形しない)。
- **ファイルの先頭に著作権とライセンスを書く**:

  ```kotlin
  /*
   * Copyright (c) 2026 Tetsuya Higashi
   *
   * SPDX-License-Identifier: GPL-3.0-or-later
   */
  ```
- **コメントと KDoc は日本語。** 句読点は「, 」(カンマと空白) と「.」(ピリオド) にする (「、」と「。」は使わない)。ログのメッセージ、例外のメッセージ、識別子は英語。
- **公開 (public) の宣言には KDoc を付ける** (`docs` が `Undocumented` の警告で失敗する)。`@param`、`@return`、`@throws` を書く。`private` にも、意味と単位が分かる説明を付ける。
- **KDoc の中で、`[s]` や `[%]` のように、角括弧で単位を書かない** (リンクとして解釈されて、`docs` が失敗する)。`(s)` や `(%)` と書く。リンクにしたいときだけ、`[クラス名]` と書く。
- **マジックナンバーを使わない** (detekt の `MagicNumber`)。時間、倍率、上限などは `private const val` で名前を付ける。
- **警告をゼロにする。** Kotlin の警告はエラーになる (`allWarningsAsErrors`)。Android Lint も、警告をエラーにする。警告を抑える (`@Suppress`、`lint { disable }`) ときは理由をコメントに書く。
- **例外**: 汎用の例外 (`Exception`、`Throwable`) を握りつぶさない。AWS SDK の失敗は呼び出し元に伝える。画面でまとめて扱うときは `runCatching` でメッセージを表示する。
- **AWS SDK のクライアントは `core` の関数やクラスに引数で渡す** (テストで、偽物に置き換えるため)。時刻など、外の状態を使うものも、引数 (関数) で渡す。
- **秘密情報や、環境固有の値をコードに書かない** (上の「AWS の設定と、秘密情報」)。
- 変更しない値は `val` にする (`var` は必要なときだけ)。`!!` はテスト以外で、使わない。

## 開発フロー

1. Push 時に GitHub Actions (`.github/workflows/build.yml`) が開発用の Docker イメージ (ローカルと同じ環境) で `docker compose` のサービスを実行する (`docs/setup.md` の「CI (GitHub Actions)」)。
   - `check` ジョブ: `build` / `test` / `coverage` / `format` / `analyze` をサービスごとに実行する。失敗したら、ジョブが失敗する。実行のログをアーティファクト (`<サービス名>_log`。`build_log` など) として保存する (失敗したときも保存する)。**APK はアーティファクトに置かない。**
   - `docs` ジョブ: `docs` (Dokka の HTML。警告があれば失敗する)。生成したドキュメントをアーティファクト `docs` と、ログ `docs_log` に保存する。
   - `deploy-docs` ジョブ: main への push のときだけ、ドキュメントを GitHub Pages に公開する (リポジトリの Settings > Pages > Source を「GitHub Actions」にしておく)。
   - `cleanup` ジョブ: 3 日より前の実行 (ログと artifact) を push のたびに削除する (権限は `actions: write`)。artifact は `retention-days: 3` で 3 日で期限が切れる。保存する期間を変えるときは `build.yml` の `KEEP_DAYS` と、全ての `retention-days` をそろえて変える。
   - Docker イメージはレイヤーを GitHub Actions のキャッシュに保存する (`.github/actions/docker-image`)。Gradle の依存関係も、キャッシュに保存する (`.github/actions/gradle-cache`。`GRADLE_HOME_DIR`)。
   - アーティファクトの名前は小文字のスネークケースにする。

### コード修正時のルール

- クラウドのセッションでは、次の `docker compose run --rm <サービス>` を `scripts/cloud-docker.sh run <サービス>` に読み替える。
- コードを修正したら、次の順に全て成功することを確認する。**どれも、警告を出さない。** 警告やエラーが出たら修正して、出なくなるまで繰り返す。
  1. `docker compose run --rm format-fix` (整形。自動で直せない指摘があると、終了コード 1 になる)
  2. `docker compose run --rm format` (整形の確認)
  3. `docker compose run --rm analyze` (静的解析)
  4. `docker compose run --rm test` (単体テスト)
  5. `docker compose run --rm coverage` (`core` の行と分岐が 100%)
  6. `docker compose run --rm build` (APK のビルド)
  7. `docker compose run --rm docs` (ドキュメント。KDoc を変えたときは必ず)
- ビルドや、テストを実行できなかったときはそのことを報告する (成功したとは書かない)。
- **例外**: 変更が `docs/setup.md`、`README.md`、`.claude/CLAUDE.md` などの文書だけの場合はビルドしない。
- ビルドやコマンド、ツールの版を変えたら、`docs/setup.md` も更新する (版は実際に使うものだけを書く)。
- ファイルを追加したら、Gradle の設定 (`build.gradle.kts`) と、必要なら、`docs/setup.md` の構成も更新する。

### タスク完了時の動作

- 修正が完了し、全ての確認が成功したら、`git diff --stat` で差分を確認し、変更点と理由の簡潔なまとめをユーザーに報告する。
- ユーザーに依頼されない限り、`git commit` / `git push` は行わない。

## テスト

単体テストは JVM 上で実行する (JUnit 5 と `kotlin-test`)。AWS SDK のクライアント (Kotlin のインターフェース) は MockK で偽物にする。中断関数 (`suspend`) は `kotlinx-coroutines-test` の `runTest` でテストする。エミュレータや、実機での自動テスト (instrumented test) は使わない。

- **配置**: `core/src/test/kotlin/` (テスト対象と、同じパッケージ)。クラス名は `<対象>Test`。`app` にはテストを置かない (薄い層にする)。
- **カバレッジ**: `core` の行と分岐は 100% (JaCoCo の `jacocoTestCoverageVerification`)。ソースを足したり、関数を変えたりしたら、対応するテストを足す (正常系と、エラーの伝わり方)。到達しない分岐を作らない (到達しない `?: return` などを書かない)。
- **テストの名前**: `<対象の関数名><条件>` をキャメルケースで (例: `resolveFailsWithoutIdentityId`)。KDoc で何を確認するかを書く。
- **時刻と乱数**: 外の状態は引数で渡して、固定する (`CognitoUnauthenticatedCredentials` の `now` のように)。実際の時計を使う動作は別に 1 つだけ、テストする。
- **実機と AWS での確認は別に必要**: 実際の AWS への接続 (ID プール、テーブル、権限)、画面の表示、実機へのインストールは単体テストでは確認できない (画面を変えたら、実機でも見る)。

## 落とし穴 (検証で分かったこと。詳細は docs/setup.md)

- `compileSdk` は 37 以上 (AWS SDK が使う OkHttp 5.5 の要求)。`buildToolsVersion` は `37.0.0` に固定する (コンテナの SDK は読み取り専用)。足りない SDK のコンポーネントは `Dockerfile` に足して、イメージを作り直す。
- `.gitignore` は `*.jar` を無視する。Gradle ラッパーの `gradle-wrapper.jar` だけ、例外にしてある。
- AWS SDK の `getId { }` などの DSL は拡張関数なので、`import aws.sdk.kotlin.services.cognitoidentity.getId` のように、インポートが要る。
- Cognito や DynamoDB の DSL (`QueryRequest { }` など) の中では、`inline` でない関数 (`joinToString` など) の引数の中から、中断関数を呼べない。`map` などの `inline` の関数を使う。
- 未使用の変数は Kotlin のコンパイラの警告にならない。
- ktlint の `format-fix` は 1 回目に自動で直せない指摘があると、終了コード 1 で終わる。直したあとに、`format` で確認する。
- 画面 (`app`) を作るときはシステムバーの余白 (edge-to-edge。`targetSdk` 35 以上で必須) をパディングに入れる (入れないと、文字がアクションバーの下に隠れる)。画面はエミュレータで確認する (`adb exec-out screencap -p` で画像にして、見られる)。
- コンテナの `/dev/kvm` は `kvm` グループ専用 (`KVM_GID`)。デバッグ用の署名の鍵はボリュームに残す (`ANDROID_USER_HOME`)。残さないと、`INSTALL_FAILED_UPDATE_INCOMPATIBLE` になる。
- エミュレータは起動の直後に重く、`System UI isn't responding` が出ることがある (`scripts/emulator-wait.sh` で落ち着くまで待つ)。
- ログの日本語が `????` と化けるときはコンテナの `LANG` (`Dockerfile` の `C.UTF-8`) を確認する。

## コミットガイドライン

- コミットメッセージは英語で記述
- **件名は Conventional Commits の形式で書く**: `type(scope): description`。scope (括弧を含む) は省略できる。description は英語で、命令形 (例: `feat(core): Add the client of DynamoDB`)。
  - type は次のどれか。
    - `feat`: 機能の追加
    - `fix`: バグの修正
    - `docs`: 文書とコメントだけの変更 (`*.md`、KDoc)
    - `style`: 整形、規約の適用 (動作を変えない)
    - `refactor`: 動作を変えない、書き換え
    - `test`: テストだけの変更
    - `build`: ビルドと、開発環境 (`build.gradle.kts`、`gradle/libs.versions.toml`、`Dockerfile`、`docker-compose.yml`、Gradle ラッパー) の変更
    - `ci`: CI (`.github/`) の変更
    - `chore`: そのほかの雑務 (最初のコミット、`.gitignore` など)
  - scope は変更の場所: `core` / `app` (そのモジュールだけ)、`docker`、`gradle`。両方のモジュールにまたがるときは省略する。
  - 互換性を壊す変更は type (または scope) の直後に感嘆符を付ける (Conventional Commits の仕様のとおり)。
  - 複数の type にまたがるときは変更の中心になる type にする。
- 件名のあとに空行を 1 行入れて、本文を書く。本文はダッシュ/ハイフンで始まる箇条書き (例: `- Fix bug in parser`)
- コミットメッセージに `Co-Authored-By` または Claude 帰属行を含めない
- **rebase したあとの push は `git push --force-with-lease --force-if-includes origin <ブランチ名>` で行う** (`--force` は使わない。リモートに手元に取り込んでいないコミットがあれば、push は失敗する)。ユーザーに依頼されたときだけ、push する。

## 開発ルール

- Markdown (`*.md`) の日本語の文章は、句読点に「、」「。」を使う (「,」「.」は使わない)。インラインコード・コードブロック・URL・ファイル名・数値 (`1.2.0`、`1,000`) は対象外。
- Markdown のコードブロック (3 つのバッククォートで囲んだ部分) の中の日本語は、ソースのコメントと同じく、句読点に「, 」「.」を使う。記号は、なるべく半角にする (`()` `""` `->` `<-` `~` `x` `>=` など)。罫線の図 (`─` `│` `▶` など) の中の矢印は、図がずれるので、そのままにする。見出しや番号付きリストの「1.」の形は変えない。`docs/` の生成物と、この `CLAUDE.md` は対象外。
- Markdown (`*.md`。この `CLAUDE.md` を除く) には、AI の目線の記述を書かない。読み手 (人) に向けて、事実、仕様、手順だけを書く。「承認されたら実装します」「教えてください」「提案します」のような、AI からの依頼や約束、作業の報告、「Claude が」のような書き手の記述は、会話で伝えて、ファイルには残さない。
- Markdown (`*.md`) と、ソースのコメントを書く・直すときは、本多勝一著『日本語の作文技術』の原則 (修飾語の順序、ねじれのない係り受け、簡潔な一文一義など) を、厳密に守って、文章をブラッシュアップする。
  - 修飾語は、長いものを前に、短いものを後ろに置く。句点・読点は、係り受けを区切る所だけに打つ (余分な読点を入れない)。
  - 主語と述語を対応させて、ねじれをなくす。1 つの文には、1 つのことだけを書く (長い文は、分ける)。
  - 冗長な説明、くり返し、読み手の役に立たない補足は、削る。
