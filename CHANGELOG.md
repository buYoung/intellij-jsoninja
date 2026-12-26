<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# JSONinja Changelog

## [Unreleased]

## [2.1.0] - 2026-12-26

### Added

- **Tree search**: Find keys and values in collapsed branches and large arrays. Press Enter or Shift+Enter to move between matches. Esc clears the search without removing a query filter.
- **Tutorial**: Run Start Tutorial from Find Action and switch to text instructions with How it works.

### Changed

- **Query bar**: Narrow windows give the input its own row. Enter runs a query on the original JSON; Shift+Enter runs it on the displayed result.
- **API requests**: PATCH now uses the HTTP method directly, without a method override. An empty HTTP 204 response shows that the request succeeded.
- **Request history**: URLs no longer retain query parameters in history. Reopening a request leaves the body and sensitive header values blank.
- **Type conversion**: Changing output options reuses the current analysis. Editing a declaration cancels the previous analysis, and two conversions can run at the same time.

### Fixed

- **Editing and comparison**: Formatting keeps duplicate keys. Turning off Ignore Array Order in Diff restores the original order.
- **File copies and settings**: Closing an edited file copy now asks before discarding changes. When synced and local settings differ, you can choose which to keep.
- **Conversion and generation**: Insert converted output at the caret or replace just the selection. Generate samples from generic types, optional fields, schema references, and supported regular expressions in schema `pattern` fields.

## [2.0.0] - 2026-11-24

### Added

- **JSON Query**:
  - Switch between JsonPath, JMESPath, and jq directly in the query bar.
  - Use the filter banner to restore the original JSON, open the result in a new tab, or apply the result as the tab's contents.
- **Query Paths**: Copy a query that matches every item in an array or the same field across those items. This works from the editor and Tree view in all three query languages.
- **Tree View**: Type to find nodes, then use the context menu to copy a node's key, value, JSON, or query path. Use Expand All and Collapse All, or expand and collapse individual branches.
- **JSONinja Tabs**: Double-click empty space in the tab bar to create a tab. Right-click a tab to rename or duplicate it, close the other tabs, or close all tabs.
- **Open JSON File**: Open multiple JSON or JSON5 files at once. Each file opens in a tab named after it.
- **JSON Diff**:
  - Swap the left and right contents and labels, double-click a label to rename it, or move the current comparison between an editor tab and a separate window.
  - See which side contains invalid JSON as you edit, and hover over its warning for details.
  - Find diff actions through the IDE's Find Action search and assign them keyboard shortcuts in Keymap settings.
- **Load JSON from API**:
  - Paste a `curl` command into the URL field to fill in the request, add custom headers, and reuse recent successful requests from the URL dropdown.
  - Send PATCH requests to APIs that accept HTTP method overrides.
  - Cancel a pending request or open a server's JSON error response in a new tab.
- **Schema-Based JSON Generation**: Load a schema from a local file or the current JSONinja tab. Cancel a schema download or reopen the schema for editing from a generation error notification.

### Changed

- **Large JSON**: Formatting and comparing large documents, browsing large trees, and rerunning queries on unchanged JSON take less time. The editor pauses syntax highlighting for very large documents or long lines to keep editing responsive.
- **JSON Editing**: The editor context menu includes standard editing commands such as Find, Undo, and Redo. The compact formatting action is now named Minify JSON.
- **JSON Query**: The query bar distinguishes invalid query syntax, invalid source JSON, and queries with no matches.
- **Tree View**: When JSON is invalid, switch to Text view from the error message. If the error location is available, the editor jumps to it.
- **JSON Generation**: Generation runs in the background and can be canceled. While the project is open, the dialog remembers the last generation mode and restores your schema draft and options when reopened.
- **Type Conversion**:
  - When converting code from a supported file in the IDE editor, the dialog selects its language. You can search the language list by typing and resize the input and preview panes.
  - Choose where to send the result from the dialog's main button menu. The default action inserts into a compatible writable editor, opens a new tab when launched from the JSONinja tool window, or copies to the clipboard.
