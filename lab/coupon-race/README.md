# 선착순 쿠폰: 한 트랜잭션 안의 조회 후 차감 경쟁

> Naive 버전으로 초과 발급을 재현하고, 조건부 UPDATE 버전으로 막은 것을 같은 조건에서 측정했다.

## 상황

1,000장 한정 선착순 쿠폰 이벤트를 가정한다. "남은 수량 조회 → 남아 있으면 발급 기록 → 수량 차감"을 **한 트랜잭션 안에** 넣었으니 안전하다고 본 코드가 **1,003장**을 내보내는 상황이다.

## 재현: 시작 값 1, 요청 A·B

PostgreSQL, 격리 수준은 기본값 Read Committed.

| 시점 | 요청 A | 요청 B | coupon.remaining (커밋된 값) |
| --- | --- | --- | --- |
| t1 | SELECT remaining → **1** | | 1 |
| t2 | | SELECT remaining → **1** (잠금 없이 읽음) | 1 |
| t3 | INSERT 발급 기록 | | 1 |
| t4 | UPDATE remaining - 1 (**행 잠금** 획득) | | 1 |
| t5 | | INSERT 발급 기록 | 1 |
| t6 | | UPDATE remaining - 1 → A의 잠금 때문에 **대기** | 1 |
| t7 | 커밋 | | 0 |
| t6' | | 대기가 풀리고, 최신 커밋 값 **0** 기준으로 UPDATE 실행 → **-1** | 0 |
| t8 | | 커밋 | **-1** |

결과: 발급 기록 **2건**, remaining **-1**.

## 왜

- 잠금은 t6의 **쓰기**만 줄 세웠다. B의 UPDATE는 A가 끝날 때까지 기다렸다가 최신 값에서 1을 뺐다.
- 하지만 "발급해도 된다"는 **결정**은 t2에서, 잠금 없이 읽은 값(1)으로 이미 내려졌다. t5의 INSERT는 그 결정을 따른 것이다.
- "한 트랜잭션"은 원자성(다 되거나 다 안 되거나)을 줄 뿐, **읽은 값이 쓰는 순간까지 유효하다는 것을 보장하지 않는다**. 트랜잭션은 판단을 보호하지 않는다.

## 반례로 짚어 본 것

- **B가 기다리지 않고 바로 바꾼다면?** A가 나중에 롤백하면, A가 바꾼 값 위에 덮어쓴 B의 변경도 같이 사라지거나 꼬인다. 그래서 DB는 같은 행에 대한 쓰기를 앞 트랜잭션이 끝날 때까지 대기시킨다. (대기 자체는 정상 동작이다.)
- **B가 자기가 읽은 값에서 뺀다면?** (`remaining = 읽은 값 - 1`, 즉 1 - 1 = 0을 써 넣는다면) remaining은 0으로 멀쩡해 보이지만 발급 기록은 2건이다. 숫자로는 드러나지 않는 **조용한 초과 발급**이다. 그래서 동시 요청 실행기(`ConcurrentIssueRunner`)는 remaining만 보지 않고 coupon_issue 건수도 함께 센다.

## 해결 방향

판단과 차감을 **한 문장**으로 묶는다: 조건부 UPDATE로 "남아 있을 때만 차감"하고, 실제로 차감된 행이 있을 때만 같은 트랜잭션에서 발급 기록을 남긴다. 이렇게 하면 조건 검사가 잠금을 잡은 뒤 최신 값에 대해 다시 평가되므로, 오래된 읽기로 결정하는 틈이 사라진다.

구현 → [`ConditionalUpdateCouponIssuer.issue`](src/main/kotlin/lab/scenario/coupon/ConditionalUpdateCouponIssuer.kt)

## 실험 구성

바꾸는 변수는 발급 구현(`CouponIssuer`) **하나뿐**이고, 나머지는 두 테스트가 똑같이 쓴다.

