# NIS1 高速再起動

NEMのノードを使う方向けの改良版です。パソコンを再起動する前にノードを正常に止めると、処理の進み具合が保存されます。次に起動したときは続きから始められるため、待ち時間が短くなります。

委任ハーベスト（ブロックの作成への参加をノードに任せる機能）も、登録済みで条件を満たしていれば、再起動後に自動で再開できます。どちらの機能も設定で有効にできます。

公式 NIS1 `v0.6.102`（`8de7b16`）を基にしたフォークです。Linux、Java 11、組み込み H2 で検証しました。 [公式リリース](https://github.com/NemProject/nem/releases/tag/v0.6.102)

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

The package uses [Apache Maven](https://maven.apache.org/) and  minimum required Java SDK version to build is **Java 11**.

Please make sure that the Java version is 11+ by running the following command:

```bash
java -version
# should print sth similar to: openjdk version "11.0.2" 2019-01-15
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
