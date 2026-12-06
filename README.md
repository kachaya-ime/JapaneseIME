# JapaneseIME (日本語入力メソッド)

伝統的なかな漢字変換の操作体系を Android 上で再現した高パフォーマンスな日本語入力メソッド（IME）です。

2 段階（2-Stage）文法かな漢字変換 Viterbi アルゴリズムエンジンと、事前用意したテキストコーパス（`corpus/` 内の `2023.text.txt` 等）で単語生起コストを最適化した Sudachi C モードシステム辞書、および Sudachi 原典 `matrix.def`（2350 万接続ルール）から 158×158 に直接一括集約した連接マトリクスを組み合わせて、超高速かつ自然な日本語変換を提供します。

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
│  - 1次元 ShortArray マトリクス matrix[prevPosId * 158 + nextPosId]│
│    による 0.1 ナノ秒 O(1) 品詞間接続コスト参照                     │
└────────────────────────────────────────────────────────────────┘
   │
   ▼
┌────────────────────────────────────────────────────────────────┐
│ 【Stage 2】セグメントへの表記候補ぶら下げ（Candidate Attachment） │
│  - 決定した各セグメント (読み, 品詞ID) に一致する表記候補リスト     │
│    [表記1, 表記2, ...] を後からぶら下げて変換候補メニューに提示   │
│  - ユーザー辞書・確定学習履歴の優先候補を最上位にバインド         │
└────────────────────────────────────────────────────────────────┘
```

---

## 🗄️ システム辞書 DB & アセット構造

本 IME では、Android アプリの解凍・インストールストレージ容量を最小限に抑えつつ、Viterbi 探索速度を極限まで高める設計を採用しています。

### 1. 単語辞書 SQLite データベース (`system_dict.db` / `system_dict.db.zip`)
- **データ構造**:
  - `reading_pos` テーブル: `(reading, pos_id, word_cost)`（グループ単位の単語生起コスト）
  - `surface_candidates` テーブル: `(reading, pos_id, surface, score)`（同一グループ内の表記候補と優先スコア）
  - `word_transitions` テーブル: `(previous_reading, previous_surface, previous_pos_id, next_reading, next_surface, next_pos_id, occurrence_percent)`（文脈依存の単語 Bi-gram 遷移情報）
- アプリ初回起動時に `app/src/main/assets/dictionary/system_dict.db.zip` から内部ストレージへ自動展開されます。

### 2. 品詞定義バイナリ (`assets/dictionary/pos_id.bin`)
- 全 158 件の集約品詞タグ（`0: BOS/EOS`, `1: 代名詞`, `2: 副詞`, ..., `157: 連体詞`）を収録したバイナリ定義ファイル。
- アプリ起動時に RAM 上の `Array<String>` へ即時ロードされ、O(1) で品詞文字列へ復元されます。

### 3. 1 次元品詞接続コストマトリクス (`assets/dictionary/pos_matrix.bin`)
- Sudachi 原典 `matrix.def` の全 23,503,104 ルールを $158 \times 158 = 24,964$ 要素に Min-Cost Pooling 一括集約したバイナリファイル（約 50 KB）。
- RAM 上の `ShortArray` へ一括ロードされ、Viterbi 探索時に `pos_matrix[prevPosId * 158 + nextPosId]` の 0.1 ナノ秒 O(1) 直参照を実現します。

### 4. チェックサム管理 (`assets/dictionary/dict_checksum.txt`)
- SHA-256 チェックサムにより、辞書更新時のみ自動でローカル SQLite DB を最新アセットに再展開します。

---

## 🛠️ 辞書構築ツールキット (`:tool` / Rust `ponzu`)

辞書のビルド・コーパス再計算・SQLite コンパイル・アセット配備は全自動で実行できます。

### 1. コーパス格納ディレクトリ (`corpus/`)
- プロジェクト直下の `corpus/` ディレクトリに抽出済みのテキストファイル（例: `2023.text.txt`, `2024.text.txt` 等）を配置します。
- Web からの自動ダウンロードは行わず、`corpus/` フォルダ内のファイルをオフラインで安全かつ高速に走査します（`.gitkeep` により空フォルダ構造は Git 管理されます）。

### 2. 辞書生成コマンド

```cmd
# corpus/ 内のテキストファイルから全件学習・辞書 DB & pos_matrix.bin の作成
.\gradlew.bat :tool:runDictBuilder -PmaxCorpusLines=0

# コーパス走査なしで既存データから高速再コンパイル（アセット配備のみ）
.\gradlew.bat :tool:runDictBuilder -PexportOnly=true

# デバッグ用 TSV の出力
.\gradlew.bat :tool:runRustExportTsv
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
- **Sudachi / SudachiDict (Works Applications)**: システム辞書の語彙構築・文脈解析および接続マトリクス (`matrix.def`) に使用 (Apache License 2.0)
- **UniDic (NINJAL)**: 品詞体系および連接定義 (`left-id.def`) に参照使用

---

## 免責事項

- **無保証**: 本ソフトウェアは「現状のまま」提供され、明示的・暗示的を問わず、いかなる種類の保証もおこないません。
- **自己責任**: 本ソフトウェアのインストールおよび利用は、すべて利用者の自己責任においておこなってください。