| 파일 | 내용 | 상태 |
| --- | --- | --- |
| `src/main/kotlin/.../NaiveCouponIssuer.kt` | 한 트랜잭션 안에서 읽고 → 판단 → 기록 → 차감 | 완료 |
| `src/main/kotlin/.../ConditionalUpdateCouponIssuer.kt` | 조건부 UPDATE 한 문장으로 판단 + 차감 | 완료 |
| `src/main/kotlin/.../CouponIssuer.kt` | 인터페이스 `issue(eventId, userId): IssueResult` | 완료 |
| `src/main/resources/schema.sql` | `coupon`, `coupon_issue` (`(user_id, event_id)` 유니크) | 완료 |
| `src/test/kotlin/.../support/` | Testcontainers PostgreSQL, 픽스처, 동시 요청 실행기, 지연 훅 | 완료 |

- 스키마에 `CHECK (remaining >= 0)`을 **일부러 걸지 않았다**. 제약이 있으면 초과 차감이 에러로 막혀서 음수가 되는 현상을 관찰할 수 없다.
- 동시 요청 실행기(`ConcurrentIssueRunner`): 서로 다른 사용자 100명이 스레드 100개에서 준비를 마친 뒤 `CountDownLatch` 출발 신호 하나로 동시에 `issue`를 호출한다. 커넥션 풀은 110개로 두어 요청이 풀에서 줄 서지 않게 했다.
- 측정: 성공 응답 수, 매진 응답 수, 예외 수, `coupon_issue` 건수, 최종 `remaining`. 매 실행마다 콘솔에 표로 출력한다.
- 단언
  - Naive: `coupon_issue 건수 > 시작 수량` 또는 `remaining < 0` (초과 발급 재현 = 통과)
  - 조건부 UPDATE: 성공 응답 = `coupon_issue` 건수 = 시작 수량, `remaining == 0`, 예외 0
- 시작 수량은 1과 10 두 가지로 돈다.

### 재현이 타이밍에 흔들리지 않게: 테스트 전용 지연 훅

경쟁은 "읽은 시점"과 "쓰는 시점" 사이의 틈에서 생기는데, 그 틈이 짧으면 재현이 운에 좌우된다. 그래서 발급 메서드 밖, 테스트 쪽에서 틈을 벌린다.

- [`RaceWindowDataSource`](src/test/kotlin/lab/scenario/coupon/support/RaceWindowDataSource.kt)가 테스트의 `DataSource`를 감싸서, **`coupon` 테이블을 읽는 SELECT가 끝난 직후** 잠깐(기본 50ms) 멈춘다.
- 핵심 로직은 건드리지 않는다. JDBC 계층에서 SQL 문자열만 보고 동작하며, `coupon_issue` 조회나 INSERT/UPDATE에는 영향이 없다.
- 조건부 UPDATE 버전은 `coupon`을 SELECT하지 않으므로 훅이 있어도 아무 일도 일어나지 않는다. 두 테스트에 같은 훅이 걸려 있으니 비교 조건은 같다.
- 끄거나 조절하려면 `-Prace.window.ms=<밀리초>` (0이면 끔). 훅 없이도 재현되는지 보고 싶을 때 쓴다.

## 실험 환경: 왜 로컬 Docker(Testcontainers)인가

**진짜 PostgreSQL이 필요한 이유**

- 재현하려는 것은 DB의 잠금과 격리 수준 동작이다. Mock이나 메모리 구현에서는 이 현상이 일어나지 않는다.
- H2는 잠금·격리 처리가 PostgreSQL과 달라서, 결과가 나와도 믿기 어렵다.
- 위 타임라인은 PostgreSQL 기본 격리 수준인 Read Committed를 전제로 한다. 그래서 설정을 바꾸지 않고 그대로 쓴다.

**Testcontainers인 이유**

- 고정 버전(`postgres:18-alpine`)이 빈 상태로 매번 새로 뜬다. 누가 어디서 돌려도 같은 조건이다.
- 로컬에 직접 설치한 DB는 버전, 설정, 남아 있는 데이터가 사람마다 다르다.
- 대가: Docker가 실행 중이어야 하고, 첫 실행 때 이미지를 내려받는 시간이 든다.

**EC2/RDS를 쓰지 않은 이유**

- 이번 실험은 성능이 아니라 정합성 확인이다. 결과는 DB의 잠금 규칙으로 정해지므로 어디서 실행하든 같다.
- 로컬이 빠르고 비용이 들지 않는다.

