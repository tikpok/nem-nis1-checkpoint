# NIS1の高速再起動の仕組み

公式 NIS `v0.6.102`（`8de7b16`）を基準に、組み込み H2 を使うノードの再起動処理を追加した。ブロック履歴は従来のDBが管理し、チェックポイントは再構築できる派生状態を別ファイルに保持する。DBのスキーマ変更は不要。 [公式リリース](https://github.com/NemProject/nem/releases/tag/v0.6.102)

## 起動と復元

従来起動では `BlockAnalyzer` が Nemesis からDB先端までブロックを処理してキャッシュと累積スコアを作る。チェックポイントを有効にすると、`CheckpointManager` が保存候補を新しい世代から検証する。 [BlockAnalyzer](../nis/src/main/java/org/nem/nis/BlockAnalyzer.java) · [CheckpointManager](../nis/src/main/java/org/nem/nis/checkpoint/CheckpointManager.java)

1. 形式、チェックサム、ビルド、Java実行環境、ネットワーク、チェーン設定を確認する。DB上の保存高 `H` でブロックと親ブロックを照合する。
2. 作業用キャッシュに状態を復元し、必要な mosaic ID 索引をDBから再構築する。保存後にDBに入ったブロックを `H+1` から先端まで既存のブロック処理で実行する。
3. 先端で Importance を再計算し、キャッシュ、mosaic ID 索引、累積スコア、先端を公開する。その後に通常のピア同期を始める。
4. 候補の検証や復元に失敗した場合は作業状態を破棄し、前の世代を試す。有効な候補がなければ全履歴から起動する。

保存するのは、起動時の Observer で高さ `H` まで実行した、最終 Importance 再計算前の状態。起動時と通常稼働時で Observer の条件が異なり、途中の Importance の計算有無が履歴に影響する。再計算は、復元後に現在のDB先端へ到達したときに行う。POI の結果に影響し得るアカウントの走査順は、復元時に照合する。 [POIの走査順](../nis/src/main/java/org/nem/nis/cache/DefaultAccountStateCache.java) · [起動順](../nis/src/main/java/org/nem/nis/NisMain.java)

## 保存する状態

| 項目 | 内容 |
| --- | --- |
| チェーン先端 | 高さ、対象と親のブロックハッシュ、先端照合に必要な値、累積スコア |
| アカウントキャッシュ | アドレスと既知の公開鍵 |
| アカウント状態 | 残高、Importance、重み付き残高、委任リンク、マルチシグと関連履歴 |
| POI | 直近の計算高と前回の計算に使った要素数 |
| トランザクションハッシュ | 保持範囲内のハッシュと高さ・時刻 |
| namespace・mosaic | 世代履歴、定義、供給量と残高、世代間で共有する状態 |
| 失効した mosaic | 失効と復元の処理に使う記録 |

チェックポイントは明示的なバイナリ形式で読み書きし、全体を SHA-256 で照合する。保存世代の既定は2件。チェーンの巻き戻りで保存地点が現在のチェーンと一致しなくなった場合も、前の世代または全履歴から起動する。 [ファイル形式と世代管理](../nis/src/main/java/org/nem/nis/checkpoint/CheckpointStore.java) · [ヘッダー](../nis/src/main/java/org/nem/nis/checkpoint/CheckpointHeader.java) · [互換性の照合](../nis/src/main/java/org/nem/nis/checkpoint/CheckpointFingerprint.java)

## 正常停止

`SIGINT`、`SIGTERM`、`/shutdown` の経路を終了処理に接続する。新しいブロック更新の受付を止め、進行中の更新が終わってからDB先端とメモリ上の値を照合する。起動時に退避した状態または既存の世代を基に、停止時の先端までの派生状態を用意する。 [停止処理](../deploy/src/main/java/org/nem/deploy/CommonStarter.java) · [ブロック更新](../nis/src/main/java/org/nem/nis/sync/BlockChainUpdater.java)

一時ファイルを同期し、H2を正常に閉じてから正式ファイル名に切り替える。保存に失敗した場合、既存の正式な世代は次の起動候補に残る。保存先には、ファイルへのアクセス制限と同一ファイルシステム内の原子的リネームが必要。 [保存処理](../nis/src/main/java/org/nem/nis/checkpoint/CheckpointManager.java) · [H2の終了処理](../nis/src/main/java/org/nem/specific/deploy/appconfig/NisAppConfig.java)

## 委任ハーベストの復帰

チェーン上の委任リンクはアカウント状態として復元する。NISでハーベストを開始済みのアカウントは、起動設定の鍵と暗号化したローカル登録から再登録する。 [委任リンク](../nis/src/main/java/org/nem/nis/state/RemoteLinks.java) · [起動時の自動登録](../nis/src/main/java/org/nem/nis/boot/HarvestAwareNetworkHostBootstrapper.java)

`nis.harvesterStore.keyFile` を指定すると、ウォレットが開始操作で送った委任用リモート鍵を AES-GCM で暗号化し、チェックポイントと別のファイルへ保存する。ネットワーク別に管理し、ファイルを使える場合に、委任リンク、ハーベスト資格、登録上限を確認して復帰させる。Stop 時は対象をハーベストと自動復帰の対象から外し、保存一覧からも削除する。暗号化ファイルを更新できないときは、アドレスのハッシュを名前とする空ファイルを `stopped/` に作成する。起動時はこの記録がある登録を読み飛ばし、ウォレットからの Start で登録を保存できたときに停止記録を消す。 [暗号化保存](../nis/src/main/java/org/nem/nis/harvesting/DelegatedHarvesterStore.java) · [復帰の条件](../nis/src/main/java/org/nem/nis/harvesting/UnlockedAccounts.java)

[設定と再起動の手順](checkpoint-operations.md) · [テストと実測値](checkpoint-verification.md)
