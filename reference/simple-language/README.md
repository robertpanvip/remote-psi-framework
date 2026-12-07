# JetBrains Simple Language 官方源码存档（对照基准依据）

本目录保存 JetBrains 官方 **Custom Language Support Tutorial** 的 Simple Language 插件源码，
作为 `runtime-go/simplelang`（Go 移植版）与 `intellij-adapter/src/test/java/org/intellij/sdk/language`
（Java 侧金标准，精简 stub）的**可追溯原文依据**。

- **来源**：`https://github.com/JetBrains/intellij-sdk-code-samples/tree/main/simple_language_plugin`
- **许可证**：Apache License 2.0（Copyright 2000-2024 JetBrains s.r.o. and contributors）
- **内容**：`Simple.bnf`（Grammar-Kit 语法）、`Simple.flex`（JFlex 词法）、`src/main/gen/`
  官方生成代码（SimpleLexer/SimpleParser/SimpleTypes/PSI 接口与 impl）、`src/main/java/`
  手写类（Language/FileType/ParserDefinition/LexerAdapter/PSI util）、官方 `SimpleParsingTest`。
- **用途**：移植对照，详见 `docs/11-IDEA-PSI-对照基准.md`。
  注意 `intellij-adapter` 测试目录里的同名类是**精简版**（去掉 Icons/UI 依赖，
  `SimpleTypes.Factory` 返回通用 ASTWrapperPsiElement），lexer/parser 核心逐字保留。
- **不修改**：本目录文件为官方原文存档，不应改动。
