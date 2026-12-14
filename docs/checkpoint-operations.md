# NIS1 チェックポイントの設定と復旧

この機能は、NIS `v0.6.102` の改修版を組み込み H2 のファイル DB とともに動かす場合に使用する。チェックポイントはキャッシュから再生成できる補助ファイルで、ブロック履歴のバックアップには DB を使用する。

## Dockerホストの再起動手順

**NISを正常停止し、チェックポイントの保存を確認してからホストを再起動する。** 以下では、コンテナ名を `nis-client`、NISのHTTPポートを `7890` とする。異なる構成では実際の値に置き換える。

### 1. NISを正常停止する

`/chain/height` で停止前の高さを控える。`SIGINT` でNISを停止し、チェックポイントの保存とDBの終了を最大180秒待つ。

```bash
curl -fsS http://127.0.0.1:7890/chain/height
echo
sudo docker stop --signal SIGINT --timeout 180 nis-client
```

停止済みのときは手順2へ進む。停止前の `curl` が失敗した場合は、コンテナの状態と停止ログで判断する。

### 2. 保存を確認してPCを再起動する

```bash
sudo docker inspect --format '状態={{.State.Status}} 終了コード={{.State.ExitCode}} 停止時刻={{.State.FinishedAt}}' nis-client
sudo docker logs --timestamps --tail 150 nis-client 2>&1 |
  grep -aE 'checkpoint saved at height|checkpoint save skipped|checkpoint publication failed'

sudo docker inspect --format '{{range .Mounts}}{{println .Destination "<-" .Source}}{{end}}' nis-client
```

マウント一覧と `nis.checkpoint.directory` の設定から、ホスト側の保存ディレクトリを確認する。既定の保存先は後述の「有効化」を参照する。以下のパスを実際の保存先に置き換えて実行する。

```bash
sudo find /path/to/host/checkpoints -maxdepth 1 -type f -name 'checkpoint-*.dat' \
  -printf '%TY-%Tm-%Td %TH:%TM:%TS %f\n' | sort
```

- `状態=exited` と `NIS checkpoint saved at height H` を確認し、同じ高さの `checkpoint-H-*.dat` があれば `H` を控える。`SIGINT` による正常停止では終了コード `130` が出ることがある。
- 今回の保存ログが空なら、チェックポイントの高さと更新時刻を確認する。先端高が前回保存時と同じ場合は、既存ファイルを再利用する。
- 終了コード `137`、今回の保存失敗、または停止時の先端を含む `.dat` を確認できない場合は、PC再起動を保留する。

保存を確認してから再起動する。

```bash
sudo systemctl reboot
```

### 3. 復元・再同期・ハーベストを確認する

