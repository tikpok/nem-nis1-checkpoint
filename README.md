# NIS1 高速再起動

NEMのノードを使う方向けの改良版です。パソコンを再起動する前にノードを正常に止めると、処理の進み具合が保存されます。次に起動したときは続きから始められるため、待ち時間が短くなります。

委任ハーベスト（ブロックの作成への参加をノードに任せる機能）も、登録済みで条件を満たしていれば、再起動後に自動で再開できます。どちらの機能も設定で有効にできます。

公式 NIS1 `v0.6.102`（`8de7b16`）を基にしたフォークです。Linux、Liberica Java `11.0.33.1+5`、組み込み H2 で検証しました。 [公式リリース](https://github.com/NemProject/nem/releases/tag/v0.6.102)

- [設定と再起動の手順](docs/checkpoint-operations.md)
- [実測結果とテストの実行方法](docs/checkpoint-verification.md)
- [保存と復元の仕組み](docs/checkpoint-design.md)

## NISについて

This repository includes [NEM Infrastructure Server](nis) and its dependencies for running a [NEM node](https://nemproject.github.io/nem-docs).

## Package Organization

The main folders are:

| Folder   | Content                          |
|----------|----------------------------------|
| `core`   | The [core](core) dependency.     |
| `deploy` | The [deploy](deploy) dependency. |
| `peer`   | The [peer](peer) dependency.     |
| `nis`    | The [nis](nis) dependency.       |

## Building the package

The package targets Java 11. Use Apache Maven and **BellSoft Liberica JDK 11.0.33.1+5** to reproduce the build described in the verification guide. [Liberica JDK installation guide](https://docs.bell-sw.com/liberica-jdk/11.0.33.1b5/general/install-guide/)

Set `JAVA_HOME` to the installed JDK and check which Java Maven uses.

```bash
export JAVA_HOME=/path/to/liberica-jdk-11.0.33.1
export PATH="$JAVA_HOME/bin:$PATH"
mvn -version
# Java version: 11.0.33.1, vendor: BellSoft
```

Build the package as usual:

```bash
mvn package
```

Then check that unit tests are passing by running:

```bash
mvn test
```

Optionally, check if the slower integration tests are passing by running:

```bash
mvn failsafe:integration-test
```

## Running the package

NIS nodes are configured through [property files](https://nemproject.github.io/nem-docs/pages/Guides/node-operation/docs.en.html#configuration). Create a folder named `staging` and add any required property files inside.

Then run the node with:

```bash
java -Xms6G -Xmx6G -cp ./staging:./nis/target/libs/*:./nis/target/* org.nem.deploy.CommonStarter
```

Read the [NEM node documentation](https://nemproject.github.io/nem-docs/pages/Guides/node-operation/docs.en.html) to know more about handling NIS nodes.

### Running a testnet node
Create a `config-user.properties` with the following properties

```bash
# update <ReplaceWithYourName> value below
cat >> staging/config-user.properties << EOF
nis.bootName = <ReplaceWithYourName>

nem.network = testnet

nis.treasuryReissuanceForkHeight = 1
nis.treasuryReissuanceForkTransactionHashes =
nis.treasuryReissuanceForkFallbackTransactionHashes =
nis.multisigMOfNForkHeight = 1
nis.mosaicsForkHeight = 1
nis.firstFeeForkHeight = 1
nis.secondFeeForkHeight = 1
nis.remoteAccountForkHeight = 1
nis.mosaicRedefinitionForkHeight = 1
EOF
```

## Contributing

Before contributing please [read the CONTRIBUTING instructions](CONTRIBUTING.md).

## Getting Help

- [NEM Developer Documentation](https://nemproject.github.io/nem-docs).
- [NEM Technical Reference](https://nemproject.github.io/nem-docs/pages/Whitepapers/NEM_techRef.pdf).
- Join the community [Discord server](https://discord.gg/xymcity).
- If you found a bug, [open a new issue](https://github.com/NemProject/nem.core/issues).

## License

Copyright (c) 2014-2021 NEM Contributors, licensed under the [MIT license](LICENSE).
