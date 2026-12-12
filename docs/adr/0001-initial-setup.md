# ADR 0001: 초기 구성

- 상태: 채택
- 날짜: 2026-12-12

## 맥락

저장소가 비어 있었고, 첫 실험(선착순 쿠폰 경쟁 재현)을 올리기 전에 기본 구성이 필요했다.

## 결정

- 언어와 프레임워크: Kotlin + Spring Boot 4.2
- 빌드: Gradle Kotlin DSL, 버전은 `gradle/libs.versions.toml`에서 관리
- JDK: 최신 LTS인 25 (Gradle 툴체인으로 고정)
- 구조
  - `app/`: 한 도메인 위에 시나리오를 얹는 모놀리스
  - `lab/<실험>`: 변수 하나만 바꾸는 실험은 별도 모듈
  - `docs/adr/`: 결정 기록
- CI: GitHub Actions 하나, `./gradlew build`(빌드 + 테스트)만 실행

## 결과

- 실험은 서로의 설정에 영향을 주지 않도록 모듈 단위로 격리된다.
- 데이터베이스 실험은 Testcontainers를 쓰므로 로컬과 CI 모두 Docker가 필요하다.
- `app/`의 도메인은 아직 정하지 않았다. 첫 시나리오를 얹을 때 별도 ADR로 기록한다.
