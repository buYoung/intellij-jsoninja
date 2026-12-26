# JSONinja

![빌드 상태](https://github.com/buYoung/intellij-jsoninja/workflows/Build/badge.svg)
[![버전](https://img.shields.io/jetbrains/plugin/v/26715.svg)](https://plugins.jetbrains.com/plugin/26715-jsoninja)
[![다운로드](https://img.shields.io/jetbrains/plugin/d/26715.svg)](https://plugins.jetbrains.com/plugin/26715-jsoninja)
[![ko-fi](https://ko-fi.com/img/githubbutton_sm.svg)](https://ko-fi.com/C0C21TTT0W)

[English](README.md)

<!-- Plugin description -->
JSONinja는 JetBrains IDE에서 API 응답을 살펴보고 설정 파일을 비교하거나 샘플 JSON을 만들 때 쓰는 플러그인입니다.

- **데이터 탐색:** JSON·JSON5 파일의 사본을 열거나 API에서 JSON을 불러옵니다. 여러 문서를 탭별로 열고 텍스트 보기와 트리 보기를 전환할 수 있습니다.
- **JSON 서식:** JSON을 들여쓰거나 한 줄로 압축하고, 문자열을 이스케이프하거나 해제합니다. 들여쓰기 너비, 키 정렬, 배열 한 줄 표시, 붙여넣을 때 적용할 서식을 설정할 수 있습니다.
- **쿼리:** Jayway JsonPath, JMESPath, jq(jackson-jq)로 데이터를 필터링하고, 선택한 쿼리 언어에 맞춰 필드 경로를 복사합니다.
- **문서 비교:** 편집기 탭이나 별도 창에서 두 JSON 문서를 비교합니다. 키를 정렬하거나 배열 순서를 무시할 수 있습니다.
- **샘플 생성:** 루트 타입, 깊이, 필드 수나 배열 길이를 지정해 무작위 데이터를 만듭니다. JSON Schema로 샘플을 만들 때는 스키마를 붙여넣거나 URL 또는 SchemaStore에서 불러옵니다.
- **타입 변환:** JSON에서 타입 선언을 추론하거나 타입 선언에서 샘플 JSON을 만듭니다. 지원하는 언어와 형식은 Kotlin, Java, TypeScript, Go, C, C++, C#, Python, Rust, Scala, JSDoc까지 11개입니다.
<!-- Plugin description end -->

## 설치 방법

JSON을 지원하는 IntelliJ Platform 빌드 243(2024.3) 이상의 JetBrains IDE가 필요합니다. [JetBrains Marketplace](https://plugins.jetbrains.com/plugin/26715-jsoninja)에서 사용 중인 IDE와 호환되는 버전을 확인하세요.

- **IDE에서 설치:** **설정 → 플러그인 → 마켓플레이스**에서 **JSONinja**를 검색하고 **설치**를 누르세요.
- **웹에서 설치:** IDE를 실행한 상태에서 마켓플레이스 페이지의 설치 버튼을 누르세요.
- **디스크에서 설치:** [JSONinja 버전 목록](https://plugins.jetbrains.com/plugin/26715-jsoninja/versions)에서 IDE와 호환되는 ZIP 파일을 받으세요. **설정 → 플러그인**의 톱니바퀴 메뉴에서 **디스크에서 플러그인 설치…**를 누르고 ZIP 파일을 선택하세요.

## 쿼리 실행해 보기

1. 프로젝트를 열고 **보기 → 도구 창 → JSONinja**를 선택하세요.
2. 빈 탭에 `{"items":[{"name":"Alpha"},{"name":"Beta"}]}`를 붙여넣으세요.
3. 쿼리 입력란 옆에서 **jq**를 선택하고 `.items | map(.name)`을 입력한 뒤 **Enter**를 누르세요. 탭에 이름만 담긴 JSON 배열 `["Alpha", "Beta"]`가 나타납니다.
4. `.[0]`을 입력하고 **Shift+Enter**를 누르면 현재 배열에서 첫 번째 값인 `"Alpha"`를 찾습니다. **Enter**만 누르면 원본 JSON을 검색합니다.
5. 쿼리 입력란에서 **Esc**를 누르면 원본 JSON으로 돌아갑니다. 쿼리 엔진은 다시 변경할 때까지 **jq**로 유지됩니다.

## 편집기에서 실행하기

- **경로 복사:** 도구 창의 텍스트 편집기나 IDE에서 연 JSON 파일에서 필드를 우클릭하세요. 선택한 쿼리 엔진에 맞는 경로를 복사할 수 있습니다.
- **서식 변경과 비교:** IDE의 파일 편집기에서 우클릭 메뉴의 **JSONinja**를 여세요. 선택한 JSON을 대상으로 하며, 선택한 부분이 없으면 문서 전체를 사용합니다.
- **타입 변환:** 도구 창의 도구 모음이나 파일 편집기의 우클릭 메뉴, IDE의 **도구** 메뉴에서 **타입 변환**을 선택하세요.

## 개발에 참여하려면

개발 환경 설정과 빌드 방법은 [개발 가이드](docs/DEVELOPMENT_GUIDE.md)에서, 코드 배치는 [프로젝트 구조](docs/PROJECT_STRUCTURE.md)에서 확인하세요.

## JSONinja의 탄생

IDE 업데이트 이후 사용하던 JSON 도구에 호환성 문제가 생겨 JSONinja를 만들기 시작했습니다. 이 플러그인은 [IntelliJ Platform Plugin Template][template]을 기반으로 제작했습니다.

[template]: https://github.com/JetBrains/intellij-platform-plugin-template
