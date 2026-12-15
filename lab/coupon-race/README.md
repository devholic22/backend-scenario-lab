# 선착순 쿠폰: 한 트랜잭션 안의 조회 후 차감 경쟁

> Naive 버전으로 초과 발급을 재현하고, 조건부 UPDATE 버전으로 막은 것을 같은 조건에서 측정했다.
> 읽어 둔 값으로 덮어쓰는 세 번째 구현으로, remaining에 드러나지 않는 갱신 손실(Lost Update)도 같은 조건에서 재현했다.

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
| t8 | | 대기가 풀리고, 최신 커밋 값 **0** 기준으로 UPDATE 실행 → **-1** | 0 |
| t9 | | 커밋 | **-1** |

결과: 발급 기록 **2건**, remaining **-1**.

![조회 후 차감 경쟁 타임라인](naive-race-timeline.svg)

## 왜

- 잠금은 t6의 **쓰기**만 줄 세웠다. B의 UPDATE는 A가 끝날 때까지 기다렸다가 최신 값에서 1을 뺐다.
- 하지만 "발급해도 된다"는 **결정**은 t2에서, 잠금 없이 읽은 값(1)으로 이미 내려졌다. t5의 INSERT는 그 결정을 따른 것이다.
- "한 트랜잭션"은 원자성(다 되거나 다 안 되거나)을 줄 뿐, **읽은 값이 쓰는 순간까지 유효하다는 것을 보장하지 않는다**. 트랜잭션은 판단을 보호하지 않는다.

## 반례로 짚어 본 것

