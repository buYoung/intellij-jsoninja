# JSONinja

![Build Status](https://github.com/buYoung/intellij-jsoninja/workflows/Build/badge.svg)
[![Version](https://img.shields.io/jetbrains/plugin/v/26715.svg)](https://plugins.jetbrains.com/plugin/26715-jsoninja)
[![Downloads](https://img.shields.io/jetbrains/plugin/d/26715.svg)](https://plugins.jetbrains.com/plugin/26715-jsoninja)
[![ko-fi](https://ko-fi.com/img/githubbutton_sm.svg)](https://ko-fi.com/C0C21TTT0W)

[한국어](README_ko.md)

<!-- Plugin description -->
JSONinja helps you inspect API responses, compare configuration files, and generate sample JSON in JetBrains IDEs.

- **Explore data.** Open copies of JSON and JSON5 files or load JSON from an API. Work in separate tabs and switch between text and tree views.
- **Format JSON.** Pretty-print or minify JSON, escape or unescape strings, and configure indentation, key sorting, compact arrays, and formatting on paste.
- **Query JSON.** Filter data with Jayway JsonPath, JMESPath, or jq (jackson-jq). Copy a field's path in the selected query language.
- **Compare documents.** Open a JSON diff in an editor tab or a separate window, with options to sort keys and ignore array order.
- **Generate samples.** Choose a root type, depth, and field or element counts for random data, or generate examples from a JSON Schema. Paste a schema or load one by URL or from SchemaStore.
- **Convert types.** Infer type declarations from JSON or generate sample JSON from declarations. The 11 supported languages and formats are Kotlin, Java, TypeScript, Go, C, C++, C#, Python, Rust, Scala, and JSDoc.
<!-- Plugin description end -->

## Installation

Use a JetBrains IDE with JSON support and IntelliJ Platform build 243 (2024.3) or later. Check [JetBrains Marketplace](https://plugins.jetbrains.com/plugin/26715-jsoninja) for a version compatible with your IDE.

- **In the IDE:** Open **Settings → Plugins → Marketplace**, search for **JSONinja**, and click **Install**.
- **From the website:** With your IDE running, use the install button on the Marketplace page.
- **From disk:** Download a compatible ZIP from [JSONinja versions](https://plugins.jetbrains.com/plugin/26715-jsoninja/versions). In **Settings → Plugins**, open the gear menu, choose **Install Plugin from Disk…**, and select the ZIP.

## Try a query

1. Open a project and choose **View → Tool Windows → JSONinja**.
2. Paste `{"items":[{"name":"Alpha"},{"name":"Beta"}]}` into an empty tab.
3. Select **jq** next to the query field, enter `.items | map(.name)`, and press **Enter**. The tab shows the names as a JSON array: `["Alpha", "Beta"]`.
4. Enter `.[0]` and press **Shift+Enter** to search the displayed array. The result is `"Alpha"`. **Enter** alone searches the original JSON.
5. Press **Esc** in the query field to return to the original JSON. The selected query engine stays set to **jq** until you change it.

## Editor actions

- **Copy a path:** Right-click a field in the tool window's text editor or in a JSON file. The copy action uses the selected query engine.
- **Format or compare:** In the IDE's file editor, right-click and open **JSONinja**. These actions use the selected JSON or, if nothing is selected, the entire document.
- **Convert types:** Choose **Type Conversion** from the tool window toolbar, the file editor's context menu, or the IDE's **Tools** menu.

## For Developers

We welcome contributions! Before submitting a pull request, see the [Development Guide](docs/DEVELOPMENT_GUIDE.md) for setup and build instructions and [Project Structure](docs/PROJECT_STRUCTURE.md) for the code layout.

## The Birth of JSONinja

We started JSONinja when an IDE update caused compatibility problems with the JSON tools we used. This plugin is based on the [IntelliJ Platform Plugin Template][template].

[template]: https://github.com/JetBrains/intellij-platform-plugin-template
