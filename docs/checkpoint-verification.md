# チェックポイントの検証結果と変更一覧

## 検証方法

公式 NIS `v0.6.102`（`8de7b16`）を基準とした。公開用の再現環境は Linux、BellSoft 公式配布の Liberica JDK `11.0.33.1+5`、Maven `3.9.9`。 [JDKの入手と設定](../README.md#building-the-package) · [BellSoftのセキュリティ告知](https://docs.bell-sw.com/security/advisories/BELL-SA-2026-12/)

以下はクリーンビルドと変更箇所に対応する68件を実行するコマンド。プロセス試験はループバック上の一時ポート、一時 H2 DB、testnet のテスト用アカウントを使う。

```bash
tests=CheckpointRestartITCase,CheckpointStoreTest,BlockAnalyzerTest
tests+=,DelegatedHarvesterStoreTest,AccountControllerTest,HarvestAwareNetworkHostBootstrapperTest
tests+=,UnlockedAccountsTest,NisConfigurationTest
mvn -B -ntp -Dtest="$tests" -Dsurefire.failIfNoSpecifiedTests=false clean package
```

この環境でクリーンビルドが成功し、68件すべてが通過した。eMudhra の証明書ブロック設定を入れた一時 Liberica JRE `11.0.33.1+5` でも、Maven のテスト用 JVM を `-Djvm` で切り替えて同じ68件が通過した。

隔離した testnet で Liberica JRE `11.0.33+11` から `11.0.33.1+5` への移行を検証した。設定と NIS のビルドを揃え、旧版の照合値とチェックサムを検証してから、新版用のチェックポイントを別世代として作成した。高さ2,001からブロック実行0件で起動し、累積スコアが一致し、委任ハーベスト5件が復帰した。

高さ381と2,001の `CheckpointRestartITCase` とパッケージを使い、`/shutdown`、`SIGTERM`、`SIGINT` による停止と再起動を検証した。以前の全単体テスト実行では、6,221件中、既存の `NisPeerNetworkHostTest.defaultHostCanBeBooted` 1件が外部ピア接続のタイムアウトでエラーになった。同じテストの単独再実行は成功した。

5件の委任ハーベストを検証するプロセス試験も追加した。高さ1から2,000ブロックの差分を処理したノードで、起動設定の2件と、最初に `/account/unlock` で開始した3件を `UNLOCKED` と確認した。正常停止して高さ2,001から実行0件で再起動すると、全5件が自動復帰した。暗号化保存したうち1件の停止操作後は、再起動を経ても4件だけが復帰した。暗号化保存の単体テストでは、間違った鍵、別ネットワーク、改変ファイルの拒否と、ファイルを開いている間の多重起動防止を確認した。

### 照合項目

- `BlockAnalyzerTest` は、同じテストチェーンの全履歴解析とチェックポイント経由の差分解析を比較する。残高、収穫数、参照数、Importance、PageRank、履歴 Importance、weighted balances、委任リンクを独立した正規化ダイジェストで照合し、確定トランザクションハッシュ、先端ハッシュ、累積スコアも比較する。
- `CheckpointStoreTest` は、公開鍵、マルチシグ、振替履歴、mosaic 定義と供給量、失効時残高、namespace 世代間で共有される状態を往復する。チェックサム・設定の不一致、アクセス権、一時ファイルの扱いと旧世代保持を検証する。
- `CheckpointRestartITCase` は、初回停止、別 JVM での差分再開、同じ高さでの実行0件、最新世代の破損と旧世代の選択、全世代が使用できない場合の全履歴起動、強制停止後の正式ファイル保持を検証する。起動後の REST 応答で、対象のリモートアカウントが `UNLOCKED` になること、過去の mosaic 送金を読み出せること、残高とチェーンスコアが従来起動と一致することを確認する。DB のテーブル名・行数とブロックヘッダのダイジェストも、試験前後で比較する。

## 性能の測定範囲

起動時間はプロセス生成から、HTTP でチェーン高と自動ハーベストの復帰を確認できるまで。停止時間は `/shutdown` 要求からプロセス終了まで。CPU は起動完了時のプロセス累積 CPU 時間で、RSS は同時点までのピーク。復元時間にはチェックポイントと DB の照合、キャッシュの読み込み、mosaic ID 索引の構築を含む。差分実行時間は、既存のブロック実行処理で DB の対象範囲を処理するまで。保存用ファイルの仮書き込みは起動解析直後に測り、正常停止時に確定する。

保存済みメインネット履歴の高さ50万までを抽出した一時DBを使うOCI試験では、従来起動49.63秒に対して復元6.19秒で、ブロック実行は0件だった。チェーン高、累積スコア、先端ブロックのREST応答は従来起動と一致した。隔離ピアとの同期試験では高さ499,999から復元し、次の実ブロックを同期して正常停止できた。同期後に保存したヘッダーと6キャッシュの状態は、格納順を正規化したうえで全履歴解析時と一致した。

高さ5,565,850の保存済みメインネットDBの全量コピーを使った別JVMの試験では、初回起動は4時間23分42.87秒、チェックポイントからの起動は32.45秒だった。再起動時のブロック実行は0件で、チェーン高、累積スコア、先端ブロックは保存前と一致した。暗号化保持を追加したビルドも、より新しい保存済みDBから32.67秒、実行0件で復元した。

Linux上の実機試験では、Dockerコンテナを正常停止し、ホストの再起動後に停止時の先端から実行0件で復元した。同期が再開し、設定済みの委任ハーベスト2件が自動復帰した。実機の急な電源断での耐久性は未測定。 [ホストの再起動手順](checkpoint-operations.md#dockerホストの再起動手順)

### 合成チェーンでの実測値

Linux 上の Java 11、ヒープ上限512 MiBで、各ケースを1回ずつ測定した。復元時の先端一致は実行0件、差分ありは高さ1から開始した。

| 高さ | 起動方法 | 起動 ms | 停止 ms | 合計 ms | 起動 CPU ms | 起動時ピーク RSS KiB |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 381 | 従来 | 3,352 | 780 | 4,132 | 17,270 | 550,336 |
| 381 | 先端一致 | 3,192 | 809 | 4,001 | 17,070 | 570,864 |
| 381 | 差分380件 | 3,401 | 819 | 4,220 | 19,170 | 565,236 |
| 2,001 | 従来 | 3,154 | 798 | 3,952 | 18,480 | 622,596 |
| 2,001 | 先端一致 | 3,477 | 761 | 4,238 | 18,000 | 550,088 |
| 2,001 | 差分2,000件 | 3,313 | 703 | 4,016 | 19,490 | 617,508 |

| 高さ | ファイルサイズ | 先端一致の復元 | 差分ありの復元 | 差分実行 | 差分後の仮書き込み |
| --- | ---: | ---: | ---: | ---: | ---: |
| 381 | 9,030 バイト | 53 ms | 48 ms | 178 ms | 21 ms |
| 2,001 | 8,790 バイト | 54 ms | 52 ms | 339 ms | 26 ms |

全世代破損後の全履歴解析で、ブロック実行を含む解析は高さ381で165 ms、高さ2,001で455 msだった。先端一致の復元では、同じ解析区間がそれぞれ21 msと19 msで完了した。両規模とも JVM とサービス初期化の占める時間が大きく、停止・起動全体では一貫した短縮を確認できなかった。

## 主な変更ファイル

| ファイル | 変更 |
| --- | --- |
| `deploy/.../CommonStarter.java`、`AbstractServerBootstrapper.java` | 通常停止と OS の停止シグナルを同じ終了処理に接続し、Jetty、Spring、H2、チェックポイント確定の順序を管理する。 |
| `nis/.../NisMain.java`、`BlockAnalyzer.java` | 復元と全履歴の経路を接続し、`H+1` から既存 Observer で解析した状態を公開する。公開後に既存の自動ハーベスト処理へ進む。 |
| `nis/.../checkpoint/CheckpointManager.java`、`CheckpointStore.java`、`CheckpointHeader.java`、`CheckpointFingerprint.java`、`CheckpointData.java` | 復元候補選択、世代管理、チェックサム、DB 先端照合、互換性指紋、アトミックな保存、各値のエンコードを追加する。 |
| `nis/.../cache/DefaultNisCache.java`、`DefaultAccountCache.java`、`DefaultAccountStateCache.java`、`DefaultPoxFacade.java`、`DefaultHashCache.java`、`DefaultNamespaceCache.java`、`DefaultExpiredMosaicCache.java` | 6キャッシュの値を明示的に入出力し、POI の計算順を復元時に検証する。 |
| `nis/.../cache/SynchronizedAccountCache.java`、`SynchronizedAccountStateCache.java`、`SynchronizedPoxFacade.java`、`SynchronizedHashCache.java`、`SynchronizedNamespaceCache.java`、`SynchronizedExpiredMosaicCache.java`、`SynchronizedMosaicIdCache.java` | 各キャッシュの入出力をロック下に置き、DB から復元した mosaic ID 索引を公開する。 |
| `nis/.../state/AccountState.java`、`AccountInfo.java`、`AccountImportance.java`、`HistoricalImportances.java`、`HistoricalOutlinks.java`、`RemoteLinks.java`、`MultisigLinks.java`、`TimeBasedVestingWeightedBalances.java`、`WeightedBalance.java`、`Mosaics.java`、`MosaicBalances.java` | アカウントの派生状態、保持履歴、世代付き定義と数量を専用形式で往復する。 |
| `nis/.../dao/BlockDao.java`、`BlockDaoImpl.java` | DB 先端、mosaic ID 履歴、後から補われた公開鍵の読み取りを追加する。 |
| `nis/.../sync/BlockChainUpdater.java`、`BlockChainLastBlockLayer.java`、`PeerNetworkScheduler.java` | 停止時のブロック受付抑止、更新の完了待ち、スコア公開、停止後のタイマー登録抑止を追加する。 |
| `nis/.../harvesting/DelegatedHarvesterStore.java`、`UnlockedAccounts.java`、`UnlockResult.java`、`AccountController.java`、`HarvestAwareNetworkHostBootstrapper.java` | ウォレットで開始した委任の暗号化保存と削除、起動時の再登録を追加する。 |
| `NisAppConfig.java`、`NisConfiguration.java`、本体とテストの `config-default.properties` | 設定の読み込み、組み込み H2 の明示的な終了、チェックポイント管理を接続する。 |
| `BlockAnalyzerTest.java`、`CheckpointStoreTest.java`、`CheckpointRestartITCase.java`、`DelegatedHarvesterStoreTest.java`、`AccountControllerTest.java`、`MockBlockDao.java`、`NisConfigurationTest.java` | 状態一致、再起動、委任の保存・削除のテスト、および既存テスト用の DAO・設定を更新する。 |
| `docs/checkpoint-design.md`、`docs/checkpoint-operations.md`、`docs/checkpoint-verification.md` | 設計、設定と障害復旧、再現可能な検証方法と結果を記録する。 |