- **B가 기다리지 않고 바로 바꾼다면?** A가 나중에 롤백하면, A가 바꾼 값 위에 덮어쓴 B의 변경도 같이 사라지거나 꼬인다. 그래서 DB는 같은 행에 대한 쓰기를 앞 트랜잭션이 끝날 때까지 대기시킨다. (대기 자체는 정상 동작이다.)
- **B가 자기가 읽은 값에서 뺀다면?** (`remaining = 읽은 값 - 1`, 즉 1 - 1 = 0을 써 넣는다면) remaining은 0으로 멀쩡해 보이지만 발급 기록은 2건이다. 숫자로는 드러나지 않는 **조용한 초과 발급**이다. 그래서 동시 요청 실행기(`ConcurrentIssueRunner`)는 remaining만 보지 않고 coupon_issue 건수도 함께 센다. 이 경우는 세 번째 구현(`ReadThenOverwriteCouponIssuer`)으로 따로 재현한다. 아래 [세 구현 비교](#세-구현-비교) 참고.

## 해결 방향

판단과 차감을 **한 문장**으로 묶는다: 조건부 UPDATE로 "남아 있을 때만 차감"하고, 실제로 차감된 행이 있을 때만 같은 트랜잭션에서 발급 기록을 남긴다. 이렇게 하면 조건 검사가 잠금을 잡은 뒤 최신 값에 대해 다시 평가되므로, 오래된 읽기로 결정하는 틈이 사라진다.

구현 → [`ConditionalUpdateCouponIssuer.issue`](src/main/kotlin/lab/scenario/coupon/ConditionalUpdateCouponIssuer.kt)

### 조건부 UPDATE는 어디까지 안전한가

조건부 UPDATE가 막아 주는 근거는 "같은 행에 대한 쓰기는 한 DB 안에서 행 잠금으로 줄을 선다"는 것 하나다. 그래서 안전한지는 **한 행의 쓰기가 한 곳에서만 일어나는가**로 갈린다.

안전한 구조 (한 행의 쓰기는 한 곳):

| 구조 | 왜 안전한가 |
| --- | --- |
| 앱 서버 여러 대 + DB 1대 | 서버가 몇 대든 UPDATE는 같은 DB의 같은 행 잠금 앞에서 줄을 선다 |
| 프라이머리 1대 + 레플리카 | 쓰기는 프라이머리만 받는다. 레플리카는 읽기 전용이라 차감 판단에 끼어들지 않는다. 실험 → [프라이머리 1대와 레플리카에서 확인](#프라이머리-1대와-레플리카에서-확인) |
| 샤딩 | 이벤트 하나의 coupon 행은 한 샤드에만 있다. 그 행의 쓰기는 그 샤드에서 줄을 선다 |

깨지는 구조 (같은 행을 여러 노드가 각자 씀):

- **멀티 프라이머리 + last update wins(LWW)**. 노드마다 자기 coupon 행 사본을 갖고 각자 쓰기를 받는다. `remaining > 0` 판단은 **자기 노드의 사본**으로 내려지고, 상대 노드의 차감은 아직 복제되지 않았으니 보이지 않는다.
- 복제가 따라잡은 뒤 충돌은 LWW로 풀린다. 이때 복제되는 것은 "1을 빼라"는 연산이 아니라 **바뀐 뒤의 행 값**(remaining = 0)이다. 두 노드 모두 0을 써 넣었으니 늦게 커밋한 쪽 값으로 맞춰도 0이다. 차감 하나가 사라진 갱신 손실이고, remaining만 보면 정상처럼 보인다.
- 발급 기록(coupon_issue)은 서로 다른 행이라 충돌 없이 양쪽에 다 들어간다. 그래서 결과는 **remaining 0, 발급 2건**이다. [덮어쓰기 버전](#lost-update와-last-write-wins는-다른-층의-이름이다)과 같은 모양의 조용한 초과 발급이, 이번에는 애플리케이션 코드가 아니라 복제 층의 LWW에서 생긴다.

실험: 시작 remaining 1. 구독(복제)을 잠시 멈춘 상태에서 사용자 X가 노드 A에서, 약 0.15초 뒤 사용자 Y가 노드 B에서 발급하고 둘 다 커밋한 뒤 복제를 다시 켰다.

| 시점 | 노드 A remaining | 노드 A 발급 건수 | 노드 B remaining | 노드 B 발급 건수 |
| --- | --- | --- | --- | --- |
| 시작 | 1 | 0 | 1 | 0 |
| X 커밋 (노드 A) | 0 | 1 | 1 | 0 |
| Y 커밋 (노드 B, 더 늦게) | 0 | 1 | 0 | 1 |
| 복제 후 | **0** | **2** | **0** | **2** |

- X, Y 응답: 둘 다 `ISSUED`. 시작 수량 1인데 2장이 나갔다.
- 복제 후 두 노드의 coupon 행은 모두 Y 트랜잭션의 커밋 시각을 가진다. 늦게 커밋한 쪽 행이 남았다는 뜻이다.
- Spock 충돌 해결 기록(`spock.resolutions`): 노드 B에 `public.coupon: update_update → keep_local` 1건. 늦게 도착한 A의 (더 이른) 차감을 버리고 자기 행을 남겼다. 노드 A는 더 늦은 B의 행을 받아 덮어썼고, 이쪽은 기록이 남지 않았다.
- coupon_issue PK는 노드별로 범위를 나눴다(A는 1부터, B는 1,000,001부터). 실제로 X는 id 1, Y는 id 1000001로 기록됐고 두 노드에 둘 다 있다.
- 같은 결과가 4번 실행에서 매번 나왔다. 복제를 멈춰 두고 하므로 타이밍에 흔들리지 않는다.

실험 구성:

- 공식 pgEdge 이미지 `ghcr.io/pgedge/pgedge-postgres:18.7-spock5.0.15-minimal-1`(PostgreSQL 18.7 + Spock 5.0.15)로 노드 두 대를 Testcontainers에서 띄우고, 서로를 구독해 **실제로 양방향 복제**한다. 충돌 해결은 Spock 설정 `spock.conflict_resolution = last_update_wins`(커밋 시각 비교, `track_commit_timestamp = on`)가 한다. LWW를 테스트 코드가 흉내 내지 않는다.
- 두 노드 모두 `schema.sql`을 그대로 적용한다(remaining에 CHECK 없음, `UNIQUE(user_id, event_id)`). DDL은 복제하지 않고 노드마다 따로 만든다.
- "복제되기 전에 둘 다 커밋"은 `spock.sub_disable`로 구독을 멈춰서 만든다. 다시 켠 뒤 `spock.wait_slot_confirm_lsn`으로 양쪽이 서로의 변경을 다 받았는지 확인하고 상태를 읽는다.
- 발급은 `src/main`의 `ConditionalUpdateCouponIssuer`를 그대로 쓴다. 노드마다 작은 스프링 컨텍스트를 띄워 `@Transactional`도 원래대로 걸린다.
- 이미지를 쓰면서 맞춘 설정: 이 이미지는 기본 `listen_addresses`가 localhost라 `*`로 열었고, PostgreSQL 18.7의 `output_plugin_libraries`에 `spock_output`을 추가해야 복제 슬롯이 만들어졌다.

테스트 → [`ConditionalUpdateCouponIssuerMultiPrimaryLwwTest`](src/test/kotlin/lab/scenario/coupon/ConditionalUpdateCouponIssuerMultiPrimaryLwwTest.kt), 클러스터 구성 → [`SpockCluster`](src/test/kotlin/lab/scenario/coupon/support/SpockCluster.kt)

### 프라이머리 1대와 레플리카에서 확인

[위 표](#조건부-update는-어디까지-안전한가)의 안전한 구조 중 "앱 서버 여러 대"와 "프라이머리 1대 + 레플리카"를 합친 구성을 실제로 띄워 확인했다. 멀티 프라이머리와 달리 coupon 행의 쓰기는 프라이머리 한 곳에서만 일어나고, 레플리카는 그 결과를 받아 재생만 한다.

구성:

- PostgreSQL 18.7(`postgres:18.7-alpine`) 프라이머리 1대 + 스트리밍 복제 레플리카 1대. 레플리카는 `pg_basebackup`으로 프라이머리를 떠서 시작하고 WAL을 비동기로 받는다(`pg_stat_replication`의 `state = streaming`, `sync_state = async`).
- 레플리카가 읽기 전용인지 먼저 확인한다: `pg_is_in_recovery()`가 참이고, 직접 UPDATE하면 `SQLSTATE 25006`(read-only transaction)으로 거부된다.
- 스키마는 `schema.sql` 그대로 프라이머리에만 적용한다. 레플리카에는 복제로만 들어간다.
- 앱 서버 두 대를 흉내 내어 커넥션 풀(HikariCP), 스프링 컨텍스트, 트랜잭션 매니저를 서버마다 따로 둔다. 두 서버 모두 프라이머리에 쓰고, 발급 구현은 `ConditionalUpdateCouponIssuer` 그대로다.
- 시작 remaining 1, `coupon_issue` 0건. 사용자 X는 앱 서버 B, 사용자 Y는 앱 서버 A로 출발 신호 하나에 동시에 요청한다. 어느 쪽이 먼저 차감할지는 정하지 않는다.
- 두 요청이 실제로 겹쳤는지 확인한다: 먼저 차감에 성공한 요청은 커밋 전에 멈추고, 다른 요청의 `UPDATE coupon`이 프라이머리 `pg_stat_activity`에서 행 잠금을 기다리는(`wait_event_type = 'Lock'`) 것이 보일 때까지 기다린다. 기존 지연 훅(`RaceWindowDataSource`)은 `coupon` SELECT에만 걸려 조건부 UPDATE에는 효과가 없어서, `UPDATE coupon` 직후에 걸리는 테스트 전용 훅을 따로 두었다.
- 레플리카는 WAL 재생을 멈춰(`pg_wal_replay_pause()`) 복제 전 상태를 고정해 두고, 끝에 재생을 풀어 프라이머리의 `pg_current_wal_lsn()`까지 재생할 때까지 기다린 뒤 비교한다.

노드별 시점 (60회 반복, 모든 회차 같은 값):

| 시점 | 무슨 일이 있었나 | 프라이머리 remaining | 프라이머리 발급 건수 | 레플리카 remaining | 레플리카 발급 건수 |
| --- | --- | --- | --- | --- | --- |
| 시작 | | 1 | 0 | 1 | 0 |
| 첫 커밋 | 먼저 차감한 요청이 커밋. 다른 요청의 UPDATE는 그동안 행 잠금을 기다렸다 | 0 | 1 | 1 | 0 |
| 둘째 요청 결과 | 잠금이 풀린 뒤 `remaining > 0`을 최신 값 0으로 다시 평가 → 0행 → `SOLD_OUT` | 0 | 1 | 1 | 0 |
| 복제 후 | 레플리카 재생 재개, LSN 따라잡음 | 0 | 1 | 0 | 1 |

- 응답은 60회 모두 `ISSUED` 1, `SOLD_OUT` 1. 먼저 차감한 쪽은 X가 40회, Y가 20회로 순서는 회차마다 달랐다.
- 행 잠금 대기는 60회 모두 관측됐다.

왜 막히나:

- 앞 절의 근거 그대로다. 앱 서버와 커넥션이 달라도 두 차감은 프라이머리의 같은 행으로 가고, 그 행 잠금 앞에서 한 줄로 선다.
- 늦은 UPDATE는 앞 트랜잭션이 커밋할 때까지 기다렸다가, 잠금을 얻은 뒤 `WHERE remaining > 0`을 최신 커밋 값(0)으로 다시 평가한다(Read Committed). 조건이 거짓이라 0행이 바뀌고, 발급 기록 없이 `SOLD_OUT`을 돌려준다.
- 레플리카는 프라이머리가 이미 정한 결과(WAL)를 순서대로 재생할 뿐이다. 멀티 프라이머리처럼 노드마다 따로 판단한 행 값이 LWW로 부딪히는 일이 없다. 복제가 늦는 동안 레플리카는 remaining 1을 보여 주지만(표의 첫 커밋 ~ 둘째 요청 결과), 그 값으로 차감을 결정하는 코드가 없으니 초과 발급으로 이어지지 않는다.
- 레플리카에서 읽은 remaining으로 "남아 있다"고 판단한 뒤 프라이머리에 쓰는 코드였다면 오래된 읽기로 판단하는 구조라 Naive와 같은 틈이 생길 것으로 본다. 이번에는 측정하지 않았다.

사용자를 늘린 버전: 서로 다른 사용자 100명을 앱 서버 두 대에 반씩(사용자 번호 홀짝) 나눠, 기존 동시 요청 실행기(`ConcurrentIssueRunner`)로 동시에 보낸다. 레플리카 재생은 멈추지 않는다. 시작 수량마다 15회(5회씩 3번 실행).

| 시작 수량 | 동시 요청 | 성공 응답 | 매진 응답 | 예외 | 프라이머리 remaining / 발급 건수 | 레플리카 remaining / 발급 건수 (복제 후) |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 100 | 1 | 99 | 0 | 0 / 1 | 0 / 1 |
| 10 | 100 | 10 | 90 | 0 | 0 / 10 | 0 / 10 |

테스트 → [`ConditionalUpdateCouponIssuerPrimaryReplicaTest`](src/test/kotlin/lab/scenario/coupon/ConditionalUpdateCouponIssuerPrimaryReplicaTest.kt), 구성 → [`PrimaryReplicaCluster`](src/test/kotlin/lab/scenario/coupon/support/PrimaryReplicaCluster.kt), [`AppServer`](src/test/kotlin/lab/scenario/coupon/support/AppServer.kt)

## 세 구현 비교

같은 스키마, 같은 동시 요청 실행기, 같은 지연 훅에서 발급 구현만 바꾼다.

| 구현 | 차감 방식 | 일어나는 현상 | 숫자로 드러나는가 |
| --- | --- | --- | --- |
| [`NaiveCouponIssuer`](src/main/kotlin/lab/scenario/coupon/NaiveCouponIssuer.kt) | 조회 후 판단, `remaining = remaining - 1` | 초과 발급. 차감은 하나도 사라지지 않는다 | 드러남: remaining이 **음수**가 된다 |
| [`ReadThenOverwriteCouponIssuer`](src/main/kotlin/lab/scenario/coupon/ReadThenOverwriteCouponIssuer.kt) | 조회 후 판단, 읽어 둔 값에서 1을 뺀 값으로 **덮어쓰기** | 초과 발급 + 갱신 손실(Lost Update). 동시에 쓴 차감이 서로를 지운다 | 안 드러남: remaining이 **0 이상, 시작 수량 - 1 이하**에 남는다. `coupon_issue` 건수를 세야 보인다 |
| [`ConditionalUpdateCouponIssuer`](src/main/kotlin/lab/scenario/coupon/ConditionalUpdateCouponIssuer.kt) | 조건부 UPDATE 한 문장으로 판단 + 차감 | 없음 | 발급 건수 = 시작 수량, remaining = 0 |

- Naive와 덮어쓰기 버전은 둘 다 `coupon`을 읽은 직후(지연 훅이 걸리는 지점)에 판단한다. 차이는 차감을 쓰는 방식 하나다.
- Naive의 UPDATE는 앞 트랜잭션을 기다린 뒤 **최신 값**에서 1을 빼므로 `최종 remaining = 시작 수량 - 발급 건수`가 맞는다. 그래서 초과 발급이 음수로 바로 보인다.
- 덮어쓰기 버전은 요청마다 "자기가 읽은 값 - 1"이라는 **상수**를 써 넣는다. 같은 행에 대한 쓰기는 잠금 때문에 차례로 실행되지만, 뒤에 실행된 쓰기는 앞의 결과를 보지 않고 자기 상수로 덮어쓴다. 앞의 차감은 사라진다. remaining만 감시하면 놓치는 초과 발급이다.
- 측정값은 아래 [측정 결과](#측정-결과)에 둔다.

![덮어쓰기 차감의 갱신 손실 타임라인](lost-update-timeline.svg)

### Lost Update와 Last Write Wins는 다른 층의 이름이다

| | Last Write Wins (LWW) | Lost Update (갱신 손실) |
| --- | --- | --- |
| 무엇인가 | **동작 규칙**: 같은 값에 여러 쓰기가 오면 마지막에 커밋된 쓰기만 남는다 | **이상 현상**: 반영됐어야 할 갱신 일부가 결과에서 사라진다 |
| 그 자체로 버그인가 | 아니다. 앞 값과 상관없이 통째로 바꾸는 블라인드 쓰기에서는 정상이다. 예: 닉네임을 두 번 바꾸면 마지막 닉네임이 남는 게 맞다 | 그렇다. 이번 실험에서는 발급 건수만큼 차감돼야 할 수량이 덜 차감된다 |
| 이번 실험에서의 관계 | 원인 쪽 | 결과 쪽 |

- **읽기 → 애플리케이션에서 계산 → 계산값 쓰기** 구조에 LWW가 겹치면 Lost Update가 된다. 마지막 쓰기는 앞 쓰기가 반영되기 전 값을 바탕으로 계산된 것이기 때문이다.
- 그래서 덮어쓰기 버전의 최종 remaining은 **발급 횟수와 무관하게**, 마지막으로 커밋한 요청이 읽은 값 - 1로 정해진다. 읽은 값은 1 이상 시작 수량 이하이므로, 최종 remaining은 0부터 시작 수량 - 1 사이 어떤 값이든 될 수 있다.
- 실제로 시작 10에서 100건이 발급됐는데 remaining이 9로 남은 실행이 있었다. 초과 발급이 90건인데 수량은 거의 그대로 남아 보이므로, 이벤트가 끝나지 않은 것처럼 계속 팔릴 수 있다.
- LWW가 원인이라는 것을 직접 증명하려면 요청별로 읽은 값과 커밋 순서를 기록해 "최종 remaining = 마지막 커밋 요청이 읽은 값 - 1"을 대조해야 한다. 이번 범위에서는 그 기록을 남기지 않았고, 테스트는 결과 쪽(Lost Update)만 확인한다.

## 같은 사용자의 동시 요청: 한 사람 1장

조건부 UPDATE 버전에서, 같은 사용자(`user_id = 1`)가 같은 이벤트에 동시에 20번 요청한다. 연타나 앱의 자동 재시도로 같은 요청이 겹쳐 들어오는 경우다. 시작 수량은 10.

| 항목 | 결과 |
| --- | --- |
| 성공 응답 | 1 |
| 매진 응답 | 0 |
| 예외 | 19 (`DuplicateKeyException`, `uk_coupon_issue_user_event` 위반) |
| `coupon_issue` 건수 | 1 |
| 최종 remaining | 9 |

왜 이렇게 되나:
- 20건 모두 조건부 UPDATE는 통과한다. remaining이 10에서 시작하고, 같은 행에 대한 UPDATE는 잠금 때문에 차례로 실행되므로 `remaining > 0`이 매번 참이다.
- 그다음 INSERT에서 `UNIQUE(user_id, event_id)`가 두 번째 기록부터 막는다. 먼저 INSERT한 트랜잭션이 커밋할 때까지 기다렸다가 중복 키 위반으로 실패한다.
- 예외가 `@Transactional` 메서드 밖으로 나가면서 그 트랜잭션은 롤백된다. 같은 트랜잭션에서 한 차감도 함께 취소된다.
- 그래서 커밋된 차감은 성공한 1건뿐이고, remaining은 10 - 1 = 9다. 차감과 기록을 한 트랜잭션에 묶어 두었기 때문에 "차감은 됐는데 기록은 없는" 상태가 남지 않는다.

남는 질문:
- 실패한 19건은 사용자에게 `ISSUED`도 `SOLD_OUT`도 아닌 예외로 돌아간다. 이미 1장을 받은 사람에게 "실패"를 보여 주면 "쿠폰함에 있는 사람에게 실패를 보여 주지 않는다"는 요구와 어긋난다. 중복 요청을 무엇으로 응답할지는 따로 정해야 한다.
- 19건이 차감 → 기록 실패 → 롤백을 거치는 동안 인기 행의 잠금을 쥐고 있다. 중복 요청이 많으면 다른 사용자의 차감도 그만큼 기다린다.

테스트 → [`ConditionalUpdateCouponIssuerSameUserTest`](src/test/kotlin/lab/scenario/coupon/ConditionalUpdateCouponIssuerSameUserTest.kt)

### 차감은 됐는데 발급 기록이 빠지는 경우

1,000장 이벤트가 끝났는데 `remaining = 0`이고 `coupon_issue`는 997건인 상태를 생각해 본다. 차감은 1,000번 일어났는데 기록은 997건이니, 기록 없는 차감이 3건 있다.

전제:

- PostgreSQL 18, 프라이머리 1대, Read Committed.
- 공유 자원은 `coupon` 행 하나(`event_id = 1`).
- 스키마는 이 레포의 `schema.sql` 그대로다. `remaining`에 CHECK가 없고, `coupon_issue`에는 `(user_id, event_id)` UNIQUE(`uk_coupon_issue_user_event`)가 있다.

대상 구현: `ConditionalUpdateCouponIssuer`와 SQL은 같지만 `@Transactional`이 없는 코드다. 레포 구현이 아니라 비교용으로 가정한 코드다. 트랜잭션으로 묶지 않았으므로 ①과 ②가 각각 자동 커밋된다.

```kotlin
// 비교용 가정: @Transactional 없음 → ①, ②가 각각 자동 커밋된다
fun issue(eventId: Long, userId: Long): IssueResult {
    // ① 차감
    val issued = jdbc.sql("UPDATE coupon SET remaining = remaining - 1 WHERE event_id = :eventId AND remaining > 0")
        .param("eventId", eventId)
        .update()

    if (issued > 0) {
        // ② 발급 기록
        jdbc.sql("INSERT INTO coupon_issue (event_id, user_id) VALUES (:eventId, :userId)")
            .param("eventId", eventId)
            .param("userId", userId)
            .update()
        return IssueResult.ISSUED
    }
    return IssueResult.SOLD_OUT
}
```

실패 원인을 정하지 않고 먼저 보면, ②가 어떤 이유로든 실패하면 ①만 남는다.

| 시점 | 요청 | 하는 일 | remaining | coupon_issue 건수 |
| --- | --- | --- | --- | --- |
| t0 | | 시작 | 1000 | 0 |
| t1 | A | ① 차감 성공, 커밋 | 999 | 0 |
| t2 | A | ② 기록 실패(원인은 아래에서). ①은 이미 커밋됐다 | 999 | 0 |
| t3 | B | ① 차감 성공, 커밋 | 998 | 0 |
| t4 | B | ② 기록 성공, 커밋 | 998 | 1 |

- A처럼 ②가 실패한 요청이 이벤트 동안 3번 있으면 끝 상태가 remaining 0, 기록 997건이다.
- ①을 되돌려 주는 것은 두 문장을 묶은 트랜잭션의 롤백인데, 이 코드에는 그것이 없다.

그럼 장애가 아닌 정상적인 사용자 행동만으로 ②가 실패하는 경우가 있을까. 같은 사용자의 재요청이 그렇다.

같은 사용자 재요청으로 ②가 실패하는 흐름:

| 시점 | 요청 user_id | 하는 일 | remaining | coupon_issue 건수 |
| --- | --- | --- | --- | --- |
| t0 | | 시작 | 1000 | 0 |
| t1 | 1 | ① 차감 성공, 커밋 | 999 | 0 |
| t2 | 1 | ② 기록 성공, 커밋 | 999 | 1 |
| t3 | 1 (재요청) | ① 차감 성공, 커밋 | 998 | 1 |
| t4 | 1 (재요청) | ② `uk_coupon_issue_user_event` 위반으로 실패. ①은 이미 커밋돼 되돌릴 수 없다 | 998 | 1 |

- 장애가 아니라 같은 사용자의 재요청이라는 정상적인 행동만으로 생긴다.
- t4는 위 표의 A와 같은 자리다. 차감 1건이 기록 없이 남고, 이 재요청이 이벤트 동안 3번 있으면 끝 상태가 remaining 0, 기록 997건이 된다.

어긋남을 늘리지 않는 경우: 재고가 0이 된 뒤의 재요청

| 시점 | 요청 user_id | 하는 일 | remaining | coupon_issue 건수 |
| --- | --- | --- | --- | --- |
| tₙ | | 직전 상태 | 1 | 997 |
| tₙ₊₁ | 3 | ① 차감 성공 | 0 | 997 |
| tₙ₊₂ | 3 | ② 기록 성공 | 0 | 998 |
| tₙ₊₃ | 1 (재요청) | ① 0행 → ②를 호출하지 않고 `SOLD_OUT` | 0 | 998 |

- ①이 0행이면 차감도 기록도 없으니 정상적인 매진이다.
- 기록 없는 차감은 ① 성공 + ② 실패 조합에서만 생긴다.

재현: 위 코드를 테스트 쪽에만 두고(`src/main`은 그대로), Testcontainers PostgreSQL에서 요청을 한 스레드로 차례로 보냈다. 동시성이 아니라 커밋 경계 때문에 생기는 어긋남이라 동시 요청은 쓰지 않는다.

```bash
./gradlew :lab:coupon-race:test --tests '*AutoCommitIssueRecordMismatchTest'
```

| 경우 | 요청 | 재요청의 ② | 끝 remaining | 끝 coupon_issue 건수 |
| --- | --- | --- | --- | --- |
| 시작 1000, 발급 후 같은 사용자 재요청 | user 1 → user 1 | `DuplicateKeyException` (`uk_coupon_issue_user_event` 위반) | 998 | 1 |
| 시작 1, 재고 0이 된 뒤 같은 사용자 재요청 | user 1 → user 1 | 호출 안 함 (① 0행, `SOLD_OUT`) | 0 | 1 |
| 시작 10, 끝 상태 축소판 | user 1–7 → user 1–3 재요청 → user 1 한 번 더 | 재요청 3번 모두 `DuplicateKeyException`, 마지막 1번은 `SOLD_OUT` | 0 | 7 |

- 마지막 경우는 1,000장 / 997건을 10장 / 7건으로 줄인 것이다. 차감 10번, 기록 7건, 기록 없는 차감 3건. 시점별 remaining과 건수는 테스트가 콘솔에 표로 출력한다.

테스트 → [`AutoCommitIssueRecordMismatchTest`](src/test/kotlin/lab/scenario/coupon/AutoCommitIssueRecordMismatchTest.kt), 비교용 구현 → [`AutoCommitCouponIssuer`](src/test/kotlin/lab/scenario/coupon/support/AutoCommitCouponIssuer.kt)

정리: ①과 ②가 따로 커밋되면 ②가 실패했을 때 ①을 되돌릴 수단이 없다. ① 차감은 이미 커밋돼 다른 트랜잭션에 보이고, 그 뒤에 일어난 ②의 실패는 ①과 아무 관계가 없는 별개의 문장이기 때문이다. 차감을 되돌려 주는 것은 두 문장을 한 트랜잭션으로 묶었을 때의 롤백이다.

## 서버 2대에서 synchronized가 못 막는 이유와 잠금 해제 시점

Naive 버전 앞에 애플리케이션 잠금을 두면 막을 수 있을까. 두 가지를 확인했다. 서버가 2대일 때 `synchronized`가 무엇을 줄 세우는지, 그리고 서버 간 공유 잠금으로 바꿨을 때 잠금을 언제 풀어야 하는지다.

전제:

- PostgreSQL 18, Read Committed. 스키마는 `schema.sql` 그대로다(`remaining`에 CHECK 없음, `coupon_issue`에 `UNIQUE(user_id, event_id)`).
- 기준 구현은 [`NaiveCouponIssuer`](src/main/kotlin/lab/scenario/coupon/NaiveCouponIssuer.kt)다. `@Transactional` 안에서 SELECT remaining → 0보다 크면 INSERT coupon_issue → `UPDATE coupon SET remaining = remaining - 1`.
- 서버 2대 = 애플리케이션 두 개, DB 한 대. 시작 remaining 1, user 1(A)은 서버 A로, user 2(B)는 서버 B로 동시에 들어온다.

### `@Synchronized` 퍼사드: 잠금이 서버마다 따로 있다

`@Synchronized fun issue()`로 Naive를 감싼 퍼사드는 서버 한 대에서는 막힌다. 퍼사드 객체의 모니터가 커밋이 끝날 때까지 다음 요청을 세워 두기 때문이다. 하지만 서버가 2대면 퍼사드 객체도 서버마다 하나씩 있어 잠금이 공유되지 않는다.

| 시점 | 서버 A (user 1) | 서버 B (user 2) | 커밋된 remaining | 커밋된 coupon_issue 건수 |
| --- | --- | --- | --- | --- |
| t0 | 요청 도착 | 요청 도착 | 1 | 0 |
| t1 | SELECT → 1 | SELECT → 1 | 1 | 0 |
| t2 | INSERT | INSERT | 1 | 0 |
| t3 | UPDATE (행 잠금 획득) | UPDATE (A의 행 잠금 대기) | 1 | 0 |
| t4 | 커밋, ISSUED | 대기 끝, 최신 커밋 값 0에서 차감 | 0 | 1 |
| t5 | - | 커밋, ISSUED | -1 | 2 |

- 같은 행에 대한 UPDATE는 동시에 실행되지 않는다. 나중 쪽은 앞 트랜잭션이 커밋할 때까지 기다린다.
- `remaining - 1`은 앱이 처음 읽은 값이 아니라 기다린 뒤의 최신 커밋 값에 적용된다. 그래서 0에서 한 번 더 차감돼 -1이 된다. 판단은 t1에 읽은 1로 이미 끝났으므로 B도 발급한다.
- 앱에서 계산한 값(읽은 값 - 1 = 0)으로 덮어쓰면 remaining은 0으로 보이지만 기록은 2건이다. 위의 [덮어쓰기 버전](#세-구현-비교)과 같은 갱신 손실이다.

### 서버 간 공유 잠금: 무엇을 감싸야 하나

서버 사이를 줄 세우려면 두 서버가 함께 보는 잠금(분산 락)이 필요하다. 이때 `@Synchronized`는 필요 없다. 공유 잠금이 이미 서버 안의 요청까지 줄 세운다.

- 잠금은 **판단에 쓰는 SELECT부터 UPDATE까지** 감싸야 한다. INSERT만 감싸면 두 요청이 잠금 밖에서 둘 다 1을 읽고, 잠금 안에서는 이미 내린 결정을 차례로 실행할 뿐이다.
- 감싸는 범위가 맞아도 **푸는 시점**이 남는다.

### 잠금 해제 시점: 커밋보다 먼저 풀면

`@Transactional` 메서드 안의 try/finally에서 잠금을 풀면, 트랜잭션 프록시의 순서 때문에 "finally에서 해제 → 메서드 반환 → 커밋"이 된다. 잠금이 커밋보다 먼저 풀린다. 그 틈에 B가 잠금을 잡고 SELECT하면, Read Committed라 A의 차감은 아직 보이지 않고 이전 커밋 값 1을 읽는다.

| 시점 | 서버 A (user 1) | 서버 B (user 2) | 커밋된 remaining | 커밋된 coupon_issue 건수 |
| --- | --- | --- | --- | --- |
| t0 | 잠금 획득 | 잠금 대기 | 1 | 0 |
| t1 | SELECT → 1, INSERT, UPDATE | 대기 | 1 | 0 |
| t2 | 잠금 해제 (커밋 전) | 잠금 획득 | 1 | 0 |
| t3 | (커밋 전) | SELECT → 1 (커밋된 값) | 1 | 0 |
| t4 | 커밋, ISSUED | INSERT, UPDATE | 0 | 1 |
| t5 | - | 커밋, ISSUED | -1 | 2 |

- B의 UPDATE가 A의 커밋 전에 실행되면 행 잠금으로 A의 커밋을 기다린다. 어느 쪽이든 결과는 같다. B는 t3에 1을 읽고 발급을 결정했고, UPDATE는 최신 커밋 값 0에서 차감한다.
- 잠금을 트랜잭션 밖으로 옮겨 "잠금 획득 → 트랜잭션 메서드 호출(커밋까지 끝남) → 잠금 해제"로 하면, t3의 B는 A가 커밋한 0을 읽고 `SOLD_OUT`으로 끝난다. remaining 0, 기록 1건.

### 재현

순서는 sleep이 아니라 신호로 강제한다. 테스트 전용 훅([`StepHooks`](src/test/kotlin/lab/scenario/coupon/support/StepHooks.kt))을 `coupon` SELECT 직후와 잠금 해제 직후에 걸고, `CyclicBarrier`·`CountDownLatch`로 상대 요청이 원하는 지점에 올 때까지 기다리게 한다. 공유 잠금은 한 JVM 안의 키별 `ReentrantLock`([`InMemoryDistributedLock`](src/test/kotlin/lab/scenario/coupon/support/InMemoryDistributedLock.kt))으로 대신하고, 서버 2대는 같은 issuer 빈과 같은 DB를 쓰는 객체 두 개로 흉내 낸다. 비교용 코드는 모두 `src/test`에만 두고 `src/main`은 그대로다.

```bash
./gradlew :lab:coupon-race:test --tests '*SynchronizedFacadeMultiServerTest' --tests '*LockReleaseTimingTest'
```

| 경우 | 강제한 순서 | A | B | 끝 remaining | 끝 coupon_issue 건수 |
| --- | --- | --- | --- | --- | --- |
| `@Synchronized` 퍼사드 2개 (서버 2대) | 두 요청이 각자의 퍼사드 안에서 SELECT를 마친 뒤 진행 | `ISSUED` | `ISSUED` | -1 | 2 |
| `@Synchronized` 퍼사드 1개 (대조) | A가 SELECT를 마친 뒤, B가 같은 퍼사드의 모니터에서 막힌 것을 확인하고 진행 | `ISSUED` | `SOLD_OUT` | 0 | 1 |
| 공유 잠금, 트랜잭션 안에서 해제 | A가 잠금을 푼 직후(트랜잭션 열림) 멈추고, B가 SELECT를 마친 뒤 A 커밋 | `ISSUED` | `ISSUED` | -1 | 2 |
| 공유 잠금, 트랜잭션 밖에서 해제 | 같은 순서. A가 잠금을 푼 시점에 트랜잭션은 이미 끝남 | `ISSUED` | `SOLD_OUT` | 0 | 1 |

- 지연 훅 50ms와 0ms에서 각각 5번씩 돌려 10번 모두 같은 결과였다.
- 잠금 해제 직후에 트랜잭션이 열려 있었는지(`TransactionSynchronizationManager.isActualTransactionActive()`)도 함께 단언한다. 트랜잭션 안에서 해제하는 경우는 열림, 밖에서 해제하는 경우는 끝남이다.

테스트 → [`SynchronizedFacadeMultiServerTest`](src/test/kotlin/lab/scenario/coupon/SynchronizedFacadeMultiServerTest.kt), [`LockReleaseTimingTest`](src/test/kotlin/lab/scenario/coupon/LockReleaseTimingTest.kt), 비교용 구현 → [`SynchronizedCouponFacade`](src/test/kotlin/lab/scenario/coupon/support/SynchronizedCouponFacade.kt), [`LockInsideTransactionCouponIssuer`](src/test/kotlin/lab/scenario/coupon/support/LockInsideTransactionCouponIssuer.kt), [`LockOutsideTransactionCouponIssuer`](src/test/kotlin/lab/scenario/coupon/support/LockOutsideTransactionCouponIssuer.kt)

정리: `synchronized`는 서버 하나 안에서만 효과가 있고, 잠금은 판단에 쓰는 읽기부터 쓰기까지 덮어야 하며, 커밋한 뒤에 풀어야 한다(커밋 전에 풀면 다음 요청이 이전 커밋 값을 읽는다).

## 실험 구성

바꾸는 변수는 발급 구현(`CouponIssuer`) **하나뿐**이고, 나머지는 세 테스트가 똑같이 쓴다.

| 파일 | 내용 | 상태 |
| --- | --- | --- |
| `src/main/kotlin/.../NaiveCouponIssuer.kt` | 한 트랜잭션 안에서 읽고 → 판단 → 기록 → 차감 | 완료 |
| `src/main/kotlin/.../ConditionalUpdateCouponIssuer.kt` | 조건부 UPDATE 한 문장으로 판단 + 차감 | 완료 |
| `src/main/kotlin/.../ReadThenOverwriteCouponIssuer.kt` | 한 트랜잭션 안에서 읽고 → 판단 → 기록 → 읽어 둔 값 - 1로 덮어쓰기 | 완료 |
| `src/main/kotlin/.../CouponIssuer.kt` | 인터페이스 `issue(eventId, userId): IssueResult` | 완료 |
| `src/main/resources/schema.sql` | `coupon`, `coupon_issue` (`(user_id, event_id)` 유니크) | 완료 |
| `src/test/kotlin/.../support/` | Testcontainers PostgreSQL, 픽스처, 동시 요청 실행기, 지연 훅 | 완료 |

- 스키마에 `CHECK (remaining >= 0)`을 **일부러 걸지 않았다**. 제약이 있으면 초과 차감이 에러로 막혀서 음수가 되는 현상을 관찰할 수 없다.
- 동시 요청 실행기(`ConcurrentIssueRunner`): 서로 다른 사용자 100명이 스레드 100개에서 준비를 마친 뒤 `CountDownLatch` 출발 신호 하나로 동시에 `issue`를 호출한다. 커넥션 풀은 110개로 두어 요청이 풀에서 줄 서지 않게 했다.
- 측정: 성공 응답 수, 매진 응답 수, 예외 수, `coupon_issue` 건수, 최종 `remaining`. 매 실행마다 콘솔에 표로 출력한다.
- 단언
  - Naive: `coupon_issue 건수 > 시작 수량` 또는 `remaining < 0` (초과 발급 재현 = 통과)
  - 조건부 UPDATE: 성공 응답 = `coupon_issue` 건수 = 시작 수량, `remaining == 0`, 예외 0
  - 덮어쓰기: `coupon_issue 건수 > 시작 수량`, `0 <= remaining <= 시작 수량 - 1` (초과 발급이 났는데 remaining은 어떤 요청이 읽은 값 - 1에 머묾 = 차감 일부가 사라짐 = 갱신 손실 재현 = 통과). 어느 요청의 쓰기가 남았는지(LWW)는 확인하지 않는다.
- 시작 수량은 1과 10 두 가지로 돈다.

### 재현이 타이밍에 흔들리지 않게: 테스트 전용 지연 훅

경쟁은 "읽은 시점"과 "쓰는 시점" 사이의 틈에서 생기는데, 그 틈이 짧으면 재현이 운에 좌우된다. 그래서 발급 메서드 밖, 테스트 쪽에서 틈을 벌린다.

- [`RaceWindowDataSource`](src/test/kotlin/lab/scenario/coupon/support/RaceWindowDataSource.kt)가 테스트의 `DataSource`를 감싸서, **`coupon` 테이블을 읽는 SELECT가 끝난 직후** 잠깐(기본 50ms) 멈춘다.
- 핵심 로직은 건드리지 않는다. JDBC 계층에서 SQL 문자열만 보고 동작하며, `coupon_issue` 조회나 INSERT/UPDATE에는 영향이 없다.
- 덮어쓰기 버전도 Naive와 같은 지점에서 `coupon`을 SELECT하므로 같은 틈이 벌어진다.
- 조건부 UPDATE 버전은 `coupon`을 SELECT하지 않으므로 훅이 있어도 아무 일도 일어나지 않는다. 세 테스트에 같은 훅이 걸려 있으니 비교 조건은 같다.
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
- 서버가 여러 대인 상황을 실제 프로세스와 네트워크로 봐야 할 때. 예: 실제 분산 락 저장소와 네트워크 지연을 넣고 서버 2대에서 잠금 해제 시점을 확인하는 실험. 정합성 쪽은 [서버 2대에서 synchronized가 못 막는 이유와 잠금 해제 시점](#서버-2대에서-synchronized가-못-막는-이유와-잠금-해제-시점)에서 한 JVM 안의 객체 두 개로 먼저 확인했다.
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
./gradlew :lab:coupon-race:test --tests '*ReadThenOverwriteCouponIssuerRaceTest'

# 멀티 프라이머리 + LWW (pgEdge Spock 노드 두 대)
./gradlew :lab:coupon-race:test --tests '*ConditionalUpdateCouponIssuerMultiPrimaryLwwTest'

# 프라이머리 1대 + 레플리카 1대 (postgres:18.7-alpine 컨테이너 두 개)
./gradlew :lab:coupon-race:test --tests '*ConditionalUpdateCouponIssuerPrimaryReplicaTest'

# 비교용: 차감과 발급 기록이 각각 자동 커밋될 때의 재요청
./gradlew :lab:coupon-race:test --tests '*AutoCommitIssueRecordMismatchTest'

# 비교용: 서버 2대의 @Synchronized 퍼사드, 공유 잠금의 해제 시점
./gradlew :lab:coupon-race:test --tests '*SynchronizedFacadeMultiServerTest'
./gradlew :lab:coupon-race:test --tests '*LockReleaseTimingTest'

# 지연 훅 끄기 / 조절
./gradlew :lab:coupon-race:test -Prace.window.ms=0
./gradlew :lab:coupon-race:test -Prace.window.ms=200
```

- 발급 메서드 본문이 `TODO("not implemented yet")`이면 `ConcurrentIssueRunner`가 이를 감지해 테스트를 **skip**(가정 실패)으로 처리한다. 지금은 세 구현이 모두 있어 여섯 테스트가 다 돈다.
- 결과 표는 콘솔에 출력된다.

## 측정 결과

PostgreSQL 18, Read Committed, 동시 요청 100명. Naive는 지연 훅 50ms 8회, 0ms 6회, 조건부 UPDATE는 50ms 4회, 0ms 3회, 덮어쓰기는 50ms 5회, 0ms 3회 실행한 범위다. 모든 실행에서 성공 응답 수와 `coupon_issue` 건수는 같았고, 예외는 없었다.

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
| 덮어쓰기 | 1 | 100 | 50ms | 15 ~ 50 | 15 ~ 50 | 0 |
| 덮어쓰기 | 10 | 100 | 50ms | 100 | 100 | 6 ~ 9 |
| 덮어쓰기 | 1 | 100 | 0ms | 13 ~ 19 | 13 ~ 19 | 0 |
| 덮어쓰기 | 10 | 100 | 0ms | 99 ~ 100 | 99 ~ 100 | 1 ~ 6 |

관찰한 점:

- Naive는 모든 실행에서 `최종 remaining = 시작 수량 - 발급 건수`가 정확히 맞았다. 예를 들어 시작 1에서 28건이 나간 실행은 remaining이 1 - 28 = -27이었다. 차감은 하나도 사라지지 않았다. 문제는 발급 여부를 오래된 값으로 판단한 데 있고, 그 결과가 초과 발급이다.
- 지연 훅을 꺼도(0ms) 초과 발급은 매번 재현됐다. 훅은 틈을 넓혀 건수를 키울 뿐, 현상 자체를 만들지는 않는다.
- 조건부 UPDATE는 모든 실행에서 발급 건수가 시작 수량과 같고 remaining이 0이었다. 나머지 요청은 모두 매진 응답을 받았다. 판단(`remaining > 0`)이 행 잠금을 잡은 UPDATE 안에서 최신 값으로 이뤄지기 때문이다.
- 덮어쓰기는 모든 실행에서 초과 발급이 났지만 remaining은 한 번도 음수가 되지 않았다. 시작 1에서는 늘 0이라 멀쩡해 보였다(읽은 값이 1뿐이니 1 - 1 = 0 말고는 쓸 값이 없다).
- 시작 10에서는 100명 중 거의 전원이 발급받았는데도 remaining이 1 ~ 9로 남았다. 차감 90건 이상이 사라졌고, 남은 값은 발급 건수가 아니라 마지막으로 커밋한 요청이 읽은 값으로 정해진다. 자세한 해석은 [Lost Update와 Last Write Wins](#lost-update와-last-write-wins는-다른-층의-이름이다) 참고.
- 시작 10에서는 지연 훅을 꺼도 발급 건수가 99 ~ 100건이었다. 덮어쓰기가 remaining을 계속 양수로 되돌려 놓아, 뒤늦게 읽은 요청도 남아 있다고 판단하기 때문이다.

**PR #1 예상값 정정.** PR #1 설명의 비교 표에서 덮어쓰기 버전을 "시작 1, 100명 중 28명이 1을 읽은 경우 ISSUED 28, remaining 0 (예상, 미측정)"으로 적었다. 시작 1에 한해서는 측정에서도 remaining이 늘 0이었지만, 그 예상은 "덮어쓰기는 remaining을 0으로 남겨 드러나지 않는다"는 일반화로 읽혔고 그 부분이 틀렸다. remaining은 마지막으로 커밋한 요청이 읽은 값 - 1이라, 시작 수량이 1보다 크면 0보다 크게 남을 수 있다(시작 10에서 1 ~ 9). 그래서 이 버전은 "0으로 보여서 안 드러나는" 것이 아니라 "수량이 남아 보여서 계속 팔리는" 쪽이 더 위험하다. 실제 값은 위 표가 기준이다.
