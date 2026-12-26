# JSONinja 개발 가이드

JSONinja를 소스에서 빌드하고 샌드박스 IDE에서 실행하는 방법과 기능별 구현 예시를 정리했습니다. 디렉터리와 주요 컴포넌트는 [프로젝트 구조](./PROJECT_STRUCTURE.md)를 참고하세요.

## 1. 개발 환경 설정

### 1.1 빌드 환경

JDK 21을 준비하세요. Kotlin과 Gradle은 별도로 설치할 필요가 없습니다.

| 항목 | 프로젝트 설정 | 확인할 파일 |
| --- | --- | --- |
| JVM 도구 체인 | JDK 21 (`jvmToolchain(21)`) | [build.gradle.kts](../build.gradle.kts) |
| Kotlin JVM 플러그인 | 2.4.21, 언어 및 API 버전 2.0 | [버전 카탈로그](../gradle/libs.versions.toml), [build.gradle.kts](../build.gradle.kts) |
| Gradle | 9.9.4, 저장소의 `./gradlew` 사용 | [래퍼 설정](../gradle/wrapper/gradle-wrapper.properties) |
| IntelliJ Platform Gradle Plugin | 2.20.1 | [버전 카탈로그](../gradle/libs.versions.toml) |
| 개발 대상 IDE | IntelliJ IDEA Community (`IC`) 2024.3 | [gradle.properties](../gradle.properties) |

플러그인의 최소 IDE 빌드는 `243`입니다. [빌드 설정](../build.gradle.kts)에서 `untilBuild`를 지정하지 않으므로 선언상 상한은 없습니다. 이후 모든 IDE 버전에서 동작을 검증했다는 뜻은 아닙니다.

### 1.2 프로젝트 설정

1. 저장소를 복제하고 프로젝트 루트로 이동하세요. 아래 Gradle 명령은 모두 이 디렉터리에서 실행합니다.
   ```bash
   git clone https://github.com/buYoung/intellij-jsoninja.git
   cd intellij-jsoninja
   ```
2. IntelliJ IDEA에서 프로젝트를 열고 Gradle JVM을 JDK 21로 지정한 뒤 Gradle을 동기화하세요.
3. Kotlin 코드의 컴파일 여부는 `./gradlew compileKotlin`으로 확인하세요. 플러그인을 빌드하거나 샌드박스에서 실행하려면 다음 단계에서 WASM 도구도 준비하세요.

### 1.3 타입 변환용 WASM 빌드 준비

기본 빌드는 타입 선언을 분석하는 tree-sitter 모듈을 Rust 소스에서 만듭니다. `rustup`과 `cargo`를 설치한 후 `rustup target add wasm32-wasip1`로 대상 플랫폼을 추가하세요.

WASI SDK를 준비하고 Gradle을 실행하는 환경에서 다음 변수를 설정하세요. 경로는 SDK 설치 디렉터리를 기준으로 한 예시입니다. [CI 설정](../.github/scripts/setup-wasi.sh)에서도 같은 변수를 사용합니다.

| 환경 변수 | 지정할 값 |
| --- | --- |
| `CC_wasm32_wasip1` | `bin/clang`의 절대 경로 |
| `AR_wasm32_wasip1` | `bin/llvm-ar`의 절대 경로 |
| `WASI_SYSROOT` | `share/wasi-sysroot`의 절대 경로 |
| `CFLAGS_wasm32_wasip1` | `--sysroot=` 뒤에 `WASI_SYSROOT`와 같은 절대 경로를 붙인 값 |

`./gradlew checkWasmPrerequisites`로 Gradle에서 Cargo와 Rust 타깃을 찾을 수 있는지 확인하세요. 모듈만 따로 빌드하려면 `tree-sitter-wasm/`에서 `cargo build --locked --target wasm32-wasip1 --release`를 실행하세요. `--locked`는 `Cargo.lock`을 변경해야 하는 경우 빌드를 중단합니다.

## 2. 코딩 컨벤션

### 2.1 Kotlin 코딩 스타일
- Kotlin 공식 코딩 컨벤션 준수
- 들여쓰기: 4칸 공백
- 최대 줄 길이: 120자

### 2.2 명명 규칙
- 클래스: PascalCase
- 함수/변수: camelCase
- 상수: UPPER_SNAKE_CASE
- 패키지: 소문자
- 서비스 클래스: `*Service` (예: `JsonFormatterService`)
- 액션 클래스: `*Action` (예: `PrettifyJsonAction`)
- Presenter/View 클래스: `*Presenter` / `*View`

### 2.3 스레딩
- EDT(UI 스레드)와 백그라운드 스레드 사용 규칙, 코루틴 스코프 활용 등 스레딩 표준은 [coroutine-threading-standard.md](./coroutine-threading-standard.md)를 따릅니다.
- 플러그인 전용 코루틴은 `JsoninjaCoroutineScopeService`의 스코프를 사용합니다.

## 3. 기능 구현 가이드

주요 로직은 `services` 패키지의 서비스 클래스가 담당하며, 대부분 `Project` 레벨 서비스로 등록되어 있습니다.