`restart: always` を設定していれば、Dockerの起動に合わせて既存の `nis-client` が自動起動する。`sudo docker inspect --format '{{.State.Status}}' nis-client` で状態を確認し、`exited` なら `sudo docker start nis-client` で起動する。 [Dockerの自動起動仕様](https://docs.docker.com/engine/containers/start-containers-automatically/)

```bash
started=$(sudo docker inspect --format '{{.State.StartedAt}}' nis-client)
sudo docker logs --since "$started" nis-client 2>&1 |
  grep -aE 'checkpoint startup:|checkpoint .*rejected|auto harvesting with|restored delegated harvesting'

curl -fsS http://127.0.0.1:7890/status
echo
curl -fsS http://127.0.0.1:7890/chain/height
echo
curl -fsS -H 'Content-Type: application/json' -d '{}' \
  http://127.0.0.1:7890/account/unlocked/info
echo
```

| 確認項目 | 成功の目印 |
| --- | --- |
| 復元 | `restored height` が手順2の `H` と一致する。DB先端も同じなら `executed 0 blocks` が出る。 |
| 再同期 | `/status` が `code: 6` になり、`/chain/height` が `H` 以上になる。`code: 5` は起動済みなので、同期完了まで待って再確認する。 |
| 委任ハーベスト | 起動設定の対象に `auto harvesting with ... -> SUCCESS` が出る。暗号化保存された委任が復帰すると、`restored delegated harvesting for ...` に公開リモートアドレスが出る。`num-unlocked` を予定件数と照合する。 |

Linux上の実機再起動では、保存時の高さを実行0件で復元した後、同期が再開し、設定済みの2件が自動復帰した。 [検証結果](checkpoint-verification.md)

## 有効化

既存の `config-user.properties` に以下を追加する。

```properties
nis.checkpoint.enabled = true
nis.checkpoint.keepCount = 2
# nis.checkpoint.directory = /path/to/private/checkpoints
```

保存先の既定は `nem.folder` 配下の `nis/data/checkpoint/<network>`。上書きする場合は、NIS を実行するユーザーが所有するネットワーク別のディレクトリを用意する。保存先に必要な条件は、`0700` のディレクトリ、`0600` のファイル、および同じファイルシステム内での原子的リネーム。相対パスは `nem.folder` を基準に解決する。正式ファイルは `checkpoint-<height>-<generation>.dat` で、既定で2世代を保持する。新しい世代が使えない場合に起動時の世代へ戻れるよう、`nis.checkpoint.keepCount` は2以上とし、2未満を指定すると NIS は起動時にエラーで停止する。

## 停止と再起動の確認

1. NIS の既存の `/shutdown` を使うか、Java プロセスに `SIGTERM` または `SIGINT` を送る。プロセスが終了したことを確認してから再起動する。
2. 初回の通常起動では、従来どおり全履歴を解析する。正常停止後に正式な `.dat` ファイルが生成される。前回と同じ先端を保存した正式ファイルが既に使われている場合は、その世代を再利用する。
3. 起動ログの `checkpoint startup` で `restored height` と `executed ... blocks` を確認する。`restored height 0` は Nemesis からの解析を表す。復元高と DB 先端が同じ場合、起動時のブロック実行件数は0。NIS はロード完了後に通常のピア同期へ進む。
4. 実機で有効にする前に、同じ JVM のメモリ設定とストレージで正常停止の所要時間を測る。停止タイムアウトは、H2 の終了とチェックポイントファイルの同期を含む測定値で決める。先端まで進める終了時の再解析には2分の上限を設けており、ファイル書き込みと H2 の終了には別途時間がかかる。

チェックポイントの互換性判定には Java の実行バージョンが含まれる。Java 更新後に互換性のあるチェックポイントが揃わない場合は、初回起動で全履歴を解析し、次の正常停止で新しいチェックポイントを保存する。

## 委任ハーベスト

永続化した設定ファイルに委任先のリモート鍵を登録する。

```properties
nis.shouldAutoBoot = true
nis.shouldAutoHarvestOnBoot = true
# nis.additionalHarvesterPrivateKeys = <remote-key-1>|<remote-key-2>
```

コメントを外して指定する鍵は各アカウントの委任先リモート秘密鍵。設定ファイルのアクセス権を実行ユーザーに限定する。チェーン上で既存の委任が有効な場合、NIS の起動後に資格条件と登録上限を確認して自動でハーベストを再開する。再委任トランザクションやウォレットでの手動開始は不要。ログの `auto harvesting with ... -> SUCCESS`、または既存のアカウント API で再登録を確認できる。ウォレットで一時停止しても、永続設定に鍵が残っていれば次回起動時に再登録される。以後の自動再開を止める場合は設定からその鍵を外す。

切り替え前後は `/account/unlocked/info` の件数と、対象の公開アドレスごとの `/account/get?address=...` の `UNLOCKED` を照合する。`nis.bootKey` も、資格を満たす場合は登録の対象になる。ウォレットから開始し、起動設定に鍵がないアカウントは、現行の設定方式では移行時に所有者がハーベストを開始する。チェーン上の委任リンクが有効なら、その開始操作に再委任トランザクションは不要。

### ウォレットから開始した委任の暗号化保持

`nis.harvesterStore.keyFile` を指定すると、ウォレットの **Start Delegated Harvesting** で受け取った委任用リモート鍵を、NIS が暗号化して保存する。既存の委任リンクが有効な場合、移行後に各所有者が一度 Start する。以後は再起動時に、委任が有効で登録上限とハーベスト資格を満たすアカウントが自動復帰する。Stop するとハーベストが止まり、保存一覧からも登録が消える。削除できない場合は `stopped/` に停止を記録し、再起動後も次の Start までその登録を自動復帰から除外する。起動設定にも同じ鍵を指定している場合は、起動設定からも外す。

32バイトのAES鍵ファイルをモード `0600` で作成し、NISの実行ユーザーが読める場所へ置く。Dockerでは、暗号化した登録ファイルと別のホストパスから鍵ファイルを読み取り専用でマウントできる。

```properties
nis.shouldAutoBoot = true
nis.shouldAutoHarvestOnBoot = true
nis.harvesterStore.keyFile = /run/nis-secrets/harvester-store.key
```

暗号化した登録の保存先は `${nem.folder}/nis/data/harvester-keys/<network>/`。PC再起動やコンテナ再作成をまたいで、`delegates.dat` と `stopped/` を含むディレクトリ全体を保持し、元のAES鍵を使う。キーの紛失やファイル破損はログの `delegated harvester store is unavailable` で確認できる。暗号化ファイルが利用できない起動でも、起動設定に入っている鍵の自動登録とチェーン同期は動作する。

## 障害時の復旧

| 症状 | 確認と対処 |
| --- | --- |
| `checkpoint ... rejected` | ハッシュ、チェックサム、フォーク設定、バージョンなどの照合に失敗した候補を示す。NIS は前の世代を試し、有効な世代が揃わなければ Nemesis から起動する。 |
| 突然の電源断や強制終了 | `.tmp` は起動候補に含まれない。残っている正式世代から再開する。起動状態を確認した後、すべての NIS が停止している状態で、専用ディレクトリに残った `.checkpoint-*.tmp` を整理できる。 |
| 保存先で権限・空き容量不足 | 保護された書き込み可能なローカル領域に保存先を設定する。次回の正常停止で再生成できる。 |
| `could not persist delegated harvester stop` | 保存一覧の更新と停止記録の保存が両方失敗し、Stop はエラーを返す。稼働中の NIS では停止を維持するが、再起動すると登録が復帰し得る。再起動前に保存先の空き容量、権限、マウントを確認し、再度 Stop を実行して成功を確認する。 |
| 改修前の NIS に戻す | `nis.checkpoint.enabled=false` を設定して従来起動を確認したうえで、旧ビルドに戻す。H2 DB は通常どおり利用できる。チェックポイントを破棄する場合は NIS 停止後に専用ディレクトリ内の `.dat` を整理する。 |

Dockerで適用する場合は、チェックポイントと暗号化した登録の保存先を永続マウントに置く。停止シグナルがJavaプロセスへ届き、保存完了までの猶予が十分あることを、テスト用DBで確認する。