- **Settings**: Find formatting, diff, query, appearance, and performance options in named groups, and preview icon packs before choosing one.
- **Onboarding**: The first-run welcome appears as an IDE notification. Use the left and right arrow keys to move through tutorial steps.

### Fixed

- **IntelliJ Platform Compatibility**: JSONinja can be installed on JetBrains IDEs based on IntelliJ Platform 2024.3 or later. Icons display correctly in the New UI and dark themes, and disabling the plugin closes its tutorial window.
- **JSON Editing**: Pasting into a string or comment preserves the pasted text. Large JSON pastes appear immediately. Automatic formatting follows if you leave the pasted text untouched.
- **JSON Formatting**: Input containing only comments is reported as invalid JSON and stays unchanged when formatted.

## [1.15.0] - 2026-09-28

### Added

- **JSON Diff**:
  - Compare selected JSON from an editor's context menu, or compare the whole document when nothing is selected. The source opens on the left side of the comparison.
  - Choose alphabetical object-key order or keep the left side's key order and align the right side to it. You can also align matching array elements when their order differs.
  - Turn automatic sorting on or off for each comparison, restore both sides to their text before the last sort if neither side has been edited, and rename the left and right side labels.
- **Type Conversion**:
  - Convert JSON to C, C++, C#, Python, Rust, Scala, or JSDoc type declarations, and generate sample JSON from those declarations. Type-to-JSON previews for these languages also show conversion warnings.
  - Type input and generated code now have syntax highlighting for all supported languages, even without the corresponding IDE language plugins.
- **Random JSON Generation**:
  - Keep separate structure and value seeds to reproduce a result with the same settings in the same JSONinja version.
  - Choose New values to change the data while keeping the same keys and value types, or New structure to generate a different shape. The dialog remembers the last successfully used settings while the project is open.

### Changed

- **JSON Diff**: Automatic object-key sorting is now enabled by default for new settings.
- **Icon Pack**: The new Version 3 icons are the default for new settings. Versions 1 and 2 remain available in the Icon Pack setting.
- **Random JSON Generation**: Generated fields now have meaningful names and matching values, such as email addresses and dates, without randomly inserted nulls. Objects within each array share the same keys and value types.
- **JSON Generation**:
  - Review the expected result structure, count, format, and destination before generating. Including optional schema properties as comments selects JSON5 in the output format selector and explains why it is required.
  - Numeric fields now show range errors and enforce limits of 1–100 for object, property, and schema result counts, and 1–10 for maximum nesting depth.
- **Type Conversion Dialog**: Settings now appear beside the input and preview. Preview status and destination labels show when the result is ready and whether it will replace editor text, open in a new tab, or be copied.
- **Load JSON from API**: The dialog now summarizes the request and its destination, highlights and focuses invalid URL or authentication fields, and disables request settings while loading.

### Fixed

- **Random JSON Generation**: Arrays generated with a maximum depth of 1 now contain the requested object fields instead of depth-limit placeholders.
- **Schema-Based JSON Generation**: Errors for unsupported JSON Schema dialects now use the interface language instead of always appearing in English.

## [1.14.0] - 2026-09-17

### Fixed

- **JSON Editing**: Undo and Redo now apply to the focused JSONinja editor instead of affecting another open file.
- **JSON Formatting**: Formatting preserves decimal precision and escaped string contents, including file paths, quotes, and line breaks. Sorting keys now also respects the compact-array option.
- **JSON5 Input**: Formatting, querying, and JSON to type conversion now accept numeric forms such as `+1`, `0x10`, `.5`, and `1.`, as well as string line continuations.
- **JSON Query**: Queries use the latest edited or replaced JSON, including after Undo and Redo. Submitting an empty query restores that source after a search and leaves a new tab untouched. Successful `null` results are now displayed.
- **Query Paths**: Copied paths and tooltip paths use the selected JsonPath, JMESPath, or jq syntax, including for templates and keys containing spaces, quotes, or other special characters.
- **Tree View**: Empty arrays are now visible, and the tree stays in sync with document changes, including Undo and Redo.
- **JSON Results**: Results from earlier queries, diff formatting, or JSON generation no longer overwrite newer edits or results. Generated JSON is inserted into the tab where generation started, even if you switch tabs before it finishes.
- **Type Conversion Preview**: Copy and Insert stay disabled until a preview matches the current input, language, and options, preventing outdated output from being copied or inserted.
- **JSON to Type Conversion**:
  - Generated types correctly represent mixed-value arrays and TypeScript arrays with nullable elements, and empty JSON objects produce valid Kotlin classes.
  - TypeScript properties retain the original JSON keys. Java, Kotlin, and Go output handles reserved words and special characters in keys, with Go preserving the original keys when reading and writing JSON.