**EC2/RDS로 옮기는 시점**

- p99 같은 지연 시간 측정이 필요할 때. 노트북에서 잰 값은 근거로 약하다.
- 서버가 여러 대인 상황을 봐야 할 때. 예: 애플리케이션 락이 서버 2대에서 깨지는 실험.
- DB 장애 전환, 네트워크 지연 같은 장애를 주입할 때.

순서는 로컬에서 정합성을 확인한 뒤, 클라우드에서 성능과 장애를 측정한다.

## 실행

Docker가 실행 중이어야 한다 (Testcontainers가 `postgres:18-alpine`을 띄운다). Docker가 없으면 테스트는 skip된다.

```bash
# 이 실험만
./gradlew :lab:coupon-race:test

# 한쪽만
./gradlew :lab:coupon-race:test --tests '*NaiveCouponIssuerRaceTest'
./gradlew :lab:coupon-race:test --tests '*ConditionalUpdateCouponIssuerRaceTest'

# 지연 훅 끄기 / 조절
./gradlew :lab:coupon-race:test -Prace.window.ms=0
./gradlew :lab:coupon-race:test -Prace.window.ms=200
```

- 발급 메서드 본문이 `TODO("not implemented yet")`이면 `ConcurrentIssueRunner`가 이를 감지해 테스트를 **skip**(가정 실패)으로 처리한다. 지금은 두 구현이 모두 있어 네 테스트가 다 돈다.
- 결과 표는 콘솔에 출력된다.

## 측정 결과

PostgreSQL 18, Read Committed, 동시 요청 100명. Naive는 지연 훅 50ms 8회, 0ms 6회, 조건부 UPDATE는 50ms 4회, 0ms 3회 실행한 범위다. 모든 실행에서 성공 응답 수와 `coupon_issue` 건수는 같았고, 예외는 없었다.

| 구현 | 시작 수량 | 동시 요청 | 지연 훅 | 성공 응답 | coupon_issue 건수 | 최종 remaining |
| --- | --- | --- | --- | --- | --- | --- |
| Naive | 1 | 100 | 50ms | 24 ~ 46 | 24 ~ 46 | -23 ~ -45 |
| Naive | 10 | 100 | 50ms | 40 ~ 61 | 40 ~ 61 | -30 ~ -51 |
| Naive | 1 | 100 | 0ms | 15 ~ 30 | 15 ~ 30 | -14 ~ -29 |
| Naive | 10 | 100 | 0ms | 25 ~ 42 | 25 ~ 42 | -15 ~ -32 |
| 조건부 UPDATE | 1 | 100 | 50ms | 1 | 1 | 0 |
| 조건부 UPDATE | 10 | 100 | 50ms | 10 | 10 | 0 |
| 조건부 UPDATE | 1 | 100 | 0ms | 1 | 1 | 0 |
| 조건부 UPDATE | 10 | 100 | 0ms | 10 | 10 | 0 |

관찰한 점:

- Naive는 모든 실행에서 `최종 remaining = 시작 수량 - 발급 건수`가 정확히 맞았다. 예를 들어 시작 1에서 28건이 나간 실행은 remaining이 1 - 28 = -27이었다. 차감은 하나도 사라지지 않았다. 문제는 발급 여부를 오래된 값으로 판단한 데 있고, 그 결과가 초과 발급이다.
- 지연 훅을 꺼도(0ms) 초과 발급은 매번 재현됐다. 훅은 틈을 넓혀 건수를 키울 뿐, 현상 자체를 만들지는 않는다.
- 조건부 UPDATE는 모든 실행에서 발급 건수가 시작 수량과 같고 remaining이 0이었다. 나머지 요청은 모두 매진 응답을 받았다. 판단(`remaining > 0`)이 행 잠금을 잡은 UPDATE 안에서 최신 값으로 이뤄지기 때문이다.
- 읽어 둔 값으로 덮어쓰는 갱신 손실(Lost Update)은 remaining이 음수로 드러나지 않는 다른 현상이라 별도 실험으로 다룬다.