### 3.1 JSON Formatting (Prettify/Uglify)
`JsonFormatterService.formatJson`에 `JsonFormatState`를 전달합니다. 포맷에 실패하면 원본 문자열을 반환합니다.

```kotlin
val service = project.service<JsonFormatterService>()

// Prettify (기본 설정)
val prettyJson = service.formatJson(jsonString, JsonFormatState.PRETTIFY)

// Prettify (키 정렬)
val sortedJson = service.formatJson(jsonString, JsonFormatState.PRETTIFY_SORTED)

// Prettify (Compact Arrays)
val compactJson = service.formatJson(jsonString, JsonFormatState.PRETTIFY_COMPACT)

// Uglify (Minify)
val uglyJson = service.formatJson(jsonString, JsonFormatState.UGLIFY)
```

### 3.2 JSON Escape/Unescape
`JsonFormatterService`에서 이스케이프 처리를 담당합니다.

```kotlin
val service = project.service<JsonFormatterService>()

// Escape
val escapedJson = service.escapeJson(jsonString)

// Unescape
val unescapedJson = service.unescapeJson(escapedJson)
```

### 3.3 JSON Query (JsonPath/JMESPath/jq)
`JsonQueryService`를 통해 JSON 데이터를 쿼리합니다. 쿼리 방식(`JsonQueryType`: `JAYWAY_JSONPATH`, `JMESPATH`, `JACKSON_JQ`)은 설정에 따릅니다.

```kotlin
val queryService = project.service<JsonQueryService>()
// Jayway JsonPath를 선택한 경우. 결과는 JSON 문자열이며 쿼리 오류 시 null입니다.
val result = queryService.query(jsonString, "$.store.book[*].author")
```

### 3.4 타입 변환 (JSON ↔ 타입 코드)
타입 변환은 `services/typeConversion` 패키지가 담당합니다. tree-sitter WASM 런타임(`services/treesitter`)으로 타입 선언을 파싱하며, 지원하는 11개 언어와 형식은 [SupportedLanguage](../src/main/kotlin/com/livteam/jsoninja/model/SupportedLanguage.kt)에 정의합니다.

- JSON → 타입 코드: `JsonToTypeConversionService`
- 타입 코드 → JSON: `TypeToJsonGenerationService`

### 3.5 JSON Schema 기반 생성/검증
`services/schema` 패키지가 JSON Schema 검증(`JsonSchemaValidationService`)과 스키마 기반 데이터 생성(`JsonSchemaDataGenerationService`)을 담당합니다. 랜덤 데이터 생성은 `RandomJsonDataCreator`를 사용합니다.

## 4. 테스트 작성 가이드

- 단위 테스트는 JUnit 4를 사용합니다. IDE 프로젝트나 서비스가 필요한 테스트는 IntelliJ Platform 테스트 프레임워크의 `BasePlatformTestCase`를 상속합니다.
- 테스트 코드는 `src/test/kotlin` 아래에 메인 패키지와 동일한 구조로 배치합니다.
- `BasePlatformTestCase`에서는 `testSingleArrayResult`처럼 `test`로 시작하는 메서드를 작성합니다. 일반 JUnit 4 테스트에는 `@Test`를 붙입니다.
- 커버리지는 Kover 플러그인으로 측정합니다.

## 5. 빌드와 샌드박스 실행

### 5.1 로컬 빌드
```bash
./gradlew build
```

### 5.2 플러그인 실행 (샌드박스)
```bash
./gradlew runIde
```

### 5.3 배포용 빌드
```bash
./gradlew buildPlugin
```
빌드가 끝나면 `build/distributions/`에서 설치용 ZIP 파일을 확인하세요.

기본 빌드에서 `processResources`는 `checkWasmPrerequisites` → `buildTreeSitterWasm` → `copyWasmToResources` 순으로 모듈을 준비합니다. 마지막 단계에서 `src/main/resources/wasm/tree-sitter/tree-sitter.wasm`으로 복사하므로 Cargo를 따로 실행할 필요는 없습니다.

## 6. 문제 해결

### 6.1 일반적인 문제
- Gradle 동기화 실패: `./gradlew --version`의 JVM과 IDE의 Gradle JVM 설정을 확인하세요. 빌드 결과만 지우려면 `./gradlew clean`을 실행하세요. `deepClean`은 이 프로젝트의 `build/`와 `.gradle/`을 모두 삭제하므로 로컬 Gradle 상태까지 초기화해야 할 때만 사용하세요.
- WASM 빌드 실패: `rustup target list --installed`에 `wasm32-wasip1`이 있는지, Gradle이 실행되는 환경에서 1.3절의 도구와 경로를 찾을 수 있는지 확인하세요.
- IDE 버전 호환성 문제: `gradle.properties`의 `platformVersion`은 개발 대상이고 `pluginSinceBuild`는 설치 가능한 최소 빌드입니다. 사용 중인 IDE의 빌드 번호와 필요한 모듈을 [plugin.xml](../src/main/resources/META-INF/plugin.xml)의 의존성과 함께 확인하세요.

### 6.2 디버깅
- IDE 로그 확인: **Help** 메뉴에서 **Show Log**로 시작하는 항목 선택
- 디버그 모드로 플러그인 실행: `./gradlew runIde --debug-jvm`