- **Type to JSON Conversion**:
  - TypeScript enums use their declared string or numeric values, including automatically numbered members.
  - Optional fields remain commented out when that mode is selected, including in compact JSON5 output.
  - Conversions running in multiple dialogs or projects keep their results separate.
- **Schema-Based JSON Generation**:
  - Schemas loaded from a URL resolve relative references from the correct location, including nested schema locations. Unresolvable references report an error instead of producing unrelated sample data.
  - Constant, enum, default, and example data is preserved even when it contains keys that resemble schema rules.
  - Generated numbers respect minimum-only or maximum-only limits, narrow decimal ranges, exclusive bounds, and required multiples while preserving large integers and decimal precision.
- **Onboarding**: Advancing past the tutorial's diff step or ending the tutorial closes only its own comparison window, leaving other diff views and the IDE window open.

## [1.13.0] - 2026-06-30

### Added

- **Settings Sync**: JSONinja settings can now be synced with JetBrains Settings Sync, with a settings-page checkbox to turn syncing on or off.

### Changed

- **Settings**: JSONinja preferences now stay consistent across open projects, so changes such as formatting, query, diff, and type-conversion defaults take effect wherever JSONinja is open.
- **Onboarding**: The welcome experience is now remembered across projects, so dismissing it once does not make it reappear for each project.

## [1.12.2] - 2026-06-29

### Fixed

- **Code Folding**: Collapsing and expanding folded JSON in JSONinja editors now behaves consistently, so folding actions no longer get blocked or leave the editor in an unexpected state.

## [1.12.1] - 2026-05-28

### Fixed

- **Code Folding**: JSONinja editors now keep folding refreshes compatible with newer IDE builds, avoiding failures caused by unsupported IDE APIs.

## [1.12.0] - 2026-05-27

### Changed

- **JSON Editing**: Formatting, escaping, unescaping, and query result updates now keep the editor responsive while processing larger JSON content.
- **JSON Diff**: Opening a diff and sorting diff keys now keeps the diff view responsive on larger inputs and avoids applying outdated results if the content changes during processing.
- **Schema-Based JSON Generation**: Schema URL suggestions now wait briefly while you type and only show results for the latest input, reducing freezes when searching the schema catalog.

### Fixed

- **Code Folding**: Folding regions now refresh more reliably after edits without interrupting typing, while preserving expanded and collapsed states where possible.

## [1.11.4] - 2026-05-21

### Improved

- Fixed a bug that caused jsoninja to slow down.

### Fixed

- **JSON Type Conversion**: Go type conversion now respects JSON tag names and Go's default JSON field names, so generated JSON uses the expected property names instead of exported struct field names.
- **JSON Type Conversion**: Complex nested objects, maps, arrays, aliases, and enums now convert more reliably in both directions, including cases where supporting type declarations appear before the main type.

## [1.11.3] - 2026-04-28

### Fixed

- **Code Folding**: Fixed an issue where code folding did not work in JSONinja editors.

## [1.11.2] - 2026-04-08

### Added

- **JSON Diff Display Modes**: You can now choose how to view JSON Diff results.
  - **Open in Editor Tab**: Show the diff inside a regular editor tab alongside your other files.
  - **Open in Window**: Show the diff in a separate floating window for side-by-side comparison with the main editor.
  - Dedicated toolbar actions let you pick the mode that fits your workflow, and switching modes reuses the currently open diff instead of starting over.

