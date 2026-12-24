[![낚시풍류 · 실시간 웹 낚시 게임의 백엔드](docs/cover.png)](Pungryu-Backend.pdf)

# 낚시풍류 백엔드

[![랭킹 검증](https://github.com/grssst/pungryu-backend-portfolio/actions/workflows/check.yml/badge.svg)](https://github.com/grssst/pungryu-backend-portfolio/actions/workflows/check.yml)

[게임 접속](https://pungryufishing.com/) · [포트폴리오 PDF](Pungryu-Backend.pdf) · [랭킹 구현](src/main/java/kr/pungryu/CatchRecords.java) · [테스트 실행 기록](https://github.com/grssst/pungryu-backend-portfolio/actions)

한 사람이 물고기를 낚는 동안 친구는 같은 방에 들어오고, 다른 사용자는 장비를 구매한다. 이때 **움직임은 최신 상태만 전달해도 되지만, 지갑은 단 한 번의 차감도 잃거나 중복해선 안 된다.** 두 종류의 상태를 어떻게 나누었는지, 작은 서버에서 순위 조회와 배포를 어떻게 검증했는지 정리했다.

| 구현 과제 | 선택과 검증 |
|---|---|
| [랭킹 지연](docs/ranking.md) | 가상 기록 5만 건에서 첫 20행 조회 p50 **180.29 → 4.94ms**. [실행 계획과 두 환경의 측정 결과](docs/ranking.md#실행-계획에서-사라진-작업) |
| [구매 정합성](docs/transactions.md) | 같은 주문 8건을 두 원장 인스턴스에 동시 제출. 장비 1개, 영수증 1장, 잔액 1회 차감 |
| [실시간 상태](docs/realtime.md) | 방별 스냅샷과 메시지 재사용. 느린 연결에는 위치 프레임을 쌓지 않고 채팅은 별도 큐에 저장 |
| [배포와 복귀](docs/delivery.md) | 로컬 Docker에서 기존·신규 연결을 유지하고 이전 버전으로 복귀. HTTP 표본 **165건 중 실패 0건** |

성능 수치는 로컬 JVM에서 합성 데이터로 측정했다. 실결제 PG는 연동하지 않았으며 정합성 검증 대상은 게임 재화인 ‘냥’이다.

## 상태가 흐르는 경로

```mermaid
flowchart LR
    B["브라우저<br/>Three.js와 낚시 물리"] -->|HTTPS · WSS| G["Caddy · Nginx"]
    G -->|새 연결| N["새 Spring Boot<br/>메모리의 방과 소켓"]
    G -->|기존 연결과 초대| O["이전 Spring Boot<br/>메모리의 방과 소켓"]
    N --> L[("SQLite · WAL<br/>지갑 · 영수증 · 랭킹")]
    O --> L
    N --> A["Supabase Auth<br/>Google OAuth"]
    O --> A
```

Java 21과 Spring Boot 3.5를 사용한다. 작은 EC2 한 대에서 두 버전이 하나의 로컬 볼륨을 공유한다. 인스턴스 장애까지 견디려면 별도 복구 설계가 필요하다. 원본 게임과 운영 설정은 비공개로 관리한다.

## 직접 실행하기

JDK 21을 준비한다. 외부 DB와 로그인 키는 필요 없다. 첫 빌드는 Gradle과 Maven Central에서 의존성을 내려받는다.

```bash
# macOS / Linux
sh gradlew test rankingBench
```

```powershell
# Windows
.\gradlew.bat test rankingBench
```

- [RankBoundaryTest](src/test/java/kr/pungryu/RankBoundaryTest.java)는 동점이 여러 페이지에 걸쳐 있는 체장·마릿수·비거리 기록을 SQL `RANK()` 결과와 대조한다.
- [RankingBench](bench/RankingBench.java)는 임시 SQLite 파일에 한 어종의 기록 50,000건을 만들고 첫 페이지, 250번째, 마지막 페이지 순서로 기존·개선 조회를 번갈아 실행한다.
- 공개본에 포함한 `CatchRecords.java`는 게임 서버의 소스와 같다. 성능 측정 예제에는 실행 계획 출력도 추가했다. 구매와 WebSocket 문서에는 서버 코드와 검증 과정을 발췌했다. 공개 CI는 이 저장소에 포함된 랭킹 예제만 검증한다.

## 다음에 검증할 것

1. 방마다 서로 다른 지연과 재접속 조건을 주고 위치 프레임 누락률, 채팅 대기 시간, GC 정지를 함께 관찰한다.
2. 지갑 쓰기 대기와 충돌 비율을 측정해 단일 쓰기 구조의 한계를 확인한다. 다중 호스트가 필요해지면 주문 키 제약을 유지한 채 행 잠금을 지원하는 저장소로 이관한다.
3. 조과 입력은 서버가 발급한 시도와 유효 범위를 검증한다. 낚시 결과 산출의 일부가 클라이언트에 남아 있어 경쟁 보상을 확대하기 전에 서버 판정 범위를 넓힐 필요가 있다.
