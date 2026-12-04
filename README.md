# Japanese IME (日本語入力メソッド)

伝統的なかな漢字変換の操作体系を Android 上で再現した高パフォーマンスな日本語入力メソッド（IME）です。

2 段階（2-Stage）文法かな漢字変換 Viterbi アルゴリズムエンジンと、CC100 コーパスで生起コストを最適化した Sudachi V1 システム辞書を組み合わせて、超高速かつ自然な日本語変換を提供します。

詳しい設計仕様・数式・アーキテクチャ解説については **[エンジンの根幹設計仕様書 (`docs/ENGINE_ARCHITECTURE.md`)](docs/ENGINE_ARCHITECTURE.md)** をご覧ください。

---

## ⚡ 2 段階（2-Stage）Viterbi 変換アーキテクチャ

モバイル環境におけるメモリ消費と計算コストを極小化するため、表記を展開しない縮退ラティス探索と表記候補ぶら下げ（Attachment）を分離した 2 段階アーキテクチャを採用しています。

```
ユーザー入力（ひらがな）
   │
   ▼
┌────────────────────────────────────────────────────────────────┐
│ 【Stage 1】品詞ベースの縮退 Viterbi 探索                       │
│  - 表記を展開せず (読み, 品詞ID, グループ最小コスト) でラティス構築 │
│  - 同音異義語によるラティス爆発を防ぎ、超高速で最適な文節区切りを探索│
│  - 1次元 ShortArray マトリクス matrix[prevPosId * N + nextPosId]│
│    による 0.1 ナノ秒 O(1) 品詞間接続コスト参照                     │
└────────────────────────────────────────────────────────────────┘
   │
   ▼
┌────────────────────────────────────────────────────────────────┐
│ 【Stage 2】セグメントへの表記候補ぶら下げ（Candidate Attachment） │
│  - 決定した各セグメント (読み, 品詞ID) に一致する表記候補リスト     │
│    [表記1, 表記2, ...] を後からぶら下げて変換候補メニューに提示   │
│  - 学習辞書・ユーザー辞書の優先候補を最上位にバインド            │
└────────────────────────────────────────────────────────────────┘
```

---

## 🗄️ システム辞書 DB & アセット構造

本 IME では、Android アプリの解凍・インストールストレージ容量を最小限に抑えつつ、Viterbi 探索速度を極限まで高める設計を採用しています。

### 1. 単語辞書 SQLite データベース (`system_dict.db` / `system_dict.db.zip`)
- **テーブル構成**: `dictionary` (`key TEXT PRIMARY KEY, value BLOB`) `WITHOUT ROWID`
- **データ構造**:
  - `key`: ひらがな読み（例: `"とうきょう"`）
  - `value`: その読みに属する表記エントリのバイナリシリアライズデータ (`[surface, posId, cost]`)
- アプリ初回起動時に `app/src/main/assets/dictionary/system_dict.db.zip` から内部ストレージ (`/data/data/.../files/system_dict.db`) へ自動展開されます。

### 2. 品詞定義バイナリ (`assets/dictionary/pos_id.bin`)
- 全 137 件の集約品詞タグ（`0: BOS/EOS`, `1: 代名詞`, `2: 副詞`, ..., `136: 連体詞`）を収録したバイナリ定義ファイル。
- 内部ストレージへの展開を行わず、APK アセットから直接オンデマンドで RAM 上の `Array<String>` へ即時ロードされます。

### 3. 1 次元品詞接続コストマトリクス (`assets/dictionary/pos_matrix.bin`)
- 品詞間接続コストを記録した 1 次元配列バイナリ（$141 \times 141 = 19,881$ 要素、約 39 KB）。
- アプリ起動時に RAM 上の `ShortArray` へ直接一括ロードされ、Viterbi 探索時に `pos_matrix[prevPosId * 141 + nextPosId]` の 0.1 ナノ秒 O(1) 直参照を実現します。

### 4. チェックサム管理 (`assets/dictionary/dict_checksum.txt`)
- SHA-256 チェックサムにより、辞書更新時のみ自動でローカル SQLite DB を最新アセットに再展開します。

---

## 🛠️ 辞書構築ツールキット (`:tool` / Rust `ponzu`)

辞書の全自動ビルド・コーパス再計算・SQLite コンパイル・アセット配備は 1 コマンドで全自動実行できます。

### JVM (Java/Kotlin) 版ツール

```cmd
# 統合パイプラインの一括実行 (TSV構築 ➔ CC100コスト再計算 ➔ SQLite DBコンパイル & アセット配備)
.\gradlew.bat :tool:runDictBuilder

# 処理行数を指定して実行する場合 (例: 10万行コーパス処理)
.\gradlew.bat :tool:runDictBuilder -PmaxCorpusLines=100000

# Standalone PC JVM での 2-Stage Viterbi 変換テストプログラムの実行
.\gradlew.bat :tool:runViterbiEngineTest
```

### Rust 版高速ツールキット (`ponzu`)

Windows / PC 上で高速動作する Rust 実装の辞書構築および変換デモツールです。

```cmd
# Rust ツールのリリースビルド
.\gradlew.bat :tool:cargoBuild
# または直接 Cargo を使用
cargo build --release

# Rust テストの実行
.\gradlew.bat :tool:cargoTest
# または直接 Cargo を使用
cargo test

# Rust 版 辞書構築ツールの実行
.\gradlew.bat :tool:runRustDictBuilder -Pcount=10000 -Pmode=C
# または直接 Cargo を使用
cargo run --release --bin build_dictionary -- -c 10000 -m C

# Rust 版 かな漢字変換＆予測エンジンの対話的デモの実行
.\gradlew.bat :tool:runRustDemoEngine
# または直接 Cargo を使用
cargo run --release --bin demo_engine

# Rust 版 SQLite 辞書 TSV エクスポートツールの実行
.\gradlew.bat :tool:runRustExportTsv
# または直接 Cargo を使用
cargo run --release --bin export_dictionary_tsv
```

---

## ライセンス等

### 本ソフトウェアについて

本ソフトウェアのソースコードは **Apache License, Version 2.0** に基づいて公開されています。

```
Copyright (c) 2026 kachaya

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

### サードパーティ製コンポーネント & データセット

- **SQLite**: 辞書エンジンのバックエンドとして使用 ([https://www.sqlite.org/](https://www.sqlite.org/))
- **Sudachi / SudachiDict (Works Applications)**: システム辞書の語彙構築および形態素解析に使用 (Apache License 2.0)
- **UniDic (NINJAL)**: 品詞体系および連接定義 (`left-id.def`) に参照使用
- **CC100 日本語コーパス (Common Crawl / StatMT)**: 単語生起コストの確率再計算に使用

---

## 免責事項

- **無保証**: 本ソフトウェアは「現状のまま」提供され、明示的・暗示的を問わず、いかなる種類の保証もおこないません。
- **自己責任**: 本ソフトウェアのインストールおよび利用は、すべて利用者の自己責任においておこなってください。