### Fixed

- **Code Folding**: Code folding works again in JSONinja editors on IDE 2026.1, so you can collapse and expand JSON objects and arrays as before.
- **JSON Diff View**: The existing JSON Diff view no longer disappears when you click the diff action icon again; reopening a diff now preserves its contents and state.

## [1.11.1] - 2026-04-08

### Fixed

- **Code Folding**: Fixed an issue where code folding no longer worked in the plugin editors on IDE 2026.1.
- **JSON Diff Tool Window**: Fixed an issue where the contents of the existing JSON Diff tool window disappeared when clicking the action icon.

## [1.11.0] - 2026-04-08

### Added

- **JSON Type Conversion**: Added a new feature to convert JSON data into type declarations for multiple programming languages.
    - Supports Kotlin, Java, and Go as target languages.
    - Live preview panel shows the converted type declarations in real time.
    - Configurable annotation styles and conversion options per language.
    - Generates sample JSON data from type declarations for quick validation.
    - Handles complex data structures including nested objects and arrays.
    - Java import deduplication to avoid unnecessary import statements.

## [1.10.1] - 2026-03-26

### Changed

- Updated maximum supported IDE version to 263.*

## [1.10.0] - 2026-03-24

### Added

- **Editor JSON Formatting**: Added JSON formatting actions to the editor context menu.
    - Prettify: Format and indent JSON for readability.
    - Minify: Compress JSON by removing whitespace.
    - Escape: Escape special characters in JSON strings.
    - Unescape: Restore escaped characters in JSON strings.
- **Jackson JQ Support**: Added Jackson JQ as a new query method in JSON Query, alongside JsonPath and JMESPath.

### Changed

- **JSON Query Improvements**: Improved settings change listener, refined multilingual translations, and refactored variable naming for clarity.

## [1.9.0] - 2026-03-02

### Added

- **JSON Tree View**: Added a new graphical Tree View interface to easily navigate, visualize, and interact with JSON structures.
    - **Integrated Templates**: JSON Templates are now fully supported within the Tree View for seamless data exploration and manipulation.
- **JSON Template Format**: Added native support for processing and generating JSON data using template formats.

## [1.8.0] - 2026-02-16

### Added

- JSON Schema Data Generation: Added support for generating sample JSON data based on JSON Schema (2020-12 draft).
    - Paste or write a JSON Schema directly in the editor, or load one from a URL.
    - SchemaStore catalog integration: search and select from well-known schemas with autocomplete suggestions.
    - Three property generation modes: Required & Optional, Required Only, and Required & Optional (Optional Commented).
    - Schema validation and normalization with `$ref` resolution.
    - Generate multiple output instances at once.
- Load JSON from API: Fetch JSON responses from external APIs directly within the plugin.
    - Supports GET, POST, PUT, DELETE methods.
    - Authorization options: None, Basic Auth, Bearer Token.
    - Built-in request body editor with JSON syntax highlighting.
    - Response validation ensures only valid JSON is loaded into the editor.
- Onboarding Tutorial: A guided, step-by-step onboarding experience for new users.
    - Welcome dialog shown on first plugin startup.
    - 7-step interactive tutorial with GotIt tooltips anchored to toolbar buttons.
    - Each step includes GIF animations demonstrating key features.
    - Accessible anytime from the plugin settings.

### Changed

- JSON Generator Dialog: Redesigned with a tabbed interface separating Random and Schema generation modes.

## [1.7.0] - 2026-02-08

### Added

- JSON Diff Sorting: Added an option to pre-sort JSON data during comparison, making it easier to identify differences.

### Changed

- UI Structure Optimization: Refactored internal UI components (Panel, Tabs, Editor) to provide a smoother user experience and improved performance.
- JSON Generator Improvements: Enhanced the JSON generation dialog structure for better usability.

### Fixed

- Tab Closing Fix: Fixed an issue where closing the last JSON tab did not reset the editor state or left the tool window open.

## [1.6.1] - 2025-12-11

### Added

- New Icon Pack: Introduced Version 2 of the Tool Window icons for a fresher look!
- Customization: Added an 'Icon Pack' option in the plugin settings. You can easily revert to the legacy icons if you prefer the classic style.

## [1.6.0] - 2025-12-11

### Added

- New Icon Pack: Introduced Version 2 of the Tool Window icons for a fresher look!
- Customization: Added an 'Icon Pack' option in the plugin settings. You can easily revert to the legacy icons if you prefer the classic style.

## [1.5.3] - 2025-12-05

### Changed

- Updated maximum supported IDE version to 253.*

## [1.5.2] - 2025-11-28

### Added

- JSON5 Support: The editor now uses JSON5 as the default format, allowing you to work with:
    - Comments (`//` single-line and `/* */` block comments)
    - Single-quoted strings (`'value'`)
    - Unquoted object keys (`{key: "value"}`)
    - Trailing commas in arrays and objects
    - Opening `.json5` files directly applies JSON5 syntax highlighting.
- Language Support: Added Simplified Chinese (简体中文) and Japanese (日本語) translations.

### Changed

- JSON Generator Improvements:
    - Redesigned dialog UI with organized sections (Structure, Dimensions, Options).
    - Added input hints showing allowed value ranges for each field.
    - New option to generate JSON5 format output with comments and trailing commas.
- New Look! We've revamped the plugin icon. Check out the cool ninja inside the curly braces!

### Fixed

- UI Layout: Refined the UI structure by reducing margins and adding separators for better readability.

## [1.5.1] - 2025-11-27

### Added

- JSON5 Support: The editor now uses JSON5 as the default format, allowing you to work with:
    - Comments (`//` single-line and `/* */` block comments)
    - Single-quoted strings (`'value'`)
    - Unquoted object keys (`{key: "value"}`)
    - Trailing commas in arrays and objects
    - Opening `.json5` files directly applies JSON5 syntax highlighting.
- Language Support: Added Simplified Chinese (简体中文) and Japanese (日本語) translations.

### Changed

- JSON Generator Improvements:
    - Redesigned dialog UI with organized sections (Structure, Dimensions, Options).
    - Added input hints showing allowed value ranges for each field.
    - New option to generate JSON5 format output with comments and trailing commas.
- New Look! We've revamped the plugin icon. Check out the cool ninja inside the curly braces!

## [1.5.0] - 2025-11-26

### Added

- JSON5 Support: The editor now uses JSON5 as the default format, allowing you to work with:
    - Comments (`//` single-line and `/* */` block comments)
    - Single-quoted strings (`'value'`)
    - Unquoted object keys (`{key: "value"}`)
    - Trailing commas in arrays and objects
    - Opening `.json5` files directly applies JSON5 syntax highlighting.
- Language Support: Added Simplified Chinese (简体中文) and Japanese (日本語) translations.

### Changed

- JSON Generator Improvements:
    - Redesigned dialog UI with organized sections (Structure, Dimensions, Options).
    - Added input hints showing allowed value ranges for each field.
    - New option to generate JSON5 format output with comments and trailing commas.

## [1.4.1] - 2025-11-21

### Changed

- Revamped Icons: Updated all plugin icons to high-resolution SVGs. Enjoy a crisp and consistent look in both Light and Dark themes.
- New UI Support: Fully optimized for IntelliJ’s New UI, providing a seamless and modern visual experience.

## [1.4.0] - 2025-11-20

### Added

- JSON Query Inspector
    - Quick View: Hold `Cmd` (macOS) or `Ctrl` (Windows) and hover over any value to instantly see its JSON query path in a tooltip.
    - Copy Path: Right-click a value and select “Copy JSON Query” to copy the path to your clipboard.
- Query Language Support: You can now choose your preferred query syntax (Jayway JsonPath or JMESPath) in the settings. The "Copy JSON Query" feature follows this setting.

### Changed

- Smart Paste: Pasting JSON content now triggers auto-formatting. For large datasets, a progress bar is displayed to ensure the editor remains responsive.
- UI Improvements: The toolbar and context menu have been reorganized for better accessibility, and action labels are now fully localized.
- Consistent Formatting: Formatting logic and query behaviors have been unified to strictly adhere to your configured settings.

### Fixed

- Indentation: Fixed an issue where indent size settings were not consistently applied during pasting or formatting.
- Editor Stability: improved undo/redo handling and resolved potential glitches to ensure a smoother editing experience.
- Bug Fixes:
    - Corrected various Korean translation errors.
    - Resolved rare formatter errors and internal exceptions for better overall reliability.

## [1.3.1] - 2025-09-05

### Added

- JSON with trailing commas is now handled correctly during formatting.

### Fixed

- Stabilized paste behavior and optimized IDE-wide event handling (#81).
- Improved overall stability of the JSON Editor.

### Changed

- Optimized JSON diff performance and improved change detection accuracy.
- Added user warnings when processing large files.
- Enhanced multilingual support (Korean/English).
- General improvements to JSON validation and formatting logic.

## [1.3.0] - 2025-08-20

### Changed

- Changed the JSON diff view from the tool window approach to allow viewing in an editor tab or a separate window.
- Fixed bugs related to JSON diff.

## [1.2.2] - 2025-07-17

### Added

- **Improved JSON Diff feature** (v1.2.0)
  - JSON differences are now displayed in a tab instead of a dialog box.
  - Supports keyboard shortcuts for closing the tab (`Ctrl/Cmd+W`) and the diff window (`Shift+Escape`).

### Changed

- **Complete overhaul of the JSON Diff UI/UX** (v1.2.0)
  - Switched to a more intuitive tab-based interface for improved usability.
- **Improved JSON parsing error handling** (v1.2.0)
  - Provides clearer feedback and more helpful messages when a JSON file is invalid.

### Fixed

- Fixed errors that occurred when parsing certain JSON files. (v1.2.0)
- Improved the overall stability of the JSON Editor. (v1.2.0)
- Fixed the JSON diff tool window opening in the wrong way (v1.2.1)

## [1.2.1] - 2025-07-16

### Fixed

- Fixed the JSON diff tool window opening in the wrong way

## [1.2.0] - 2025-07-16

### Added

- **Improved JSON Diff feature**
  - JSON differences are now displayed in a tab instead of a dialog box.
  - Supports keyboard shortcuts for closing the tab (`Ctrl/Cmd+W`) and the diff window (`Shift+Escape`).

### Changed

- **Complete overhaul of the JSON Diff UI/UX**
  - Switched to a more intuitive tab-based interface for improved usability.
- **Improved JSON parsing error handling**
  - Provides clearer feedback and more helpful messages when a JSON file is invalid.

### Fixed

- Fixed errors that occurred when parsing certain JSON files.
- Improved the overall stability of the JSON Editor.

## [1.1.0] - 2025-06-12

### Added

- JsonDiff Feature - New JSON comparison functionality 
  - 3-way diff support for comprehensive JSON comparison 
  - UI consistent with JetBrains' native Diff UI for familiar user experience 
  - Quick action buttons for streamlined workflow 
  - Auto-copy active JsonEditor content to left diff pane for easy comparison

### Features

- 3-way Diff: Compare JSON files with base, left, and right panels
- Native UI Integration: Seamless integration with JetBrains Diff UI components
- Quick Actions: Convenient action buttons for common diff operations
- Smart Content Transfer: Automatically copies active JsonEditor content to left diff panel

## [1.0.6] - 2025-06-11

### Fixed

- Fixed Json Document not being activated after JsonEditor refactoring
- Fixed Json Highlighter not working properly in the refactored JsonEditor

### Changed

- Added support for IntelliJ IDEA 2025.2

## [1.0.5] - 2025-05-26

### Fixed

- Re-engineered the JSON editor UI to improve stability and usability
    - Removed the redundant `JBScrollPane` wrapper to eliminate nested-scroll conflicts
    - Switched the underlying component from **`LanguageTextField`** to **`EditorTextField`** for full IDE editor
      capabilities
    - Restored native Find action support (`Ctrl` + `F` / `Cmd` + `F`) inside the JSON editor

## [1.0.4] - 2025-05-08

### Fixed

- JSON functionality performance improvement [pretty, ugly, escape, unescape]
- Fixed an issue where sort functionality wasn't working during JSON Prettify operation [sort will be added later]
- Fixed an issue where non-JSON data could be deleted when JSON functionality was operating (Added Jackson
  DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

## [1.0.3] - 2025-04-25

### Added

- Change to enforce json pretty on paste
- {G} icon, a popup window will open, and you can now create Json random data.

## [1.0.2] - 2025-03-21

### Fixed

- Support for IntelliJ 2025.1

[Unreleased]: https://github.com/buYoung/intellij-jsoninja/compare/v2.1.0...HEAD
[2.1.0]: https://github.com/buYoung/intellij-jsoninja/compare/v2.0.0...v2.1.0
[2.0.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.15.0...v2.0.0
[1.15.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.14.0...v1.15.0
[1.14.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.13.0...v1.14.0
[1.13.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.12.2...v1.13.0
[1.12.2]: https://github.com/buYoung/intellij-jsoninja/compare/v1.12.1...v1.12.2
[1.12.1]: https://github.com/buYoung/intellij-jsoninja/compare/v1.12.0...v1.12.1
[1.12.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.11.4...v1.12.0
[1.11.4]: https://github.com/buYoung/intellij-jsoninja/compare/v1.11.3...v1.11.4
[1.11.3]: https://github.com/buYoung/intellij-jsoninja/compare/v1.11.2...v1.11.3
[1.11.2]: https://github.com/buYoung/intellij-jsoninja/compare/v1.11.1...v1.11.2
[1.11.1]: https://github.com/buYoung/intellij-jsoninja/compare/v1.11.0...v1.11.1
[1.11.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.10.1...v1.11.0
[1.10.1]: https://github.com/buYoung/intellij-jsoninja/compare/v1.10.0...v1.10.1
[1.10.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.9.0...v1.10.0
[1.9.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.8.0...v1.9.0
[1.8.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.7.0...v1.8.0
[1.7.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.6.1...v1.7.0
[1.6.1]: https://github.com/buYoung/intellij-jsoninja/compare/v1.6.0...v1.6.1
[1.6.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.5.3...v1.6.0
[1.5.3]: https://github.com/buYoung/intellij-jsoninja/compare/v1.5.2...v1.5.3
[1.5.2]: https://github.com/buYoung/intellij-jsoninja/compare/v1.5.1...v1.5.2
[1.5.1]: https://github.com/buYoung/intellij-jsoninja/compare/v1.5.0...v1.5.1
[1.5.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.4.1...v1.5.0
[1.4.1]: https://github.com/buYoung/intellij-jsoninja/compare/v1.4.0...v1.4.1
[1.4.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.3.1...v1.4.0
[1.3.1]: https://github.com/buYoung/intellij-jsoninja/compare/v1.3.0...v1.3.1
[1.3.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.2.2...v1.3.0
[1.2.2]: https://github.com/buYoung/intellij-jsoninja/compare/v1.2.1...v1.2.2
[1.2.1]: https://github.com/buYoung/intellij-jsoninja/compare/v1.2.0...v1.2.1
[1.2.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.1.0...v1.2.0
[1.1.0]: https://github.com/buYoung/intellij-jsoninja/compare/v1.0.6...v1.1.0
[1.0.6]: https://github.com/buYoung/intellij-jsoninja/compare/v1.0.5...v1.0.6
[1.0.5]: https://github.com/buYoung/intellij-jsoninja/compare/v1.0.4...v1.0.5
[1.0.4]: https://github.com/buYoung/intellij-jsoninja/compare/v1.0.3...v1.0.4
[1.0.3]: https://github.com/buYoung/intellij-jsoninja/compare/v1.0.2...v1.0.3
[1.0.2]: https://github.com/buYoung/intellij-jsoninja/commits/v1.0.2
